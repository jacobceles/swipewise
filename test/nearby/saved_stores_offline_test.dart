import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/nearby/location_service.dart';
import 'package:swipewise/nearby/merchant_search_provider.dart';
import 'package:swipewise/nearby/tile_cache.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';

import '../support/nearby_fakes.dart';

/// The saved lists, in the real cache, when a search fails. City centres.
const _syracuse = (43.0481, -76.1474);
const _ottawa = (45.4215, -75.6972);

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  late FakeAndroid android;
  late FakeSearch search;
  late ProviderContainer container;
  late ProviderSubscription<Object?> screen;
  final cache = TileCache();
  final key = nearbyQueryKey(const {}, 5);

  setUp(() async {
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
    await db.insert('users', {'id': 'u', 'identifier': 'User'});
    final location = GeolocatorPlatform.instance;
    GeolocatorPlatform.instance = android = FakeAndroid();
    search = FakeSearch();
    container = ProviderContainer(
      overrides: [
        sessionProvider.overrideWithValue(
          Session.from(AuthState(isLoggedIn: true, userId: 'u')),
        ),
        nearbyEnabledProvider.overrideWith(NearbyOn.new),
        permissionGateCompleteProvider.overrideWith(GateDone.new),
        cardsProvider.overrideWith((_) async => [FakeCard()]),
        nearbyRadiusProvider.overrideWith(FixedRadius.new),
        nearbyPlaceTypesProvider.overrideWith(NoTypes.new),
        cardPreferenceOrderProvider.overrideWith(NoOrder.new),
        dataRepositoryProvider.overrideWithValue(FakeRepo()),
        merchantSearchProvider.overrideWithValue(search),
      ],
    );
    screen = container.listen(nearbyMerchantsProvider, (_, _) {});
    addTearDown(() async {
      container.dispose();
      GeolocatorPlatform.instance = location;
      await (await DatabaseHelper().database).close();
      DatabaseHelper.setTestDatabaseFactory(null);
    });
  });

  Future<List<String>> list() async => [
    for (final m in (await container.read(
      nearbyMerchantsProvider.future,
    )).stores)
      m.name,
  ];

  /// The list at [place], as opening it there leaves it saved.
  Future<void> visit((double, double) place, List<String> stores) async {
    android.fix = positionAt(place);
    search.stores = stores;
    container.invalidate(foundStoresProvider);
    expect(await list(), stores);
  }

  Future<List<String>?> saved((double, double) place) async => [
    ...?(await cache.read(
      lat: place.$1,
      lng: place.$2,
      queryKey: key,
    ))?.merchants.map((m) => m.name),
  ];

  Future<List<String>> pull() async {
    container.read(foundStoresProvider.notifier).refresh(search: true);
    return list();
  }

  test(
    'an offline pull keeps every saved list and shows the one here',
    () async {
      await visit(_ottawa, ['Rideau']);
      await visit(_syracuse, ['Salina']);
      search.fails = true;
      expect(await pull(), ['Salina']);
      expect(await saved(_syracuse), ['Salina']);
      expect(await saved(_ottawa), ['Rideau']);
    },
  );

  test('a pull searches though the list is saved, once', () async {
    await visit(_syracuse, ['Salina']);
    search.stores = ['Clinton'];
    expect(await pull(), ['Clinton', 'Salina']);
    expect(search.calls, 2);
    // The next refresh reads the saved list again.
    container.invalidate(foundStoresProvider);
    expect(await list(), ['Clinton', 'Salina']);
    expect(search.calls, 2);
  });

  test('a pull during a search that then fails still searches', () async {
    await visit(_syracuse, ['Salina']);
    final first = search.hold = Completer<void>();
    container.read(foundStoresProvider.notifier).refresh(search: true);
    await pumpEventQueue(times: 200);
    expect(search.calls, 2);
    // The second pull waits for a location while the first search fails.
    final fix = android.fix;
    final location = Completer<Position>();
    android.pending = location.future;
    container.read(foundStoresProvider.notifier).refresh(search: true);
    await pumpEventQueue(times: 200);
    search.fails = true;
    first.complete();
    await pumpEventQueue(times: 200);
    search
      ..fails = false
      ..stores = ['Clinton'];
    location.complete(fix);
    expect(await list(), ['Clinton', 'Salina']);
  });

  test(
    'a pull that fails at first still searches when it is tried again',
    () async {
      // Opened offline before, saved in the background since.
      await cache.write(
        userId: 'u',
        lat: _syracuse.$1,
        lng: _syracuse.$2,
        queryKey: key,
        result: NearbySearchResult(
          merchants: const [],
          centerLat: _syracuse.$1,
          centerLng: _syracuse.$2,
          coveredM: 1000,
        ),
      );
      android.pending = Future.error(Exception('no signal'))..ignore();
      final result = pull();
      await pumpEventQueue(times: 200);
      expect(android.requests, greaterThan(0));
      android
        ..pending = null
        ..fix = positionAt(_syracuse);
      search.stores = ['Clinton'];
      expect(await result, ['Clinton']);
      expect(search.calls, 1);
    },
  );

  test('a pull is over with its last retry', () async {
    android.fix = positionAt(_syracuse);
    search.fails = true;
    await expectLater(pull(), throwsException);
    expect(search.calls, 3);
    search.fails = false;
    await visit(_syracuse, ['S']);
    container.read(foundStoresProvider.notifier).refresh();
    await list();
    expect(search.calls, 4, reason: 'the saved list is enough again');
  });

  test('a pull without a location is over once it shows the saved list; the '
      'next refresh buys no search', () async {
    await visit(_syracuse, ['Salina']);
    android.pending = Future.error(Exception('no signal'))..ignore();
    expect(await pull(), ['Salina']);
    // Coming back to the app, with a location again.
    android.pending = null;
    container.invalidate(foundStoresProvider);
    expect(await list(), ['Salina']);
    expect(search.calls, 1);
  });

  group('a pull that waits for its location is not lost', () {
    late Completer<Position> first;
    setUp(() async {
      await visit(_syracuse, ['Salina']);
      first = Completer<Position>();
      android.pending = first.future;
      container.read(foundStoresProvider.notifier).refresh(search: true);
      await pumpEventQueue(times: 200);
    });

    Future<void> firstFails() async {
      first.completeError(Exception('no signal'));
      await pumpEventQueue(times: 200);
    }

    Future<void> stillSearches() async {
      android.pending = null;
      search.stores = ['Clinton'];
      expect(await list(), ['Clinton', 'Salina']);
      expect(search.calls, 2);
    }

    // Not pulls: a new card, the end of a sync, coming back to the app.
    test('when refreshes replace it', () async {
      android.pending = Completer<Position>().future;
      container.read(foundStoresProvider.notifier).refresh();
      await pumpEventQueue(times: 200);
      await firstFails();
      android.pending = null;
      container.read(foundStoresProvider.notifier).refresh();
      await stillSearches();
    });

    test('when a second one comes while the list is off screen', () async {
      screen.pause();
      container.read(foundStoresProvider.notifier).refresh(search: true);
      await firstFails();
      android.pending = null;
      screen.resume();
      await stillSearches();
    });
  });

  test('a pull drops a store that closed for good, and only that', () async {
    await visit(_ottawa, ['Rideau']);
    await visit(_syracuse, ['Closed since', 'Left out']);
    // A block away: that saved list holds the closed store too.
    const block = (43.0490, -76.1474);
    android.fix = positionAt(block);
    search
      ..stores = ['Clinton']
      ..closed = {'Closed since'};
    expect(await pull(), ['Clinton', 'Left out']);
    expect(await saved(_syracuse), ['Left out', 'Clinton']);
    expect(await saved(_ottawa), ['Rideau']);
  });

  test('a pull keeps the list saved a mile away, also offline', () async {
    await visit(_syracuse, ['Salina']);
    const mileNorth = (43.0616, -76.1474);
    android.fix = positionAt(mileNorth);
    search.stores = ['Clinton'];
    expect(await pull(), ['Clinton', 'Salina']);
    // Back where that list is from, without a connection.
    android.fix = positionAt(_syracuse);
    search.fails = true;
    container.invalidate(foundStoresProvider);
    expect(await list(), ['Salina', 'Clinton']);
  });

  test('a partial reply to a pull adds to a complete list', () async {
    await visit(_syracuse, ['Salina', 'Clinton']);
    search
      ..stores = ['Warren']
      ..partial = true;
    expect(await pull(), ['Warren', 'Salina', 'Clinton']);
    // The complete list still covers here: no new search.
    container.invalidate(foundStoresProvider);
    expect(await list(), ['Warren', 'Salina', 'Clinton']);
    expect(search.calls, 2);
  });

  // Signing out happens on Profile, where the paused Advisor isn't rebuilt: its
  // search still counts as current.
  test('a search that ends after sign-out saves nothing', () async {
    android.fix = positionAt(_syracuse);
    final reply = search.hold = Completer<void>();
    await pumpEventQueue(times: 200);
    expect(search.calls, 1);
    final db = await DatabaseHelper().database;
    await db.delete('users');
    await db.insert('users', {'id': 'local:next', 'identifier': 'You'});
    reply.complete();
    await list();
    expect(await db.query('merchant_search_cache'), isEmpty);
  });

  test('a move known only from minutes ago takes a new location', () async {
    // The list is for where the app was nine minutes ago.
    await visit(_syracuse, ['Salina']);
    container.invalidate(ownFixProvider);
    PhonePosition ago((double, double) place, int minutes) => (
      lat: place.$1,
      lng: place.$2,
      accuracyM: 5,
      at: DateTime.now().subtract(Duration(minutes: minutes)),
    );
    container.read(ownFixProvider.notifier).report(ago(_syracuse, 9));
    android.pending = Future.error(Exception('no signal'))..ignore();
    container.invalidate(foundStoresProvider);
    expect(await list(), ['Salina']);
    final requests = android.requests;

    android
      ..pending = null
      ..last = positionAt(_ottawa, const Duration(minutes: 2))
      ..fix = positionAt((_ottawa.$1 + 0.1, _ottawa.$2));
    search.stores = ['Gatineau'];
    container.read(walletGenerationProvider.notifier).bump();
    await pumpEventQueue(times: 200);
    expect(await list(), ['Gatineau']);
    expect((android.requests, search.calls), (requests + 1, 2));
  });

  group('offline', () {
    Future<void> goOffline((double, double) place) async {
      android.fix = positionAt(place);
      search.fails = true;
      container.invalidate(foundStoresProvider);
    }

    /// What the screen shows; null is the error card.
    Future<List<String>?> shown() async {
      try {
        await list();
      } catch (_) {}
      await pumpEventQueue();
      return container.read(storesToShowProvider)?.map((m) => m.name).toList();
    }

    test('in a new city the old list goes: an error, not its stores', () async {
      await visit(_syracuse, ['Salina']);
      await goOffline(_ottawa);
      expect(await shown(), isNull);
      expect(container.read(nearbyMerchantsProvider).hasError, isTrue);
    });

    test('in a city with a saved list, that list', () async {
      await visit(_ottawa, ['Rideau']);
      await visit(_syracuse, ['Salina']);
      await goOffline(_ottawa);
      expect(await shown(), ['Rideau']);
    });

    test('a short way off the list stays, with distances from here', () async {
      await visit(_syracuse, ['Salina']);
      // 1.3 km north: past what the saved search covered.
      await goOffline((_syracuse.$1 + 0.012, _syracuse.$2));
      expect(await shown(), ['Salina']);
      final store = container
          .read(nearbyMerchantsProvider)
          .value!
          .stores
          .single;
      expect(store.distanceMi, closeTo(0.83, 0.02));
      expect(
        container.read(foundStoresProvider.notifier).refreshFailed,
        isTrue,
      );
    });

    test('without a new fix the list of the last known place stays', () async {
      await visit(_syracuse, ['Salina']);
      android.pending = Future.error(Exception('no signal'))..ignore();
      container.invalidate(foundStoresProvider);
      expect(await shown(), ['Salina']);
      expect(search.calls, 1, reason: 'no paid search at a guessed place');
      // Android knows the phone was elsewhere since.
      android.last = positionAt(_ottawa);
      container.invalidate(foundStoresProvider);
      expect(await shown(), isNull);
    });

    test('location switched off is never papered over', () async {
      await visit(_syracuse, ['Salina']);
      android.on = false;
      container.invalidate(foundStoresProvider);
      expect(await shown(), isNull);
    });
  });
}
