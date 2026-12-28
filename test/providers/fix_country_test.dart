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
import 'package:swipewise/nearby/location_service.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/screens/advisor_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../real_font.dart';
import '../support/nearby_fakes.dart';
import '../support/offer_fakes.dart';

/// Crossing the border with the app open listed US stores with Canadian rates
/// under "You're abroad" (emulator, 2026-12-26): the list took a new fix, the
/// country an older one. City centres.
const _ottawa = (45.4215, -75.6972);
const _syracuse = (43.0481, -76.1474);
const _buffalo = (42.8864, -78.8784); // within 40 km of the border
const _niagaraFalls = (43.0896, -79.0849); // in Canada, 28 km from Buffalo

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  setUpAll(() async {
    GoogleFonts.config.allowRuntimeFetching = false;
    await loadRealFont();
  });

  late FakeAndroid android;
  late FakeSearch search;
  late FakeRepo repo;
  late FakeGeocoder geocoder;

  setUp(() {
    android = FakeAndroid();
    search = FakeSearch();
    repo = FakeRepo();
    geocoder = FakeGeocoder();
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
        ...noOffers,
        sessionProvider.overrideWithValue(
          Session.from(AuthState(isLoggedIn: true, userId: 'u')),
        ),
        nearbyEnabledProvider.overrideWith(
          stores ? NearbyOn.new : NearbyOff.new,
        ),
        permissionGateCompleteProvider.overrideWith(GateDone.new),
        cardsProvider.overrideWith((_) async => [FakeCard()]),
        nearbyRadiusProvider.overrideWith(FixedRadius.new),
        nearbyPlaceTypesProvider.overrideWith(NoTypes.new),
        cardPreferenceOrderProvider.overrideWith(NoOrder.new),
        dataRepositoryProvider.overrideWithValue(repo),
        tileCacheProvider.overrideWithValue(NoCache()),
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
    android.last = positionAt(_ottawa, const Duration(minutes: 1));
    android.fix = positionAt(_ottawa);
    final container = openStores();
    await container.read(nearbyMerchantsProvider.future);
    expect(repo.countries.last, 'CA');
    expect(await container.read(travelIsForeignProvider.future), isTrue);

    // Android's last-known position still says Ottawa.
    android.fix = positionAt(_syracuse);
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
    android.last = positionAt(_syracuse, const Duration(hours: 2));
    android.fix = positionAt(_ottawa);
    final container = openStores();
    expect(await country(container), isNull);
    await container.read(nearbyMerchantsProvider.future);
    expect(repo.countries.last, 'CA');
    expect(await container.read(travelIsForeignProvider.future), isTrue);

    // A bank sync ends: that older position must not undo it.
    container.read(walletGenerationProvider.notifier).bump();
    expect(await country(container), 'CA');
  });

  PhonePosition at((double, double) place, DateTime time) =>
      (lat: place.$1, lng: place.$2, accuracyM: 5, at: time);

  test('a slow last-known read never overwrites a newer fix', () async {
    final slow = Completer<Position?>();
    android.slowLast = slow.future;
    final container = openStores();
    await pumpEventQueue();
    android.slowLast = null;
    android.last = positionAt(_ottawa, const Duration(minutes: 1));
    container
        .read(ownFixProvider.notifier)
        .report(at(_syracuse, DateTime.now()));
    slow.complete(android.last);
    await pumpEventQueue();
    expect(await country(container), 'US');
    // Nor does a fix of the app's own that arrives late.
    container
        .read(ownFixProvider.notifier)
        .report(
          at(_ottawa, DateTime.now().subtract(const Duration(seconds: 30))),
        );
    expect(await country(container), 'US');
  });

  test('a fix stamped a few seconds ahead is one like any other', () async {
    android.last = positionAt(_ottawa, const Duration(seconds: -3));
    final container = openStores();
    expect(await country(container), 'CA');
    // Both ahead: the one measured later still wins.
    android.fix = positionAt(_syracuse, const Duration(seconds: -3));
    await container.read(nearbyMerchantsProvider.future);
    expect(await country(container), 'US');
    expect(
      LocationService.fixAge(DateTime.now().add(const Duration(seconds: 30))),
      isNull,
    );
  });

  // A phone clock that is behind, or was set back.
  group('a time in the future wins nothing:', () {
    const ahead = Duration(hours: -1);

    test('a fix of the app counts as measured now', () async {
      android.fix = positionAt(_ottawa, ahead);
      final container = openStores();
      await container.read(nearbyMerchantsProvider.future);
      expect(await country(container), 'CA');
      // Newer than any position Android still has from before it.
      android.last = positionAt(_syracuse, const Duration(minutes: 1));
      container.invalidate(hereProvider);
      expect(await country(container), 'CA');
      android.fix = positionAt(_syracuse);
      container.invalidate(foundStoresProvider);
      await container.read(nearbyMerchantsProvider.future);
      expect(await country(container), 'US');
    });

    test(
      'nor does a last-known one, with or without a fix of the app',
      () async {
        android.last = positionAt(_ottawa, ahead);
        final container = openStores();
        expect(await country(container), isNull);
        container
            .read(ownFixProvider.notifier)
            .report(at(_syracuse, DateTime.now()));
        expect(await country(container), 'US');
      },
    );

    test('nor does a fix from before the clock was set back', () async {
      final before = at(_ottawa, DateTime.now().subtract(ahead));
      final container = open(
        also: [ownFixProvider.overrideWith(() => _OwnFix(before))],
      );
      android.last = positionAt(_syracuse, const Duration(minutes: 1));
      expect(await country(container), 'US');
      // It is still the best there is without another.
      android.last = null;
      container.invalidate(hereProvider);
      expect(await country(container), 'CA');
      // A store list from before it gives way too.
      final now = at(_syracuse, DateTime.now());
      expect(leftPlace(before, now), isTrue);
      expect(leftPlace(now, before), isFalse);
    });
  });

  test('a newer last-known position decides after a move', () async {
    android.fix = positionAt(_ottawa, const Duration(minutes: 20));
    final container = openStores();
    await container.read(nearbyMerchantsProvider.future);
    expect(await country(container), 'CA');
    android.last = positionAt(_syracuse, const Duration(minutes: 8));
    container.invalidate(hereProvider);
    expect(await country(container), 'US');
    // So does the list, once: no loop.
    await pumpEventQueue(times: 200);
    final place = (await container.read(nearbyMerchantsProvider.future)).place!;
    expect((place.lat, place.lng), _syracuse);
    expect((android.requests, search.calls), (2, 2));
  });

  test('a location that Android only remembers is no newer place', () async {
    // The app measured Syracuse itself 10 s ago; asked again, Android falls back
    // to where it was 30 s ago.
    android.last = positionAt(_ottawa, const Duration(seconds: 30));
    android.pending = Future.error(TimeoutException('no signal'))..ignore();
    final container = open();
    container
        .read(ownFixProvider.notifier)
        .report(
          at(_syracuse, DateTime.now().subtract(const Duration(seconds: 10))),
        );
    container.listen(nearbyMerchantsProvider, (_, _) {});
    final (:place, stores: _) = await container.read(
      nearbyMerchantsProvider.future,
    );
    expect((place!.lat, place.lng), _syracuse);
    expect(await country(container), 'US');
  });

  test('after the clock was set back and a move, the list follows the country, '
      'once', () async {
    final before = at(_ottawa, DateTime.now().add(const Duration(hours: 1)));
    final container = open(
      also: [ownFixProvider.overrideWith(() => _OwnFix(before))],
    );
    container.listen(storesToShowProvider, (_, _) {});
    // No new location: the list is for that old one.
    android.pending = Future.error(Exception('no signal'))..ignore();
    container.listen(foundStoresProvider, (_, _) {});
    await expectLater(
      container.read(foundStoresProvider.future),
      throwsException,
      reason: 'nothing is saved there',
    );
    android
      ..pending = null
      ..fix = positionAt(_syracuse);
    container.read(foundStoresProvider.notifier).refresh();
    await container.read(nearbyMerchantsProvider.future);
    await pumpEventQueue(times: 200);
    expect(await country(container), 'US');
    expect(container.read(storesToShowProvider), hasLength(1));
    expect(search.calls, 1);
    final requests = android.requests;
    // The phone's clock is still behind: the next fix counts all the same.
    android.fix = positionAt(_ottawa, const Duration(hours: -1));
    await container.read(locationServiceProvider).getOneShot();
    await pumpEventQueue(times: 200);
    expect(await country(container), 'CA');
    expect(container.read(storesToShowProvider), hasLength(1));
    final list = await container.read(nearbyMerchantsProvider.future);
    expect((list.place!.lat, list.place!.lng), _ottawa);
    expect((android.requests, search.calls), (requests + 1, 2));
  });

  test('a second move before the list was built again is not lost', () async {
    android.fix = positionAt(_ottawa);
    final container = open();
    final screen = container.listen(nearbyMerchantsProvider, (_, _) {});
    container.listen(hereProvider, (_, _) {});
    await container.read(nearbyMerchantsProvider.future);
    final own = container.read(ownFixProvider.notifier);
    screen.pause();
    for (final place in [_buffalo, _syracuse]) {
      own.report(at(place, DateTime.now()));
      await pumpEventQueue(times: 200);
    }
    screen.resume();
    container.listen(storesToShowProvider, (_, _) {});
    await pumpEventQueue(times: 200);
    final list = await container.read(nearbyMerchantsProvider.future);
    expect((list.place!.lat, list.place!.lng), _syracuse);
    expect(container.read(storesToShowProvider), hasLength(1));
    expect((android.requests, search.calls), (1, 2));
  });

  test('coming back to the app asks where the phone is, also after a move that '
      'was not looked up yet', () async {
    android.fix = positionAt(_ottawa);
    final container = open();
    final screen = container.listen(nearbyMerchantsProvider, (_, _) {});
    container.listen(hereProvider, (_, _) {});
    await container.read(nearbyMerchantsProvider.future);
    screen.pause();
    container
        .read(ownFixProvider.notifier)
        .report(at(_buffalo, DateTime.now()));
    await pumpEventQueue(times: 200);
    android.fix = positionAt(_syracuse);
    container.read(foundStoresProvider.notifier).refresh();
    screen.resume();
    await pumpEventQueue(times: 200);
    final list = await container.read(nearbyMerchantsProvider.future);
    expect((list.place!.lat, list.place!.lng), _syracuse);
    expect((android.requests, search.calls), (2, 2));
  });

  test('a position of unknown accuracy moves no list away', () async {
    android.fix = positionAt(_ottawa);
    final container = openStores();
    await container.read(nearbyMerchantsProvider.future);
    // 1 km away, or not.
    final p = positionAt((_ottawa.$1 + 0.01, _ottawa.$2));
    android.last = Position.fromMap({...p.toJson(), 'accuracy': 0.0});
    container.invalidate(hereProvider);
    await pumpEventQueue(times: 200);
    expect((await container.read(hereProvider.future))!.lat, p.latitude);
    expect((android.requests, search.calls), (1, 1));
    expect((await LocationService().lastKnown())!.accuracyM, double.infinity);
  });

  test('near a border the list waits for no geocoder, whose answer only ranks '
      'it again', () async {
    android.fix = positionAt(_buffalo);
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

  group('while a new place is looked up', () {
    void answer(String? iso) =>
        geocoder.answer.complete([geo.Placemark(isoCountryCode: iso)]);

    Future<void> moveTo(ProviderContainer c, (double, double) place) async {
      geocoder.answer = Completer();
      android.fix = positionAt(place);
      repo.countries.clear();
      c.invalidate(foundStoresProvider);
      await c.read(nearbyMerchantsProvider.future);
      await pumpEventQueue();
    }

    Future<ProviderContainer> inNiagaraFalls() async {
      final container = openStores();
      await moveTo(container, _niagaraFalls);
      answer('CA');
      await pumpEventQueue();
      expect(await country(container), 'CA');
      return container;
    }

    test('the last known country ranks, not home; a real crossing switches '
        'with the answer', () async {
      final container = await inNiagaraFalls();
      await moveTo(container, (_niagaraFalls.$1 + 0.01, _niagaraFalls.$2));
      expect(repo.countries, isNotEmpty);
      expect(repo.countries, everyElement('CA'));
      expect(await container.read(travelIsForeignProvider.future), isTrue);
      answer('CA');
      await pumpEventQueue();

      await moveTo(container, _buffalo);
      expect(await country(container), 'CA');
      answer('US');
      await pumpEventQueue();
      expect(await country(container), 'US');
      // From here on that is the known one.
      await moveTo(container, (_buffalo.$1 + 0.01, _buffalo.$2));
      expect(repo.countries, everyElement('US'));
    });

    test('it also ranks when there is no answer', () async {
      final container = await inNiagaraFalls();
      await moveTo(container, (_niagaraFalls.$1 + 0.01, _niagaraFalls.$2));
      answer(null);
      await pumpEventQueue();
      expect(await country(container), 'CA');
    });

    test('but not far from where it was known', () async {
      final container = openStores();
      await moveTo(container, _ottawa);
      expect(await country(container), 'CA');
      await moveTo(container, _buffalo);
      expect(await country(container), isNull);
    });
  });

  group('offline near a border the mobile network ranks, until the geocoder '
      'answers', () {
    Future<ProviderContainer> offline(ProviderContainer container) async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      const channel = MethodChannel('com.appsoflife/geofence');
      messenger.setMockMethodCallHandler(channel, (_) async => 'ca');
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      android.fix = android.last = positionAt(_buffalo);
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
        android.fix = positionAt(_buffalo);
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
      android.last = positionAt(_ottawa, const Duration(minutes: 1));
      final container = open(
        stores: stores,
        also: [
          advisorViewProvider.overrideWith(() => FixedView(view)),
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
          ? android.fix = positionAt(_syracuse)
          : android.last = positionAt(_syracuse, const Duration(seconds: 5));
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

class _OwnFix extends OwnFixNotifier {
  _OwnFix(this.fix);
  final PhonePosition fix;

  @override
  PhonePosition? build() => fix;
}
