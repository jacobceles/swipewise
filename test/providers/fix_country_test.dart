import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
// ignore: depend_on_referenced_packages
import 'package:geocoding_platform_interface/geocoding_platform_interface.dart'
    as geo;
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/brand_resolver.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/types.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/nearby/merchant_search_provider.dart';
import 'package:swipewise/nearby/tile_cache.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/screens/advisor_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../real_font.dart';

/// Crossing the border with the app open listed US stores with Canadian rates
/// under "You're abroad" (emulator, 2026-12-26): the list took a new fix, the
/// country an older one. City centres.
const _ottawa = (45.4215, -75.6972);
const _syracuse = (43.0481, -76.1474);
const _buffalo = (42.8864, -78.8784); // within 40 km of the border

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  setUpAll(() async {
    GoogleFonts.config.allowRuntimeFetching = false;
    await loadRealFont();
  });

  late _Android android;
  late _Search search;
  late _Repo repo;
  late _Geocoder geocoder;

  setUp(() {
    android = _Android();
    search = _Search();
    repo = _Repo();
    geocoder = _Geocoder();
    final location = GeolocatorPlatform.instance;
    final geocoding = geo.GeocodingPlatformFactory.instance;
    GeolocatorPlatform.instance = android;
    geo.GeocodingPlatformFactory.instance = geocoder;
    addTearDown(() {
      GeolocatorPlatform.instance = location;
      if (geocoding != null) geo.GeocodingPlatformFactory.instance = geocoding;
    });
  });

  ProviderContainer open({bool stores = true, List<Object> also = const []}) {
    final container = ProviderContainer(
      overrides: [
        sessionProvider.overrideWithValue(
          Session.from(AuthState(isLoggedIn: true, userId: 'u')),
        ),
        nearbyEnabledProvider.overrideWith(stores ? _On.new : _Off.new),
        permissionGateCompleteProvider.overrideWith(_Gate.new),
        cardsProvider.overrideWith((_) async => [_CardFake()]),
        nearbyRadiusProvider.overrideWith(_Radius.new),
        nearbyPlaceTypesProvider.overrideWith(_Types.new),
        cardPreferenceOrderProvider.overrideWith(_Order.new),
        dataRepositoryProvider.overrideWithValue(repo),
        tileCacheProvider.overrideWithValue(_NoCache()),
        merchantSearchProvider.overrideWithValue(search),
        ...also.cast(),
      ],
    );
    addTearDown(container.dispose);
    return container;
  }

  /// Opens the Stores list and what else shows the country.
  ProviderContainer openStores() {
    final container = open();
    container.listen(nearbyMerchantsProvider, (_, _) {});
    container.listen(travelIsForeignProvider, (_, _) {});
    return container;
  }

  Future<String?> country(ProviderContainer c) =>
      c.read(currentCountryProvider.future);

  test('a refresh after crossing the border ranks for the new fix', () async {
    android.last = _at(_ottawa, const Duration(minutes: 1));
    android.fix = _at(_ottawa);
    final container = openStores();
    await container.read(nearbyMerchantsProvider.future);
    expect(repo.countries.last, 'CA');
    expect(await container.read(travelIsForeignProvider.future), isTrue);

    // Android's last-known position still says Ottawa.
    android.fix = _at(_syracuse);
    repo.countries.clear();
    container.invalidate(foundStoresProvider);
    await container.read(nearbyMerchantsProvider.future);
    await pumpEventQueue();
    expect(repo.countries, everyElement('US'));
    expect(repo.countries, isNotEmpty);
    expect(await country(container), 'US');
    expect(await container.read(travelIsForeignProvider.future), isFalse);
    expect((android.requests, search.calls), (2, 2), reason: 'one per refresh');
  });

  test('a last-known fix too old at open gives way to the new one', () async {
    android.last = _at(_syracuse, const Duration(hours: 2));
    android.fix = _at(_ottawa);
    final container = openStores();
    expect(await country(container), isNull);
    await container.read(nearbyMerchantsProvider.future);
    expect(repo.countries.last, 'CA');
    expect(await container.read(travelIsForeignProvider.future), isTrue);

    // A bank sync ends: that older position must not undo it.
    container.read(walletGenerationProvider.notifier).bump();
    expect(await country(container), 'CA');
  });

  test('a slow last-known read never overwrites a newer fix', () async {
    final slow = Completer<Position?>();
    android.slowLast = slow.future;
    final container = openStores();
    await pumpEventQueue();
    android.slowLast = null;
    android.last = _at(_ottawa, const Duration(minutes: 1));
    container
        .read(ownFixProvider.notifier)
        .report(lat: _syracuse.$1, lng: _syracuse.$2, at: DateTime.now());
    slow.complete(android.last);
    await pumpEventQueue();
    expect(await country(container), 'US');
    // Nor does a fix of the app's own that arrives late.
    container
        .read(ownFixProvider.notifier)
        .report(
          lat: _ottawa.$1,
          lng: _ottawa.$2,
          at: DateTime.now().subtract(const Duration(seconds: 30)),
        );
    expect(await country(container), 'US');
  });

  test('a newer last-known position decides after a move', () async {
    android.fix = _at(_ottawa, const Duration(minutes: 20));
    final container = openStores();
    await container.read(nearbyMerchantsProvider.future);
    expect(await country(container), 'CA');
    android.last = _at(_syracuse, const Duration(minutes: 8));
    container.invalidate(currentCountryProvider);
    expect(await country(container), 'US');
  });

  test('near a border the list waits for no geocoder, whose answer only ranks '
      'it again', () async {
    android.fix = _at(_buffalo);
    final container = openStores();
    await container
        .read(nearbyMerchantsProvider.future)
        .timeout(const Duration(seconds: 1));
    expect(repo.countries.last, isNull);
    geocoder.answer.complete([const geo.Placemark(isoCountryCode: 'US')]);
    await pumpEventQueue();
    await container.read(nearbyMerchantsProvider.future);
    expect(repo.countries.last, 'US');
    expect((android.requests, search.calls), (1, 1));
  });

  group('offline near a border the mobile network ranks, until the geocoder '
      'answers', () {
    Future<ProviderContainer> offline(ProviderContainer container) async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      const channel = MethodChannel('com.appsoflife/geofence');
      messenger.setMockMethodCallHandler(channel, (_) async => 'ca');
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      android.fix = android.last = _at(_buffalo);
      geocoder.answer
        ..future.ignore()
        ..completeError(Exception('offline'));
      return container;
    }

    // Back online, standing at the very same place.
    void online() =>
        geocoder.answer = Completer()
          ..complete([const geo.Placemark(isoCountryCode: 'US')]);

    for (final (name, recheck) in [
      ('refresh', (ProviderContainer c) => c.invalidate(foundStoresProvider)),
      (
        'sync',
        (ProviderContainer c) =>
            c.read(walletGenerationProvider.notifier).bump(),
      ),
    ]) {
      test('after a $name', () async {
        final container = await offline(openStores());
        await container.read(nearbyMerchantsProvider.future);
        await pumpEventQueue();
        expect(await country(container), 'CA');
        online();
        android.fix = _at(_buffalo);
        recheck(container);
        await pumpEventQueue();
        expect(await country(container), 'US');
      });
    }

    testWidgets('after a resume or a pull', (tester) async {
      final container = await offline(open(stores: false));
      late WidgetRef ref;
      await tester.pumpWidget(
        UncontrolledProviderScope(
          container: container,
          child: Consumer(
            builder: (_, r, _) {
              ref = r;
              r.watch(currentCountryProvider);
              return const SizedBox.shrink();
            },
          ),
        ),
      );
      Future<void> settle() async {
        for (var i = 0; i < 5; i++) {
          await tester.runAsync(pumpEventQueue);
          await tester.pump();
        }
      }

      await settle();
      expect(container.read(currentCountryProvider).value, 'CA');
      online();
      recheckCountry(ref);
      await settle();
      expect(container.read(currentCountryProvider).value, 'US');
      await tester.pumpWidget(const SizedBox.shrink());
    });
  });

  for (final (view, stores) in [
    (AdvisorView.categories, true),
    (AdvisorView.brands, true),
    // Stores switched off: only Android's last-known position, no new fix.
    (AdvisorView.categories, false),
  ]) {
    testWidgets('pulling ${view.name} rechecks the country'
        '${stores ? '' : ', stores off'}', (tester) async {
      android.last = _at(_ottawa, const Duration(minutes: 1));
      final container = open(
        stores: stores,
        also: [
          advisorViewProvider.overrideWith(() => _View(view)),
          categoryTilesProvider.overrideWith((_) async => []),
          brandTilesProvider.overrideWith((_) async => []),
          noForeignFeeCardsProvider.overrideWith((_) async => []),
        ],
      );
      Future<String?> now() async {
        for (var i = 0; i < 10; i++) {
          await tester.runAsync(pumpEventQueue);
          await tester.pump(const Duration(milliseconds: 300));
        }
        return container.read(currentCountryProvider).value;
      }

      await tester.pumpWidget(
        UncontrolledProviderScope(
          container: container,
          child: MaterialApp(theme: darkTheme(), home: const AdvisorScreen()),
        ),
      );
      expect(await now(), 'CA');
      stores
          ? android.fix = _at(_syracuse)
          : android.last = _at(_syracuse, const Duration(seconds: 5));
      await tester.fling(
        find.byType(Scrollable).last,
        const Offset(0, 400),
        1000,
      );
      expect(await now(), 'US');
      expect((android.requests, search.calls), (stores ? 1 : 0, 0));
      await tester.pumpWidget(const SizedBox.shrink());
    });
  }
}

Position _at((double, double) place, [Duration age = Duration.zero]) =>
    Position(
      latitude: place.$1,
      longitude: place.$2,
      timestamp: DateTime.now().subtract(age),
      accuracy: 5,
      altitude: 0,
      altitudeAccuracy: 0,
      heading: 0,
      headingAccuracy: 0,
      speed: 0,
      speedAccuracy: 0,
    );

class _Android extends GeolocatorPlatform {
  Position? last;
  Future<Position?>? slowLast;
  Position? fix;
  int requests = 0;

  @override
  Future<bool> isLocationServiceEnabled() async => true;

  @override
  Future<LocationPermission> checkPermission() async =>
      LocationPermission.whileInUse;

  @override
  Future<Position?> getLastKnownPosition({
    bool forceLocationManager = false,
  }) async => slowLast ?? last;

  @override
  Future<Position> getCurrentPosition({LocationSettings? locationSettings}) {
    requests++;
    return fix == null ? Completer<Position>().future : Future.value(fix);
  }
}

class _Geocoder extends geo.GeocodingPlatformFactory {
  var answer = Completer<List<geo.Placemark>>();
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
  }) => owner.answer.future;
}

class _NoCache extends TileCache {
  @override
  Future<NearbySearchResult?> read({
    required double lat,
    required double lng,
    String queryKey = '',
    bool allowDegraded = false,
  }) async => null;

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
    return NearbySearchResult(
      merchants: [
        NearbyMerchant(id: 's', name: 'S', lat: lat, lng: lng, distanceMi: 0),
      ],
      centerLat: lat,
      centerLng: lng,
      coveredM: 1000,
    );
  }
}

class _Repo extends Fake implements DataRepository {
  final countries = <String?>[];

  @override
  BrandResolver loadBrandResolver() => BrandResolver.fromDefaultRegistry();

  @override
  Future<String?> homeCountry(String userId) async => 'US';

  @override
  Future<BestCardLookup> queryBestCardByCategory(
    String userId, {
    List<String> cardPreferenceOrder = const [],
    String? currentCountry,
  }) async {
    countries.add(currentCountry);
    return BestCardLookup.empty;
  }

  @override
  Future<CardPick?> queryBestCatchAllCard(
    String userId, {
    List<String> cardPreferenceOrder = const [],
    String? currentCountry,
  }) async => null;
}

class _CardFake extends Fake implements CardSummary {}

class _On extends NearbyEnabledNotifier {
  @override
  bool build() => true;
}

class _Off extends NearbyEnabledNotifier {
  @override
  bool build() => false;
}

class _Gate extends PermissionGateCompleteNotifier {
  @override
  bool build() => true;
}

class _View extends AdvisorViewNotifier {
  _View(this.view);
  final AdvisorView view;

  @override
  AdvisorView build() => view;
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
