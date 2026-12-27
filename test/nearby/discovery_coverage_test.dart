import 'dart:convert';
import 'package:flutter_test/flutter_test.dart';
import 'package:flutter/services.dart';
import 'package:geolocator/geolocator.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/nearby/diagnostics_state.dart';
import 'package:swipewise/nearby/geofence_manager.dart';
import 'package:swipewise/nearby/location_service.dart';
import 'package:swipewise/nearby/google_places_provider.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/nearby/merchant_search_provider.dart';
import 'package:swipewise/nearby/tile_cache.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  late Database db;
  setUp(() async {
    db = await databaseFactoryFfi.openDatabase(inMemoryDatabasePath);
    await DatabaseHelper.bootstrapSchema(db);
    DatabaseHelper.setTestDatabaseFactory(() async => db);
    await db.insert('users', {'id': 'u', 'identifier': 'User'});
  });
  tearDown(() async {
    await db.close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });
  NearbySearchResult area(
    String id,
    double lat, {
    double coverage = 1000,
    bool partial = false,
    double? capReachM,
  }) => NearbySearchResult(
    centerLat: lat,
    centerLng: -100,
    coveredM: coverage,
    partial: partial,
    capReachM: capReachM,
    merchants: [
      NearbyMerchant(id: id, name: id, lat: lat, lng: -100, distanceMi: 0),
    ],
  );

  test(
    'retains multiple footprints and never confuses category selections',
    () async {
      final cache = TileCache();
      await cache.write(
        userId: 'u',
        lat: 40,
        lng: -100,
        queryKey: 'dining',
        result: area('one', 40, coverage: 200),
      );
      await cache.write(
        userId: 'u',
        lat: 40.002,
        lng: -100,
        queryKey: 'dining',
        result: area('two', 40.002, coverage: 200),
      );
      expect(
        (await cache.read(
          lat: 40,
          lng: -100,
          queryKey: 'dining',
        ))!.merchants.map((m) => m.id),
        containsAll(['one', 'two']),
      );
      expect(await cache.read(lat: 40, lng: -100, queryKey: 'retail'), isNull);
      expect(await db.query('merchant_search_cache'), hasLength(2));
    },
  );
  test(
    'tiny coverage is reusable only as degraded and fallback has no fictional radius',
    () async {
      final cache = TileCache();
      await cache.write(
        userId: 'u',
        lat: 40,
        lng: -100,
        result: area('one', 40, coverage: 42, capReachM: 42),
      );
      expect(await cache.read(lat: 40, lng: -100), isNull);
      expect(
        (await cache.read(lat: 40, lng: -100, allowDegraded: true))!.coveredM,
        42,
      );
      expect(
        await cache.read(lat: 40.002, lng: -100, allowDegraded: true),
        isNull,
      );
      final fallback = (await cache.readFallback(lat: 40, lng: -100))!;
      expect(fallback.partial, isTrue);
      expect(fallback.coveredM, 0);
      await cache.write(
        userId: 'u',
        lat: 40,
        lng: -100,
        result: area('partial', 40, partial: true),
      );
      expect(await cache.read(lat: 40, lng: -100, allowDegraded: true), isNull);
    },
  );
  // A short reply may come back fuller; only a cap-limited one is repeated
  // identically. Field case (2026-12): short and full replies at one spot.
  for (final capReach in [null, 120.0]) {
    test(
      'a short reply is not reused as degraded (cap reach $capReach)',
      () async {
        final cache = TileCache();
        await cache.write(
          userId: 'u',
          lat: 40,
          lng: -100,
          result: area('short', 40, coverage: 42, capReachM: capReach),
        );
        expect(
          await cache.read(lat: 40, lng: -100, allowDegraded: true),
          isNull,
        );
      },
    );
  }
  test('footprints per cell are bounded', () async {
    final cache = TileCache();
    for (var i = 0; i < TileCache.maxFootprintsPerCell + 4; i++) {
      await cache.write(
        userId: 'u',
        lat: 40,
        lng: -100,
        queryKey: '$i',
        result: area('$i', 40),
      );
    }
    expect(
      await db.query('merchant_search_cache'),
      hasLength(TileCache.maxFootprintsPerCell),
    );
  });
  group('a store of an older list, where a newer search looked,', () {
    // Meters north of 40, -100.
    double north(double m) => 40 + m / 111195;
    NearbySearchResult found(
      Map<String, double> stores, {
      required double coverage,
      bool partial = false,
      double at = 0,
    }) => NearbySearchResult(
      centerLat: north(at),
      centerLng: -100,
      coveredM: coverage,
      partial: partial,
      merchants: [
        for (final MapEntry(:key, :value) in stores.entries)
          NearbyMerchant(
            id: key,
            name: key,
            lat: north(value),
            lng: -100,
            distanceMi: 0,
          ),
      ],
    );
    final cache = TileCache();
    Future<void> save(NearbySearchResult result) => cache.write(
      userId: 'u',
      lat: result.centerLat,
      lng: -100,
      result: result,
    );
    Future<List<String>> here() async => (await cache.read(
      lat: 40,
      lng: -100,
    ))!.merchants.map((m) => m.id).toList();

    setUp(
      () => save(
        found({'open': 100, 'closed': 200, 'far': 800}, coverage: 1000, at: 50),
      ),
    );

    test('is gone unless that search returned it too', () async {
      await save(found({'open': 100, 'new': 250}, coverage: 300));
      // The older, wider list still tells what is beyond the newer one.
      expect(await here(), ['open', 'new', 'far']);
      expect(
        (await cache.readFallback(
          lat: 40,
          lng: -100,
        ))!.merchants.map((m) => m.id),
        ['open', 'new', 'far'],
      );
      expect(await db.query('merchant_search_cache'), hasLength(2));
    });

    test('stays when that search was incomplete', () async {
      await save(found({'open': 100}, coverage: 300, partial: true));
      expect(await here(), ['open', 'closed', 'far']);
    });

    test('comes back with a later search that returns it', () async {
      await save(found({'open': 100}, coverage: 300));
      await save(found({'closed': 200}, coverage: 250, at: 10));
      expect(await here(), ['closed', 'far']);
    });
  });
  test('cached stores are ordered from the real position', () async {
    final cache = TileCache();
    NearbyMerchant at(String id, double lat) =>
        NearbyMerchant(id: id, name: id, lat: lat, lng: -100, distanceMi: 0);
    await cache.write(
      userId: 'u',
      lat: 40,
      lng: -100,
      result: NearbySearchResult(
        centerLat: 40,
        centerLng: -100,
        coveredM: 1000,
        merchants: [at('a', 39.99998), at('b', 40.00008)],
      ),
    );
    // 4.4 m from b and 6.7 m from a; the rounded point (40.0000) is nearer a.
    final read = (await cache.read(lat: 40.00004, lng: -100))!;
    expect(read.merchants.map((m) => m.id), ['b', 'a']);
    expect(
      read.merchants.first.distanceMi * 1609.34,
      closeTo(distanceMeters(40.00004, -100, 40.00008, -100), 0.01),
    );
  });
  test('degraded reuse matches the search point at four decimals', () async {
    final cache = TileCache();
    await cache.write(
      userId: 'u',
      lat: 40.0001,
      lng: -100,
      result: area('one', 40.0001, coverage: 42, capReachM: 42),
    );
    expect(
      await cache.read(lat: 40.00012, lng: -100, allowDegraded: true),
      isNotNull,
    );
    expect(
      await cache.read(lat: 40.0002, lng: -100, allowDegraded: true),
      isNull,
    );
  });
  test(
    'walking a city block keeps every footprint within the boundary',
    () async {
      // Worst case: a saturated (42 m) search at every four-decimal point while
      // walking east along a ~280 m block, the finer longitude axis (~8.5 m per
      // step at 40°), all in one cell. Every footprint centred within the 150 m
      // re-registration boundary of the walker must survive eviction.
      const boundaryM = 150.0;
      final cache = TileCache();
      for (var step = 0; step <= 33; step++) {
        final lng = double.parse((-100 + step * 0.0001).toStringAsFixed(4));
        await cache.write(
          userId: 'u',
          lat: 40,
          lng: lng,
          result: NearbySearchResult(
            centerLat: 40,
            centerLng: lng,
            coveredM: 42,
            merchants: const [],
          ),
        );
        final kept = {
          for (final r in await db.query('merchant_search_cache'))
            r['center_lng'] as double,
        };
        for (var back = 0; back <= step; back++) {
          final past = double.parse((-100 + back * 0.0001).toStringAsFixed(4));
          if (distanceMeters(40, lng, 40, past) <= boundaryM) {
            expect(kept, contains(past), reason: 'step $step lost $back');
          }
        }
      }
    },
  );
  test(
    'v21 upgrade creates cache without clearing wallet or user choices',
    () async {
      await db.execute('DROP TABLE merchant_search_cache');
      await db.insert('cards', {
        'id': 'c',
        'user_id': 'u',
        'name': 'Card',
        'source': 'manual',
      });
      await db.insert('muted_merchants', {
        'merchant_id': 'm',
        'name': 'Muted',
        'muted_at': 1,
      });
      await db.insert('store_picks', {'merchant_id': 'p', 'picked_at': 1});
      await DatabaseHelper.runUpgrade(db, 21, 22);
      await DatabaseHelper.runUpgrade(db, 21, 22);
      for (final table in [
        'users',
        'cards',
        'muted_merchants',
        'store_picks',
      ]) {
        expect(await db.query(table), hasLength(1), reason: table);
      }
      expect(await db.query('merchant_search_cache'), isEmpty);
    },
  );
  for (final dense in [false, true]) {
    test(
      '${dense ? 'saturated' : 'sparse'} search respects bounded refinement and honest coverage',
      () async {
        var calls = 0;
        final provider = GooglePlacesProvider(
          proxyUrl: 'https://example.invalid/places/nearby',
          client: MockClient((request) async {
            calls++;
            final center =
                ((jsonDecode(request.body)
                        as Map)['locationRestriction']['circle']['center'])
                    as Map;
            return http.Response(
              jsonEncode({
                'places': [
                  for (var i = 0; i < (dense ? 20 : 1); i++)
                    {
                      'id': '$calls-$i',
                      'displayName': {'text': 'Store'},
                      'primaryType': 'clothing_store',
                      'location': {
                        // Sparse: the one store sits ~111 m north.
                        'latitude':
                            (center['latitude'] as num) +
                            (dense ? i * 0.00001 : 0.001),
                        'longitude': center['longitude'],
                      },
                    },
                ],
              }),
              200,
            );
          }),
        );
        final result = await provider.nearbyCovered(
          lat: 40,
          lng: -100,
          radiusMi: 1,
          categoryIds: {'retail'},
        );
        expect(
          calls,
          dense
              ? inInclusiveRange(2, 7) // One base request plus six extra calls.
              : 1,
        );
        // A short reply proves coverage only to its farthest store, never the
        // whole search radius.
        expect(result.coveredM, dense ? lessThan(300) : closeTo(111, 1));
        expect(result.partial, isFalse);
        // Every call past the one base batch split a saturated type set.
        expect(result.refinementRequests, calls - 1);
        expect(result.refinementRequests, dense ? greaterThan(0) : 0);
      },
    );
  }

  test(
    'two saturated batches: both refined breadth-first, smallest coverage first, halves in parallel',
    () async {
      final requests = <List<String>>[];
      var inFlight = 0, maxRefineInFlight = 0;
      String? marker;
      final provider = GooglePlacesProvider(
        proxyUrl: 'https://example.invalid/places/nearby',
        client: MockClient((request) async {
          final body = jsonDecode(request.body) as Map;
          final types = (body['includedTypes'] as List).cast<String>();
          final center = body['locationRestriction']['circle']['center'] as Map;
          final call = requests.length;
          requests.add(types);
          // The second base batch's first type: its subsets cover least.
          if (requests.length == 2) marker = types.first;
          inFlight++;
          if (requests.length > 2) {
            maxRefineInFlight = inFlight > maxRefineInFlight
                ? inFlight
                : maxRefineInFlight;
          }
          await Future<void>.delayed(Duration.zero);
          inFlight--;
          final step = types.contains(marker) ? 0.000002 : 0.00001;
          return http.Response(
            jsonEncode({
              'places': [
                for (var i = 0; i < 20; i++)
                  {
                    'id': '$call-$i',
                    'displayName': {'text': 'Store'},
                    'location': {
                      'latitude': (center['latitude'] as num) + i * step,
                      'longitude': center['longitude'],
                    },
                  },
              ],
            }),
            200,
          );
        }),
      );
      final result = await provider.nearbyCovered(
        lat: 40,
        lng: -100,
        radiusMi: 1,
      );
      expect(
        requests,
        hasLength(2 + GooglePlacesProvider.maxRefinementRequests),
      );
      final base = requests.sublist(0, 2);
      final extra = requests.sublist(2);
      bool within(List<String> sub, List<String> of) => sub.every(of.contains);
      // Breadth-first: both base batches are split before any half is.
      expect(within(extra[0], base[1]) && within(extra[1], base[1]), isTrue);
      expect(within(extra[2], base[0]) && within(extra[3], base[0]), isTrue);
      // Then the half with the least coverage is split.
      final narrowest = extra[0].contains(marker) ? extra[0] : extra[1];
      expect(
        within(extra[4], narrowest) && within(extra[5], narrowest),
        isTrue,
      );
      expect(maxRefineInFlight, 2);
      expect(
        result.refinementRequests,
        GooglePlacesProvider.maxRefinementRequests,
      );
      expect(result.partial, isFalse);
      expect(result.coveredM, lessThan(300));
    },
  );

  // Field case (2026-12): Google returned fewer than 20 places for every batch
  // in a town with hundreds of stores; trusting that as "everything within the
  // radius" hid a store 1.7 km away for a week.
  for (final empty in [false, true]) {
    test(
      '${empty ? 'an empty' : 'a short'} reply covers only to its farthest store and is not split',
      () async {
        var calls = 0;
        final provider = GooglePlacesProvider(
          proxyUrl: 'https://example.invalid/places/nearby',
          client: MockClient((request) async {
            calls++;
            final center =
                ((jsonDecode(request.body)
                        as Map)['locationRestriction']['circle']['center'])
                    as Map;
            return http.Response(
              jsonEncode({
                'places': [
                  for (var i = 0; i < (empty ? 0 : 16); i++)
                    {
                      'id': '$calls-$i',
                      'displayName': {'text': 'Store'},
                      'location': {
                        // Farthest of the 16 is ~250 m north.
                        'latitude':
                            (center['latitude'] as num) + (i + 1) * 0.000141,
                        'longitude': center['longitude'],
                      },
                    },
                ],
              }),
              200,
            );
          }),
        );
        final result = await provider.nearbyCovered(
          lat: 40,
          lng: -100,
          radiusMi: 25,
        );
        expect(result.coveredM, empty ? 0 : closeTo(251, 1));
        expect(result.partial, isFalse);
        // Splitting only helps a reply that hit the 20-place cap.
        expect(result.refinementRequests, 0);
        expect(calls, lessThanOrEqualTo(2));
      },
    );
  }

  // Two base batches that disagree: [first] places for the first request,
  // [second] for the second; each entry is a distance north in metres.
  Future<NearbySearchResult> twoBatches(
    List<double> first,
    List<double> second,
  ) {
    var calls = 0;
    List<String>? firstTypes;
    return GooglePlacesProvider(
      proxyUrl: 'https://example.invalid/places/nearby',
      client: MockClient((request) async {
        calls++;
        final body = jsonDecode(request.body) as Map;
        final types = (body['includedTypes'] as List).cast<String>();
        firstTypes ??= types;
        // Refinement halves of the first batch answer like their parent.
        final reply = types.every(firstTypes!.contains) ? first : second;
        final center = body['locationRestriction']['circle']['center'] as Map;
        return http.Response(
          jsonEncode({
            'places': [
              for (var i = 0; i < reply.length; i++)
                {
                  'id': '$calls-$i',
                  'displayName': {'text': 'Store'},
                  'location': {
                    'latitude': (center['latitude'] as num) + reply[i] / 111195,
                    'longitude': center['longitude'],
                  },
                },
            ],
          }),
          200,
        );
      }),
    ).nearbyCovered(lat: 40, lng: -100, radiusMi: 25);
  }

  test(
    'a capped reply sets the cap reach even when a short reply is closer',
    () async {
      final r = await twoBatches(
        [for (var i = 1; i <= 20; i++) i * 6.0], // capped at 120 m
        [10, 40], // short, 40 m
      );
      expect(r.coveredM, closeTo(40, 1));
      expect(r.capReachM, closeTo(120, 1));
      expect(r.capLimited, isFalse);
    },
  );

  test('an empty reply keeps the capped reply\'s cap reach', () async {
    final r = await twoBatches([for (var i = 1; i <= 20; i++) i * 4.0], []);
    expect(r.coveredM, 0);
    expect(r.capReachM, closeTo(80, 1));
    expect(r.capLimited, isFalse);
  });

  test('a search limited by the cap is cap-limited', () async {
    final r = await twoBatches(
      [for (var i = 1; i <= 20; i++) i * 6.0], // capped at 120 m
      [500, 900], // short but farther
    );
    expect(r.coveredM, closeTo(120, 1));
    expect(r.capReachM, closeTo(120, 1));
    expect(r.capLimited, isTrue);
  });

  test('lookups and refinements are rounded to four decimals', () async {
    final centers = <Map>[];
    final provider = GooglePlacesProvider(
      proxyUrl: 'https://example.invalid/places/nearby',
      client: MockClient((request) async {
        centers.add(
          (jsonDecode(request.body)
                  as Map)['locationRestriction']['circle']['center']
              as Map,
        );
        return http.Response(
          jsonEncode({
            'places': [
              for (var i = 0; i < 20; i++)
                {
                  'id': '${centers.length}-$i',
                  'displayName': {'text': 'Store'},
                  'location': {'latitude': 40.1234, 'longitude': -100.1235},
                },
            ],
          }),
          200,
        );
      }),
    );
    final result = await provider.nearbyCovered(
      lat: 40.12344,
      lng: -100.12346,
      radiusMi: 1,
    );
    for (final c in centers) {
      expect(c['latitude'], 40.1234);
      expect(c['longitude'], -100.1235);
    }
    expect(result.centerLat, 40.1234);
    expect(result.centerLng, -100.1235);
  });

  test('partial batch failure cannot claim complete coverage', () async {
    var calls = 0;
    final provider = GooglePlacesProvider(
      proxyUrl: 'https://example.invalid/places/nearby',
      client: MockClient((_) async {
        calls++;
        if (calls == 1) return http.Response('upstream failed', 500);
        return http.Response(
          jsonEncode({
            'places': [
              {
                'id': 'known',
                'displayName': {'text': 'Known store'},
                'location': {'latitude': 40, 'longitude': -100},
              },
            ],
          }),
          200,
        );
      }),
    );
    final result = await provider.nearbyCovered(
      lat: 40,
      lng: -100,
      radiusMi: 1,
    );
    expect(result.merchants, isNotEmpty);
    expect(result.partial, isTrue);
    expect(result.coveredM, 0);
  });

  for (final kind in [
    'dense',
    'partial',
    'partial-empty',
    'complete-empty',
    'capped',
    'capped-dense',
    'capped-places',
    'full-radius',
    'partial-covered',
    'uncovered',
  ]) {
    test('$kind registration preserves explicit recovery contract', () async {
      await db.insert('cards', {
        'id': 'c',
        'user_id': 'u',
        'name': 'Card',
        'source': 'manual',
      });
      final location = _MovingLocation();
      if (kind == 'capped') location.lat = 40.00049;
      final search = _AreaSearch(kind);
      final registrations = <Map<Object?, Object?>>[];
      final health = <Map<Object?, Object?>>[];
      var refreshes = 0;
      const channel = MethodChannel('com.appsoflife/geofence');
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, (call) async {
            if (call.method == 'accountEpoch') return 7;
            if (call.method == 'recoveryGeneration') return 11;
            if (call.method == 'requestRefresh') {
              // Native replaces this run's placeholder due with the backoff.
              expect((call.arguments as Map)['recovery_generation'], 11);
              refreshes++;
              return null;
            }
            if (call.method == 'registerSet') {
              final args = call.arguments as Map<Object?, Object?>;
              registrations.add(args);
              return (args['zones'] as List).length;
            }
            if (call.method == 'diagnostics.observeHealth') {
              health.add(call.arguments as Map<Object?, Object?>);
            }
            return null;
          });
      addTearDown(
        () => TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
            .setMockMethodCallHandler(channel, null),
      );
      final manager = GeofenceManager(
        cache: TileCache(),
        search: search,
        location: location,
        repo: DataRepository(),
      );
      Future<bool> run() => manager.ensureRegistered(
        userId: 'u',
        enabled: true,
        radiusMi: 1,
        trigger: 'background',
      );
      expect(await run(), isTrue);
      if (kind == 'partial-empty') {
        expect(registrations, isEmpty);
        expect(refreshes, 1);
      } else {
        expect(registrations.single['recovery_generation'], 11);
        // Only a partial or failed search asks for a refresh: small honest
        // coverage in a dense area is not a reason to search again (no loop).
        final partial = kind == 'partial' || kind == 'partial-covered';
        // Native owes it from the registration itself.
        expect(refreshes, 0);
        expect(registrations.single['needs_refresh'], partial);
        if (kind == 'complete-empty') {
          expect(registrations.single['zones'], isEmpty);
        }
      }
      // What bounded the area, in the alert report's health (v2 README).
      final observed = health.first;
      // Not a Places search: no refinement to report.
      expect(observed.containsKey('refinementUsed'), isFalse);
      switch (kind) {
        case 'dense':
          expect(observed['coverageLimiter'], 'places_cap');
          expect(observed['coverageBucket'], 'm0_75');
          expect(observed['fenceCountBucket'], 'c1_10');
        case 'partial' || 'partial-covered':
          // A partial search vouches for no coverage, whatever it claims.
          expect(observed['coverageLimiter'], 'partial_error');
          expect(observed.containsKey('coverageBucket'), isFalse);
          expect(observed['fenceCountBucket'], 'c1_10');
        case 'partial-empty':
          expect(observed['registrationOutcome'], 'partial');
          expect(observed.containsKey('coverageLimiter'), isFalse);
          expect(observed.containsKey('coverageBucket'), isFalse);
          expect(observed.containsKey('fenceCountBucket'), isFalse);
        case 'uncovered':
          // A complete search that covered nothing has no coverage to bucket.
          expect(observed['coverageLimiter'], 'none');
          expect(observed.containsKey('coverageBucket'), isFalse);
        case 'complete-empty':
          // An empty reply hit no cap.
          expect(observed['coverageLimiter'], 'none');
          expect(observed['fenceCountBucket'], 'zero');
        case 'full-radius':
          expect(observed['coverageLimiter'], 'none');
        case 'capped-places':
          expect(observed['coverageLimiter'], 'places_cap');
          expect(observed['coverageBucket'], 'm0_75');
          expect(observed['fenceCountBucket'], 'c50_capped');
          expect((registrations.single['boundary'] as Map)['radius_m'], 150);
        case 'capped' || 'capped-dense':
          expect(observed['coverageLimiter'], 'merchant_cap');
          expect(observed['fenceCountBucket'], 'c50_capped');
          final zones = registrations.single['zones'] as List;
          final boundary = registrations.single['boundary'] as Map;
          final shift = distanceMeters(
            location.lat,
            -100,
            boundary['lat'] as double,
            boundary['lng'] as double,
          );
          final farthest = zones
              .map(
                (z) => distanceMeters(
                  location.lat,
                  -100,
                  (z as Map)['lat'] as double,
                  z['lng'] as double,
                ),
              )
              .reduce((a, b) => a > b ? a : b);
          // The 50-group cap, not the searched 1000 m, bounds the area.
          final effective = DiagnosticsCoverage.of(farthest - shift);
          expect(observed['coverageBucket'], effective.wireValue);
          if (kind == 'capped-dense') {
            expect(effective, isNot(DiagnosticsCoverage.of(1000 - shift)));
          }
      }
      if (kind == 'capped') {
        final zones = registrations.single['zones'] as List;
        expect(zones, hasLength(50));
        final boundary = registrations.single['boundary'] as Map;
        final shift = distanceMeters(
          location.lat,
          -100,
          boundary['lat'] as double,
          boundary['lng'] as double,
        );
        final farthest = zones
            .map(
              (z) => distanceMeters(
                location.lat,
                -100,
                (z as Map)['lat'] as double,
                z['lng'] as double,
              ),
            )
            .reduce((a, b) => a > b ? a : b);
        expect(
          boundary['radius_m'],
          (farthest - shift).clamp(150, 10000).round(),
        );
      }
      if (kind == 'dense') {
        final boundary = registrations.single['boundary'] as Map;
        expect(boundary['radius_m'], 150);
        expect(await run(), isTrue);
        expect(
          search.calls,
          1,
          reason: 'Do not repeat a capped query while stationary',
        );
        location.lat = 40.002;
        expect(await run(), isTrue);
        expect(
          search.calls,
          2,
          reason:
              'Recovery searches the new uncovered coarse point without AR/EXIT',
        );
        final options = (registrations.last['zones'] as List).expand(
          (z) => (z as Map)['options'] as List,
        );
        expect(
          options.any((o) => (o as Map)['merchant_id'] == 'place-40.002'),
          isTrue,
        );
        expect(refreshes, 0);
      }
    });
  }

  test(
    'walking 200 m in a saturated dense area leaves the 4-decimal boundary',
    () async {
      await db.insert('cards', {
        'id': 'c',
        'user_id': 'u',
        'name': 'Card',
        'source': 'manual',
      });
      final location = _MovingLocation()..lat = 40.00012345;
      final registrations = <Map<Object?, Object?>>[];
      const channel = MethodChannel('com.appsoflife/geofence');
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, (call) async {
            if (call.method == 'accountEpoch') return 7;
            if (call.method == 'recoveryGeneration') return 11;
            if (call.method == 'registerSet') {
              registrations.add(call.arguments as Map<Object?, Object?>);
              return 1;
            }
            return null;
          });
      addTearDown(
        () => TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
            .setMockMethodCallHandler(channel, null),
      );
      final manager = GeofenceManager(
        cache: TileCache(),
        search: _AreaSearch('dense'),
        location: location,
        repo: DataRepository(),
      );
      expect(
        await manager.ensureRegistered(
          userId: 'u',
          enabled: true,
          radiusMi: 1,
          trigger: 'background',
        ),
        isTrue,
      );
      final boundary = registrations.single['boundary'] as Map;
      expect(boundary['lat'], 40.0001);
      expect(boundary['lng'], -100.0);
      // 200 m north of where the fences were registered.
      final walked = location.lat + 200 / 111320;
      expect(
        distanceMeters(
          boundary['lat'] as double,
          boundary['lng'] as double,
          walked,
          -100,
        ),
        greaterThan(boundary['radius_m'] as int),
      );
    },
  );

  // 2026-12-23: a fix 1 km rough moved every store area to the wrong place.
  group('a location rougher than 100 m', () {
    late List<Map<Object?, Object?>> registrations;
    late _AreaSearch search;
    late _MovingLocation location;
    late GeofenceManager manager;

    setUp(() async {
      await db.insert('cards', {
        'id': 'c',
        'user_id': 'u',
        'name': 'Card',
        'source': 'manual',
      });
      registrations = [];
      const channel = MethodChannel('com.appsoflife/geofence');
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'accountEpoch') return 7;
        if (call.method == 'recoveryGeneration') return 11;
        if (call.method == 'registeredBoundary') {
          return registrations.lastOrNull?['boundary'];
        }
        if (call.method == 'registerSet') {
          registrations.add(call.arguments as Map<Object?, Object?>);
          return (registrations.last['zones'] as List).length;
        }
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      search = _AreaSearch('full-radius');
      location = _MovingLocation();
      manager = GeofenceManager(
        cache: TileCache(),
        search: search,
        location: location,
        repo: DataRepository(),
      );
    });

    Future<void> register(double lat, double accuracyM) async {
      location
        ..lat = lat
        ..accuracyM = accuracyM;
      expect(
        await manager.ensureRegistered(
          userId: 'u',
          enabled: true,
          radiusMi: 1,
          trigger: 'background',
        ),
        isTrue,
      );
    }

    test('keeps the area it cannot show the phone left, and owes a '
        'search', () async {
      await register(40, 10);
      expect(location.askedSharp, isTrue);
      expect(registrations.single['needs_refresh'], isFalse);
      // 2000 m off but up to 600 m wrong: the 1609 m boundary may still hold.
      await register(40 + 2000 / 111195, 600);
      final [first, second] = registrations;
      expect(second['boundary'], first['boundary']);
      expect(first['zones'], isNotEmpty);
      // This search fake reports no density, which only the cached run then has.
      Object stores(Map<Object?, Object?> r) => [
        for (final z in r['zones'] as List) {...z as Map}..remove('dense'),
      ];
      expect(stores(second), stores(first));
      expect(second['needs_refresh'], isTrue);
      expect(search.searchedLats, [40], reason: 'from cache: no Places call');
    });

    test('moves to a place it shows the phone reached, still owing a '
        'search', () async {
      await register(40, 10);
      await register(40 + 2000 / 111195, 300);
      expect(
        (registrations.last['boundary'] as Map)['lat'],
        closeTo(40.018, 0.0001),
      );
      expect(registrations.last['needs_refresh'], isTrue);
    });

    test('registers where there is no area yet, owing a search', () async {
      await register(40, 3000);
      expect(registrations.single['zones'], isNotEmpty);
      expect(registrations.single['needs_refresh'], isTrue);
      // A usable fix then settles it.
      await register(40, 100);
      expect(registrations.last['needs_refresh'], isFalse);
    });
  });

  test(
    'cached registration does not requestRefresh when coverage >= boundary radius',
    () async {
      await db.insert('users', {'id': 'u2', 'identifier': 'User'});
      await db.insert('cards', {
        'id': 'c2',
        'user_id': 'u2',
        'name': 'Card',
        'source': 'manual',
      });
      final location = _MovingLocation()..lat = 40.00049;
      var refreshes = 0;
      const channel = MethodChannel('com.appsoflife/geofence');
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, (call) async {
            if (call.method == 'accountEpoch') return 7;
            if (call.method == 'recoveryGeneration') return 11;
            if (call.method == 'requestRefresh') {
              refreshes++;
              return null;
            }
            if (call.method == 'registerSet') {
              final args = call.arguments as Map<Object?, Object?>;
              return (args['zones'] as List).length;
            }
            return null;
          });
      addTearDown(
        () => TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
            .setMockMethodCallHandler(channel, null),
      );

      final cache = TileCache();
      await cache.write(
        userId: 'u',
        lat: 40.0,
        lng: -100.0,
        result: NearbySearchResult(
          centerLat: 40.0,
          centerLng: -100.0,
          coveredM: 1458,
          merchants: [
            NearbyMerchant(
              id: 'store1',
              name: 'Store 1',
              lat: 40.0001,
              lng: -100.0001,
              distanceMi: 0.01,
            ),
          ],
        ),
      );

      final manager = GeofenceManager(
        cache: cache,
        search: _AreaSearch('none'),
        location: location,
        repo: DataRepository(),
      );

      final registered = await manager.ensureRegistered(
        userId: 'u2',
        enabled: true,
        radiusMi: 1,
        trigger: 'background',
      );

      expect(registered, isTrue);
      expect(
        refreshes,
        0,
        reason:
            'Rounding of boundary coordinates must not trigger false refresh',
      );
    },
  );
}

class _MovingLocation extends LocationService {
  double lat = 40;
  double accuracyM = 10;
  bool? askedSharp;
  @override
  Future<({double lat, double lng, double accuracyM})> getOneShot({
    bool sharp = false,
  }) async {
    askedSharp = sharp;
    return (lat: lat, lng: -100.0, accuracyM: accuracyM);
  }

  @override
  Future<LocationPermission> currentPermission() async =>
      LocationPermission.always;
}

class _AreaSearch extends MerchantSearchProvider {
  _AreaSearch(this.kind);
  final String kind;
  int calls = 0;
  final List<double> searchedLats = [];
  @override
  Future<NearbySearchResult> nearbyCovered({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async {
    calls++;
    searchedLats.add(lat);
    // capped-dense: just over the 50 m dedup radius apart, so 50 groups end well inside 300 m.
    final latStep = kind == 'capped-dense' ? 0.0005 : 0.0008;
    final lngStep = kind == 'capped-dense' ? 0.0007 : 0.0008;
    return NearbySearchResult(
      centerLat: lat,
      centerLng: lng,
      coveredM: switch (kind) {
        'dense' => 42,
        // 64 groups, but Places stopped at 45 m: the 50-group cut lies outside it.
        'capped-places' => 45,
        // The whole 1 mi (1609.34 m) search, rounded: not limited by Places.
        'full-radius' => 1609,
        'partial' || 'uncovered' => 0,
        'partial-covered' => 300,
        _ => 1000,
      },
      partial:
          kind == 'partial-empty' ||
          kind == 'partial' ||
          kind == 'partial-covered',
      // Only a reply that hit Google's cap reports the Places limit.
      capReachM: switch (kind) {
        'dense' => 42,
        'capped-places' => 45,
        _ => null,
      },
      merchants: kind.startsWith('capped')
          ? [
              for (var y = -4; y < 4; y++)
                for (var x = -4; x < 4; x++)
                  NearbyMerchant(
                    id: '$x:$y',
                    name: 'Store $x:$y',
                    placeType: 'store',
                    lat: lat + y * latStep,
                    lng: lng + x * lngStep,
                    distanceMi:
                        distanceMeters(
                          lat,
                          lng,
                          lat + y * latStep,
                          lng + x * lngStep,
                        ) /
                        1609.34,
                  ),
            ]
          : const [
              'dense',
              'full-radius',
              'partial',
              'partial-covered',
              'uncovered',
            ].contains(kind)
          ? [
              NearbyMerchant(
                id: 'place-$lat',
                name: 'Store',
                lat: lat,
                lng: lng,
                distanceMi: 0,
                placeType: 'store',
              ),
            ]
          : [],
    );
  }
}
