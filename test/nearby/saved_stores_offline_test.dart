import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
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
    container.listen(nearbyMerchantsProvider, (_, _) {});
    addTearDown(() async {
      container.dispose();
      GeolocatorPlatform.instance = location;
      await (await DatabaseHelper().database).close();
      DatabaseHelper.setTestDatabaseFactory(null);
    });
  });

  Future<List<String>> list() async => [
    for (final m in await container.read(nearbyMerchantsProvider.future))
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
    container.read(foundStoresProvider.notifier).searchAgain();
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
    expect(await pull(), ['Clinton']);
    expect(search.calls, 2);
    // The next refresh reads the saved list again.
    container.invalidate(foundStoresProvider);
    expect(await list(), ['Clinton']);
    expect(search.calls, 2);
  });

  test('a pull during a search that then fails still searches', () async {
    await visit(_syracuse, ['Salina']);
    final first = search.hold = Completer<void>();
    container.read(foundStoresProvider.notifier).searchAgain();
    await pumpEventQueue(times: 200);
    expect(search.calls, 2);
    // The second pull waits for a location while the first search fails.
    final fix = android.fix;
    final location = Completer<Position>();
    android.pending = location.future;
    container.read(foundStoresProvider.notifier).searchAgain();
    await pumpEventQueue(times: 200);
    search.fails = true;
    first.complete();
    await pumpEventQueue(times: 200);
    search
      ..fails = false
      ..stores = ['Clinton'];
    location.complete(fix);
    expect(await list(), ['Clinton']);
  });

  test('a successful pull replaces what is saved around here only', () async {
    await visit(_ottawa, ['Rideau']);
    await visit(_syracuse, ['Closed since']);
    // A block away: that saved list holds the closed store too.
    const block = (43.0490, -76.1474);
    android.fix = positionAt(block);
    search.stores = ['Clinton'];
    expect(await pull(), ['Clinton']);
    expect(await saved(_syracuse), ['Clinton']);
    expect(await saved(_ottawa), ['Rideau']);
  });

  test('a partial reply to a pull does not replace a complete list', () async {
    await visit(_syracuse, ['Salina', 'Clinton']);
    search
      ..stores = ['Salina']
      ..partial = true;
    expect(await pull(), ['Salina']);
    expect(await saved(_syracuse), ['Salina', 'Clinton']);
  });
}
