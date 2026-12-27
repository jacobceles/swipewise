import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
// ignore: depend_on_referenced_packages
import 'package:geocoding_platform_interface/geocoding_platform_interface.dart'
    as geo;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/catalog_repository.dart';
import 'package:swipewise/api/reward_engine.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  test(
    'uncertain country does not block local rankings and later refreshes travel',
    () async {
      DatabaseHelper.setTestDatabaseFactory(
        () => databaseFactoryFfi.openDatabase(
          inMemoryDatabasePath,
          options: OpenDatabaseOptions(
            version: 1,
            onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
            onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
          ),
        ),
      );
      final db = await DatabaseHelper().database;
      await db.insert('users', {'id': 'local:guest', 'identifier': 'You'});
      final originalLocation = GeolocatorPlatform.instance;
      final originalGeocoder = geo.GeocodingPlatformFactory.instance;
      final geocoder = _Geocoder();
      final location = _Location();
      GeolocatorPlatform.instance = location;
      geo.GeocodingPlatformFactory.instance = geocoder;
      final container = ProviderContainer(
        overrides: [
          authProvider.overrideWith(_Guest.new),
          catalogSnapshotProvider.overrideWith(
            (ref) async => CatalogSnapshot(
              products: {
                'p': const CardProduct(
                  id: 'p',
                  issuer: 'x',
                  displayName: 'P',
                  catalogVersion: 't',
                ),
              },
              rulesByProduct: const {},
              exclusionsByRule: const {},
              pointSystems: const {},
            ),
          ),
          cardLinksProvider.overrideWith(
            (ref) async => [
              const LinkedCard(
                cardId: 'c',
                cardProductId: 'p',
                cardName: 'Card',
              ),
            ],
          ),
          bonusSelectionsProvider.overrideWith((ref) async => {}),
        ],
      );
      final sub = container.listen(travelIsForeignProvider, (_, _) {});
      final rankingSub = container.listen(engineRankerProvider, (_, _) {});
      addTearDown(() async {
        sub.close();
        rankingSub.close();
        container.dispose();
        GeolocatorPlatform.instance = originalLocation;
        if (originalGeocoder != null) {
          geo.GeocodingPlatformFactory.instance = originalGeocoder;
        }
        await db.close();
        DatabaseHelper.setTestDatabaseFactory(null);
      });
      expect(await DataRepository().homeCountry('local:guest'), 'US');
      expect(
        await container
            .read(travelIsForeignProvider.future)
            .timeout(const Duration(seconds: 1)),
        isFalse,
      );
      await geocoder.started.future;
      expect(
        geocoder.result.isCompleted,
        isFalse,
        reason:
            'the ranking input completed while the OS lookup is still pending',
      );
      expect(
        (await container
                .read(engineRankerProvider.future)
                .timeout(const Duration(seconds: 1)))!
            .currentCountry,
        isNull,
      );
      geocoder.result.complete([const geo.Placemark(isoCountryCode: 'CA')]);
      await pumpEventQueue();
      expect(
        await container.read(travelIsForeignProvider.future),
        isTrue,
        reason: 'completion must invalidate the FX-fee ranking input',
      );
      expect(
        (await container.read(engineRankerProvider.future))!.currentCountry,
        'CA',
      );

      // A <1 km move across the border must not reuse a broad spatial cache.
      location.lat = 48.999;
      geocoder.result = Completer<List<geo.Placemark>>();
      container.invalidate(currentCountryProvider);
      expect(
        await container.read(travelIsForeignProvider.future),
        isTrue,
        reason: 'the last known country counts until the new one is known',
      );
      await pumpEventQueue();
      expect(geocoder.calls, 2);
      geocoder.result.complete([const geo.Placemark(isoCountryCode: 'US')]);
      await pumpEventQueue();
      expect(await container.read(travelIsForeignProvider.future), isFalse);

      // Interior points do not start an OS request at all.
      location.lat = 51.05;
      location.lng = -114.07;
      container.invalidate(currentCountryProvider);
      expect(await container.read(travelIsForeignProvider.future), isTrue);
      expect(geocoder.calls, 2);

      // Travel keeps its 5-minute last-known limit; the 60 s limit is only
      // for registering store alerts. Relative to now so it never ages out.
      location.age = const Duration(minutes: 3);
      container.invalidate(currentCountryProvider);
      expect(await container.read(travelIsForeignProvider.future), isTrue);

      // The end of a bank sync looks again too.
      location.lat = 40;
      location.lng = -100;
      container.read(walletGenerationProvider.notifier).bump();
      expect(await container.read(travelIsForeignProvider.future), isFalse);
    },
  );

  test('abroad is decided again when cards or the catalog change', () async {
    final repo = _Home();
    var cards = 0;
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Guest.new),
        dataRepositoryProvider.overrideWithValue(repo),
        currentCountryProvider.overrideWith((_) async => 'US'),
        cardsProvider.overrideWith((_) async {
          cards++;
          return const [];
        }),
      ],
    );
    addTearDown(container.dispose);
    final sub = container.listen(travelIsForeignProvider, (_, _) {});
    addTearDown(sub.close);
    expect(await container.read(travelIsForeignProvider.future), isFalse);

    repo.home = 'CA'; // the first card, a Canadian one, is added
    container.invalidate(cardsProvider);
    await pumpEventQueue();
    expect(await container.read(travelIsForeignProvider.future), isTrue);
    expect(cards, 2);

    repo.home = 'US';
    container.read(catalogGenerationProvider.notifier).bump();
    await pumpEventQueue();
    expect(await container.read(travelIsForeignProvider.future), isFalse);
  });

  test(
    'the abroad banner names cards without a fee where the user is',
    () async {
      CardProduct product(
        String id,
        String? country,
        double? fee, {
        String? currency,
      }) => CardProduct(
        id: id,
        issuer: 'x',
        displayName: id,
        catalogVersion: 't',
        country: country,
        currency: currency,
        foreignTxFeePct: fee,
      );
      final products = [
        product('us-fee', null, 3),
        product('us-no-fee', 'US', 0),
        product('us-unknown', 'US', null),
        product('ca-fee', 'CA', 2.5),
        product('ca-unknown', 'CA', null),
        product('ca-in-usd', 'CA', null, currency: 'USD'),
      ];
      Future<List<String>> named(String? here) async {
        final container = ProviderContainer(
          overrides: [
            currentCountryProvider.overrideWith((_) async => here),
            catalogSnapshotProvider.overrideWith(
              (_) async => CatalogSnapshot(
                products: {for (final p in products) p.id: p},
                rulesByProduct: const {},
                exclusionsByRule: const {},
                pointSystems: const {},
              ),
            ),
            cardLinksProvider.overrideWith(
              (_) async => [
                for (final p in products)
                  LinkedCard(cardId: p.id, cardProductId: p.id, cardName: p.id),
              ],
            ),
          ],
        );
        addTearDown(container.dispose);
        final cards = await container.read(noForeignFeeCardsProvider.future);
        return [for (final c in cards) c.cardId];
      }

      expect(await named('CA'), ['us-no-fee', 'ca-fee', 'ca-unknown']);
      expect(await named('US'), [
        'us-fee',
        'us-no-fee',
        'us-unknown',
        'ca-in-usd',
      ]);
      expect(await named('FR'), ['us-no-fee']);
      expect(await named(null), ['us-no-fee']);
    },
  );
}

class _Guest extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'local:guest');
}

class _Location extends GeolocatorPlatform {
  double lat = 49.001;
  double lng = -110;
  Duration age = Duration.zero;
  @override
  Future<Position?> getLastKnownPosition({
    bool forceLocationManager = false,
  }) async => Position(
    latitude: lat,
    longitude: lng,
    timestamp: DateTime.now().subtract(age),
    accuracy: 5,
    altitude: 0,
    altitudeAccuracy: 0,
    heading: 0,
    headingAccuracy: 0,
    speed: 0,
    speedAccuracy: 0,
  );
}

class _Geocoder extends geo.GeocodingPlatformFactory {
  final started = Completer<void>();
  var result = Completer<List<geo.Placemark>>();
  int calls = 0;
  @override
  geo.Geocoding createGeocoding(geo.GeocodingCreationParams params) =>
      _Lookup(params, this);
}

class _Lookup extends geo.Geocoding {
  _Lookup(super.params, this.owner) : super.implementation();
  final _Geocoder owner;
  @override
  Future<List<geo.Placemark>> placemarkFromCoordinates(
    double latitude,
    double longitude, {
    Locale? locale,
  }) {
    if (!owner.started.isCompleted) owner.started.complete();
    owner.calls++;
    return owner.result.future;
  }
}

class _Home extends Fake implements DataRepository {
  String home = 'US';

  @override
  Future<String?> homeCountry(String userId) async => home;
}
