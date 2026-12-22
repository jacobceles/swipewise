import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/brand_resolver.dart';
import 'package:swipewise/api/types.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/nearby/location_service.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/nearby/merchant_search_provider.dart';
import 'package:swipewise/nearby/tile_cache.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';

/// Measured on a Pixel (2026-12-22): the saved list was on the phone, but every
/// open waited 6-10 s for a new location before showing it.
void main() {
  late _Android android;
  late _Cache cache;
  late _Search search;
  late ProviderContainer container;
  late List<String> shown;

  Future<void> settle() =>
      Future<void>.delayed(const Duration(milliseconds: 20));

  void open() {
    container = ProviderContainer(
      overrides: [
        sessionProvider.overrideWithValue(
          Session.from(AuthState(isLoggedIn: true, userId: 'u')),
        ),
        nearbyEnabledProvider.overrideWith(_On.new),
        permissionGateCompleteProvider.overrideWith(_GateDone.new),
        cardsProvider.overrideWith((_) async => [_CardFake()]),
        nearbyRadiusProvider.overrideWith(_Radius.new),
        nearbyPlaceTypesProvider.overrideWith(_Types.new),
        cardPreferenceOrderProvider.overrideWith(_Order.new),
        travelIsForeignProvider.overrideWith((_) async => false),
        dataRepositoryProvider.overrideWithValue(_Repo()),
        tileCacheProvider.overrideWithValue(cache),
        merchantSearchProvider.overrideWithValue(search),
      ],
    );
    addTearDown(container.dispose);
    container.listen(nearbyMerchantsProvider, (_, next) {
      final names = next.value?.map((m) => m.name).join(',');
      if (!next.isLoading && names != null) shown.add(names);
    }, fireImmediately: true);
  }

  setUp(() {
    android = _Android();
    final original = GeolocatorPlatform.instance;
    GeolocatorPlatform.instance = android;
    addTearDown(() => GeolocatorPlatform.instance = original);
    cache = _Cache({1.0: 'Saved Store', 2.0: 'Other Store'});
    search = _Search();
    shown = [];
  });

  test(
    'the saved list shows while Android still looks for a location',
    () async {
      android.last = _at(1, age: const Duration(seconds: 30));
      open();
      await settle();
      expect(shown, ['Saved Store']);
      expect(search.calls, 0);
    },
  );

  test('the new location then corrects the list', () async {
    android.last = _at(1, age: const Duration(seconds: 30));
    open();
    await settle();
    android.live.complete(_at(2));
    await settle();
    expect(shown.last, 'Other Store');
  });

  test('an old position is not used: the phone may be miles away', () async {
    android.last = _at(1, age: savedStoresMaxAge + const Duration(seconds: 1));
    open();
    await settle();
    expect(shown, isEmpty);
  });

  test('an area with no saved list waits, and is searched only once', () async {
    android.last = _at(3, age: const Duration(seconds: 30));
    open();
    await settle();
    expect(shown, isEmpty);
    expect(search.calls, 0);
    android.live.complete(_at(3));
    await settle();
    expect(shown, ['Found Store']);
    expect(search.calls, 1);
  });

  for (final (name, off) in [('switched off', true), ('not allowed', false)]) {
    test('location $name shows its card, never a saved list', () async {
      android.last = _at(1);
      off ? android.on = false : android.permission = LocationPermission.denied;
      open();
      await settle();
      expect(shown, isEmpty);
      expect(
        container.read(nearbyMerchantsProvider).error,
        off ? isA<LocationServiceDisabled>() : isA<LocationDenied>(),
      );
    });
  }
}

/// Android: the last-known position answers at once, [live] is still looking.
class _Android extends GeolocatorPlatform {
  bool on = true;
  LocationPermission permission = LocationPermission.whileInUse;
  Position? last;
  final live = Completer<Position>();

  @override
  Future<bool> isLocationServiceEnabled() async => on;

  @override
  Future<LocationPermission> checkPermission() async => permission;

  @override
  Future<Position?> getLastKnownPosition({
    bool forceLocationManager = false,
  }) async => last;

  @override
  Future<Position> getCurrentPosition({LocationSettings? locationSettings}) =>
      live.future;
}

Position _at(double lat, {Duration age = Duration.zero}) => Position(
  latitude: lat,
  longitude: 0,
  timestamp: DateTime.now().subtract(age),
  accuracy: 5,
  altitude: 0,
  altitudeAccuracy: 0,
  heading: 0,
  headingAccuracy: 0,
  speed: 0,
  speedAccuracy: 0,
);

/// One saved store per latitude.
class _Cache extends TileCache {
  _Cache(this.saved);
  final Map<double, String> saved;

  @override
  Future<NearbySearchResult?> read({
    required double lat,
    required double lng,
    String queryKey = '',
    bool allowDegraded = false,
  }) async => saved[lat] == null ? null : _result(saved[lat]!, lat);

  @override
  Future<void> write({
    required double lat,
    required double lng,
    required NearbySearchResult result,
    String queryKey = '',
  }) async {}
}

class _Search extends Fake implements MerchantSearchProvider {
  int calls = 0;

  @override
  Future<NearbySearchResult> nearbyCovered({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async {
    calls++;
    return _result('Found Store', lat);
  }
}

NearbySearchResult _result(String name, double lat) => NearbySearchResult(
  merchants: [
    NearbyMerchant(id: name, name: name, lat: lat, lng: 0, distanceMi: 0),
  ],
  centerLat: lat,
  centerLng: 0,
  coveredM: 1000,
);

class _Repo extends Fake implements DataRepository {
  @override
  BrandResolver loadBrandResolver() => BrandResolver.fromDefaultRegistry();

  @override
  Future<BestCardLookup> queryBestCardByCategory(
    String userId, {
    List<String> cardPreferenceOrder = const [],
    bool isForeign = false,
  }) async => BestCardLookup.empty;

  @override
  Future<CardPick?> queryBestCatchAllCard(
    String userId, {
    List<String> cardPreferenceOrder = const [],
    bool isForeign = false,
  }) async => null;
}

class _CardFake extends Fake implements CardSummary {}

class _On extends NearbyEnabledNotifier {
  @override
  bool build() => true;
}

class _GateDone extends PermissionGateCompleteNotifier {
  @override
  bool build() => true;
}

class _Radius extends NearbyRadiusNotifier {
  @override
  int build() => 5;
}

class _Types extends NearbyPlaceTypesNotifier {
  @override
  Set<String> build() => const {};
}

class _Order extends CardPreferenceOrderNotifier {
  @override
  Future<List<String>> build() async => const [];
}
