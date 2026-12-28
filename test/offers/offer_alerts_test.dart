import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/reward_category_mapper.dart';
import 'package:swipewise/nearby/geofence_manager.dart';
import 'package:swipewise/nearby/location_service.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/nearby/merchant_search_provider.dart';
import 'package:swipewise/nearby/tile_cache.dart';
import 'package:swipewise/offers/offer_models.dart';
import 'package:swipewise/offers/offer_providers.dart';
import 'package:swipewise/offers/offer_repository.dart';
import 'package:swipewise/providers/app_effects.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';

import '../support/nearby_fakes.dart';
import 'offer_samples.dart';

/// What an arrival alert is given to say about bank offers, and when.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  setUpAll(() async {
    await initCategoryRegistry();
    await initBrandRegistry();
  });

  final flex = sampleCard('flex', 'Freedom Flex', lastFour: '1234');
  final cafe = onCards(sampleOffer('Harvest Bowl'), [flex]);

  Future<Map<Object?, Object?>> registeredAt(double lat, double lng) async {
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      ),
    );
    final db = await DatabaseHelper().database;
    await db.insert('users', {'id': 'me', 'identifier': 'You'});
    await db.insert('cards', {
      'id': 'flex',
      'user_id': 'me',
      'source': 'manual',
      'name': 'Freedom Flex',
      'last_four': '1234',
    });
    Map<Object?, Object?>? sent;
    const channel = MethodChannel('com.appsoflife/geofence');
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          ..setMockMethodCallHandler(channel, (call) async {
            if (call.method == 'accountEpoch') return 7;
            if (call.method == 'registerSet') {
              sent = call.arguments as Map<Object?, Object?>;
              return 1;
            }
            return null;
          });
    try {
      final done = await GeofenceManager(
        cache: TileCache(),
        search: _Search(lat, lng),
        location: _Location(lat, lng),
        repo: DataRepository(),
        offers: _Offers([cafe]),
      ).ensureRegistered(userId: 'me', enabled: true, radiusMi: 1);
      expect(done, isTrue);
    } finally {
      messenger.setMockMethodCallHandler(channel, null);
      await db.close();
      DatabaseHelper.setTestDatabaseFactory(null);
    }
    final zone = (sent!['zones'] as List).single as Map;
    return (zone['options'] as List).single as Map<Object?, Object?>;
  }

  test('a US store gets its offer and the day it ends', () async {
    final option = await registeredAt(39.74, -104.99);
    expect(option['offer'], '10% back, up to \$5, on Freedom Flex ••1234');
    expect(option['offer_ends_at'], cafe.offer.endsAt?.millisecondsSinceEpoch);
    expect(option['offer_key'], cafe.alertKey);
  });

  test('a store abroad gets none', () async {
    final option = await registeredAt(43.6532, -79.3832);
    expect(option.containsKey('offer'), isFalse);
    expect(option.containsKey('offer_ends_at'), isFalse);
  });

  testWidgets('a new or used offer registers the stores again, an online one '
      'does not', (tester) async {
    final manager = _Manager();
    final sent = <Object?>[];
    const channel = MethodChannel('com.appsoflife/geofence');
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
      call,
    ) async {
      if (call.method == 'currentOffers') {
        sent.add((call.arguments as Map)['keys']);
      }
      return null;
    });
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        channel,
        null,
      ),
    );
    var offers = [cafe];
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(() => _SignedIn()),
        nearbyEnabledProvider.overrideWith(NearbyOn.new),
        nearbyRadiusProvider.overrideWith(_OneMile.new),
        nearbyPlaceTypesProvider.overrideWith(_EveryPlace.new),
        permissionGateCompleteProvider.overrideWith(GateDone.new),
        cardsProvider.overrideWith((_) async => [flex]),
        cardPreferenceOrderProvider.overrideWith(_NoOrder.new),
        geofenceManagerProvider.overrideWithValue(manager),
        offersProvider.overrideWith((_) async => offers),
      ],
    );
    addTearDown(container.dispose);
    await tester.pump();
    container.listen(geofenceBootstrapProvider, (_, _) {});
    await tester.pump(const Duration(seconds: 2));
    expect(manager.runs, 1);

    Future<void> now(List<OfferWithCards> list) async {
      offers = list;
      container.invalidate(offersProvider);
      await tester.pump(const Duration(seconds: 2));
    }

    await now([cafe]);
    expect(manager.runs, 1);
    await now([
      cafe,
      onCards(sampleOffer('B', channel: OfferChannel.online), [flex]),
    ]);
    expect(manager.runs, 1);
    await now([
      onCards(sampleOffer('Harvest Bowl'), [flex], state: OfferState.used),
    ]);
    expect(manager.runs, 2);
    // Also when that registration fails, the used one is off the list.
    expect(sent, [
      [cafe.alertKey],
      <String>[],
    ]);
  });
}

class _SignedIn extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'me');
}

class _OneMile extends NearbyRadiusNotifier {
  @override
  int build() => 1;
}

class _EveryPlace extends NearbyPlaceTypesNotifier {
  @override
  Set<String> build() => const {};
}

class _NoOrder extends CardPreferenceOrderNotifier {
  @override
  Future<List<String>> build() async => const [];
}

class _Offers extends OfferRepository {
  _Offers(this.all);
  final List<OfferWithCards> all;
  @override
  Future<List<OfferWithCards>> offers(
    String userId, {
    OfferLogin? login,
    DateTime? now,
  }) async => all;
}

class _Manager extends Fake implements GeofenceManager {
  int runs = 0;
  @override
  Future<bool> ensureRegistered({
    required String userId,
    required bool enabled,
    required int radiusMi,
    List<String> cardPreferenceOrder = const [],
    Set<String>? categoryIds,
    String trigger = 'app',
    bool savedOnly = false,
    ({double lat, double lng})? at,
  }) async {
    runs++;
    return true;
  }
}

class _Location extends LocationService {
  _Location(this.lat, this.lng);
  final double lat;
  final double lng;
  @override
  Future<({double lat, double lng, double accuracyM})> getOneShot({
    bool sharp = false,
  }) async => (lat: lat, lng: lng, accuracyM: 10.0);
  @override
  Future<LocationPermission> currentPermission() async =>
      LocationPermission.always;
}

class _Search extends MerchantSearchProvider {
  _Search(this.lat, this.lng);
  final double lat;
  final double lng;
  @override
  Future<NearbySearchResult> nearbyCovered({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async => NearbySearchResult(
    centerLat: lat,
    centerLng: lng,
    coveredM: 1000,
    merchants: [
      NearbyMerchant(
        id: 'bowl',
        name: 'Harvest Bowl',
        placeType: 'restaurant',
        lat: lat,
        lng: lng,
        distanceMi: 0,
      ),
    ],
  );
}
