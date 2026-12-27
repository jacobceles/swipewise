import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/nearby/geofence_manager.dart';
import 'package:swipewise/nearby/google_places_provider.dart';
import 'package:swipewise/nearby/location_service.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/nearby/merchant_search_provider.dart';
import 'package:swipewise/nearby/tile_cache.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  late Database db;
  late List<Map> zones;
  const channel = MethodChannel('com.appsoflife/geofence');
  final key = nearbyQueryKey(null, 1);
  // Relative times keep cache TTL fixtures valid as the test ages.
  late DateTime now;

  setUp(() async {
    now = DateTime.now();
    db = await databaseFactoryFfi.openDatabase(inMemoryDatabasePath);
    await DatabaseHelper.bootstrapSchema(db);
    DatabaseHelper.setTestDatabaseFactory(() async => db);
    await db.insert('users', {'id': 'u', 'identifier': 'User'});
    await db.insert('cards', {
      'id': 'c',
      'user_id': 'u',
      'name': 'Card',
      'source': 'manual',
    });
    zones = [];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          if (call.method == 'accountEpoch') return 7;
          if (call.method == 'recoveryGeneration') return 11;
          if (call.method == 'registerSet') {
            zones = ((call.arguments as Map)['zones'] as List).cast<Map>();
            return zones.length;
          }
          return null;
        });
  });
  tearDown(() async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
    await db.close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  NearbyMerchant merchant(String id, double lat) => NearbyMerchant(
    id: id,
    name: 'Store $id',
    lat: lat,
    lng: 0,
    distanceMi: 0,
    placeType: 'store',
  );

  Future<void> row({
    required double center,
    required double coverage,
    required DateTime fetched,
    required List<NearbyMerchant> merchants,
    String? query,
    bool partial = false,
    // Fixture rows under 150 m model cap-limited dense searches.
    double? capReachM,
  }) async {
    await TileCache().write(
      userId: 'u',
      lat: center,
      lng: 0,
      queryKey: query ?? key,
      result: NearbySearchResult(
        centerLat: center,
        centerLng: 0,
        coveredM: coverage,
        merchants: merchants,
        partial: partial,
        capReachM: capReachM ?? (coverage < 150 ? coverage : null),
      ),
    );
    await db.update(
      'merchant_search_cache',
      {'fetched_at': fetched.millisecondsSinceEpoch},
      where: 'center_lat = ? AND query_key = ?',
      whereArgs: [center, query ?? key],
    );
  }

  Future<void> register(MerchantSearchProvider search, {double lat = 0}) async {
    expect(
      await GeofenceManager(
        cache: TileCache(),
        search: search,
        location: _Location(lat),
        repo: DataRepository(),
      ).ensureRegistered(
        userId: 'u',
        enabled: true,
        radiusMi: 1,
        trigger: 'background',
      ),
      isTrue,
    );
  }

  test(
    'newer distant broad sparse cannot downgrade older local dense',
    () async {
      final m = merchant(
        'local',
        0.0008,
      ); // 89 m, outside the dense complete circle.
      await row(
        center: 0,
        coverage: 40,
        fetched: now.subtract(const Duration(minutes: 2)),
        merchants: [m],
      );
      await row(
        center: 0.006,
        coverage: 1500,
        fetched: now.subtract(const Duration(minutes: 1)),
        merchants: [m],
      );
      final search = _Offline();
      await register(search);
      expect(search.calls, 0);
      expect(zones.single['dense'], isTrue);
      // The user's wait; the dense minimum is applied natively.
      expect(zones.single['dwell_seconds'], 10);
    },
  );

  test(
    'unsaturated batch outlier does not inherit tiny aggregate density',
    () async {
      var calls = 0;
      final provider = GooglePlacesProvider(
        proxyUrl: 'https://example.invalid/places/nearby',
        client: MockClient((_) async {
          calls++;
          return http.Response(
            jsonEncode({
              'places': [
                for (var i = 0; i < (calls == 2 ? 1 : 20); i++)
                  {
                    'id': calls == 2 ? 'outlier' : 'near-$i',
                    'displayName': {'text': 'Store'},
                    'primaryType': 'store',
                    'location': {
                      'latitude': calls == 2 ? 0.0072 : i * 0.00001,
                      'longitude': 0,
                    },
                  },
              ],
            }),
            200,
          );
        }),
      );
      await register(provider);
      expect(calls, inInclusiveRange(2, 9));
      final outlier = zones.singleWhere((z) => z['geofence_id'] == 'm_outlier');
      expect(outlier.containsKey('dense'), isFalse);
      expect(outlier['dwell_seconds'], 10);
      expect(
        zones.firstWhere((z) => z['geofence_id'] == 'm_near-0')['dense'],
        isTrue,
      );
      final fresh = jsonEncode(zones);
      final freshCalls = calls;
      await register(provider);
      expect(calls, freshCalls);
      expect(jsonEncode(zones), fresh);
    },
  );

  test(
    'offline fallback preserves valid local dense and merchant union',
    () async {
      await row(
        center: 0,
        coverage: 40,
        fetched: now.subtract(const Duration(minutes: 1)),
        merchants: [merchant('local', 0)],
      );
      await row(
        center: 0.002,
        coverage: 40,
        fetched: now.subtract(const Duration(minutes: 1)),
        merchants: [merchant('other', 0.002)],
      );
      final search = _Offline();
      await register(search, lat: 0.001);
      expect(search.calls, 1);
      expect(zones, hasLength(2));
      expect(zones.every((z) => z['dense'] == true), isTrue);
    },
  );

  test('query selection isolates context as well as merchants', () async {
    await row(
      center: 0,
      coverage: 1000,
      fetched: now.subtract(const Duration(minutes: 2)),
      merchants: [merchant('local', 0)],
    );
    await row(
      center: 0.0001,
      coverage: 40,
      fetched: now.subtract(const Duration(minutes: 1)),
      merchants: [merchant('local', 0)],
      query: 'other-selection',
    );
    await register(_Offline());
    expect(zones.single['dense'], isFalse);
    expect(zones.single['dwell_seconds'], 10);
  });

  test(
    'local newer sparse downgrades dense without pinning ever-dense',
    () async {
      final m = merchant('local', 0);
      await row(
        center: 0,
        coverage: 40,
        fetched: now.subtract(const Duration(minutes: 2)),
        merchants: [m],
      );
      await row(
        center: 0.0001,
        coverage: 1000,
        fetched: now.subtract(const Duration(minutes: 1)),
        merchants: [m],
      );
      await register(_Offline());
      expect(zones.single['dense'], isFalse);
      expect(zones.single['dwell_seconds'], 10);
    },
  );

  test('merchant dedup does not discard older footprint evidence', () async {
    final older = merchant('local', 0);
    await row(
      center: 0,
      coverage: 40,
      fetched: now.subtract(const Duration(minutes: 2)),
      merchants: [older],
    );
    await row(
      center: 0.006,
      coverage: 1500,
      fetched: now.subtract(const Duration(minutes: 1)),
      merchants: [
        NearbyMerchant(
          id: 'local',
          name: 'New name',
          lat: 0.0001,
          lng: 0,
          distanceMi: 0,
          placeType: 'store',
        ),
      ],
    );
    await register(_Offline());
    expect(zones.single['dense'], isTrue);
    final option = (zones.single['options'] as List).single as Map;
    expect(option['name'], 'New name');
    expect(option['lat'], 0.0001);
  });

  test(
    'stale offline merchants remain usable but context stays unknown',
    () async {
      await row(
        center: 0,
        coverage: 40,
        fetched: now.subtract(const Duration(days: 8)),
        merchants: [merchant('local', 0)],
      );
      await register(_Offline());
      expect(zones.single.containsKey('dense'), isFalse);
      expect(zones.single['dwell_seconds'], 10);
    },
  );

  test(
    'fresh and cached provider payloads match; timestamps do not alter payload',
    () async {
      var calls = 0;
      final provider = GooglePlacesProvider(
        proxyUrl: 'https://example.invalid/places/nearby',
        client: MockClient((_) async {
          calls++;
          return http.Response(
            jsonEncode({
              'places': [
                {
                  'id': 'local',
                  'displayName': {'text': 'Store'},
                  'primaryType': 'store',
                  'location': {'latitude': 0.0001, 'longitude': 0},
                },
                {
                  // ~222 m out: the reply covers that far, so the cache can
                  // stand in for it at the user's point.
                  'id': 'far',
                  'displayName': {'text': 'Far store'},
                  'primaryType': 'store',
                  'location': {'latitude': 0.002, 'longitude': 0},
                },
              ],
            }),
            200,
          );
        }),
      );
      await register(provider);
      final fresh = jsonEncode(zones);
      await register(provider);
      expect(jsonEncode(zones), fresh);
      final callsAfterFresh = calls;
      await db.update('merchant_search_cache', {
        'fetched_at': DateTime.now()
            .subtract(const Duration(minutes: 1))
            .millisecondsSinceEpoch,
      });
      await register(provider);
      expect(calls, callsAfterFresh);
      expect(jsonEncode(zones), fresh);
      // A short reply is not dense, however close its stores.
      expect(
        zones.singleWhere((z) => z['geofence_id'] == 'm_local')['dense'],
        isFalse,
      );
    },
  );

  test(
    'mixed cluster is dense when any member has local dense evidence',
    () async {
      await row(
        center: 0,
        coverage: 40,
        fetched: now.subtract(const Duration(minutes: 2)),
        merchants: [merchant('a', 0), merchant('b', 0.0001)],
      );
      // This row is local to b only (a is over 150 m away).
      await row(
        center: 0.0014,
        coverage: 1000,
        fetched: now.subtract(const Duration(minutes: 1)),
        merchants: [merchant('a', 0), merchant('b', 0.0001)],
      );
      await register(_Offline());
      expect(zones, hasLength(1));
      expect(zones.single['dense'], isTrue);
      expect((zones.single['options'] as List), hasLength(2));
    },
  );

  test('sparse plus unknown cluster remains unknown', () async {
    await row(
      center: 0,
      coverage: 1000,
      fetched: now.subtract(const Duration(minutes: 1)),
      merchants: [merchant('a', 0.0013), merchant('b', 0.0015)],
    );
    await register(_Offline());
    expect(zones, hasLength(1));
    expect(zones.single.containsKey('dense'), isFalse);
  });

  test('persisting typed evidence keeps its actual fetch time', () async {
    final fetched = now.subtract(const Duration(minutes: 3));
    await TileCache().write(
      userId: 'u',
      lat: 0,
      lng: 0,
      queryKey: key,
      result: NearbySearchResult(
        centerLat: 0,
        centerLng: 0,
        coveredM: 1000,
        merchants: [merchant('local', 0)],
        arrivalContext: [
          ArrivalContextEvidence(
            queryKey: key,
            centerLat: 0,
            centerLng: 0,
            coveredM: 1000,
            partial: false,
            capReachM: null,
            fetchedAt: fetched,
          ),
        ],
      ),
    );
    final cached = (await TileCache().read(lat: 0, lng: 0, queryKey: key))!;
    expect(cached.arrivalContext.single.queryKey, key);
    expect(
      cached.arrivalContext.single.fetchedAt.millisecondsSinceEpoch,
      fetched.millisecondsSinceEpoch,
    );
    expect(
      resolveArrivalContext(
        merchants: cached.merchants,
        evidence: cached.arrivalContext,
        queryKey: key,
        now: now,
      )['local'],
      isFalse,
    );
  });
}

class _Offline extends MerchantSearchProvider {
  int calls = 0;
  @override
  Future<NearbySearchResult> nearbyCovered({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async {
    calls++;
    throw Exception('offline');
  }
}

class _Location extends LocationService {
  _Location(this.lat);
  final double lat;
  @override
  Future<({double lat, double lng, double accuracyM})> getOneShot({
    bool sharp = false,
  }) async => (lat: lat, lng: 0.0, accuracyM: 10.0);
  @override
  Future<LocationPermission> currentPermission() async =>
      LocationPermission.always;
}
