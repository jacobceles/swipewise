import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:firebase_core/firebase_core.dart';
// ignore: depend_on_referenced_packages
import 'package:firebase_core_platform_interface/test.dart';
// ignore: depend_on_referenced_packages
import 'package:firebase_crashlytics_platform_interface/test.dart';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/catalog_loader.dart';
import 'package:swipewise/api/catalog_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/remote_asset_service.dart';
import 'package:swipewise/api/reward_engine.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/screens/add_cards_screen.dart';

/// Pins the catalog hydration (B2). Opens an in-memory DB with
/// `foreign_keys = ON`, runs the catalog JSON through `CatalogLoader`, and
/// checks row counts, idempotency, and schema-too-new rejection.
///
/// Tests read the bundled offline floor directly from disk via
/// [_DiskCatalogService], without an HTTP request.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  final crashlytics = _CrashlyticsHost();
  setUpAll(() async {
    TestFirebaseCoreHostApi.setUp(_CoreHost());
    TestFirebaseCrashlyticsHostApi.setUp(crashlytics);
    await Firebase.initializeApp();
    addTearDown(() {
      TestFirebaseCrashlyticsHostApi.setUp(null);
      TestFirebaseCoreHostApi.setUp(null);
    });
  });

  /// Returns the catalog JSON from the local assets/ directory. Used only
  /// in tests — at runtime the app fetches from R2 (RemoteAssetService).
  Future<Map<String, int>> bundleCounts() async {
    final raw = await File(CatalogLoader.defaultAssetPath).readAsString();
    final data = jsonDecode(raw) as Map<String, dynamic>;
    int len(String k) => (data[k] as List).length;
    return {
      'card_products': len('card_products'),
      'reward_rules': len('reward_rules'),
      'reward_rule_exclusions': len('reward_rule_exclusions'),
      'point_systems': len('point_systems'),
    };
  }

  setUp(() {
    crashlytics.errors.clear();
    DatabaseHelper.setTestDatabaseFactory(() async {
      return databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      );
    });
  });

  tearDown(() async {
    final db = await DatabaseHelper().database;
    await db.close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  Future<void> seedUser(String userId) async {
    final db = await DatabaseHelper().database;
    await db.insert('users', {'id': userId, 'identifier': '$userId@test'});
  }

  CatalogLoader loader() => CatalogLoader(remote: _DiskCatalogService());

  test('hydrates the four global catalog tables from the bundle', () async {
    await seedUser('u1');
    final result = await loader().hydrateIfNeeded();
    expect(result, CatalogLoadResult.loaded);

    final expected = await bundleCounts();
    final counts = await CatalogRepository(DatabaseHelper()).catalogCounts();
    expect(counts['card_products'], expected['card_products']);
    expect(counts['reward_rules'], expected['reward_rules']);
    expect(
      counts['reward_rule_exclusions'],
      expected['reward_rule_exclusions'],
    );
    expect(counts['point_systems'], expected['point_systems']);
  });

  test('second call with same dataVersion is a no-op', () async {
    await seedUser('u1');
    expect(await loader().hydrateIfNeeded(), CatalogLoadResult.loaded);
    expect(await loader().hydrateIfNeeded(), CatalogLoadResult.upToDate);

    // Still exactly one copy of the catalog — no duplicate inserts.
    final expected = await bundleCounts();
    final counts = await CatalogRepository(DatabaseHelper()).catalogCounts();
    expect(counts['reward_rules'], expected['reward_rules']);
  });

  test('records the loaded dataVersion on the device', () async {
    await seedUser('u1');
    await loader().hydrateIfNeeded();
    final catalog = CatalogRepository(DatabaseHelper());
    expect(await catalog.loadedDataVersion(), greaterThan(0));
  });

  test('signing out does not force a re-import', () async {
    await seedUser('u1');
    final remote = _DiskCatalogService();
    final l = CatalogLoader(remote: remote);
    expect(await l.hydrateIfNeeded(), CatalogLoadResult.loaded);
    // What sign-out does: drop the user, cascading their settings, and mint
    // a new guest.
    final db = await DatabaseHelper().database;
    await db.delete('users');
    await seedUser('guest');

    expect(await l.hydrateIfNeeded(), CatalogLoadResult.upToDate);
    expect(remote.reads, 1, reason: 'the loaded catalog must not be re-read');
  });

  test(
    'snapshot round-trips products, rules, exclusions, point systems',
    () async {
      await seedUser('u1');
      await loader().hydrateIfNeeded();
      final expected = await bundleCounts();
      final snap = await CatalogRepository(DatabaseHelper()).loadSnapshot();
      expect(snap.products.length, expected['card_products']);
      expect(snap.pointSystems['usd']?.baselineCentValue, 1.0);
      // Every (rule, brand) exclusion pair in the bundle round-trips into the
      // snapshot's per-rule brand sets.
      final exclusionPairs = snap.exclusionsByRule.values.fold<int>(
        0,
        (n, brands) => n + brands.length,
      );
      expect(exclusionPairs, expected['reward_rule_exclusions']);
    },
  );

  test('bundle with a newer schemaVersion is rejected, DB untouched', () async {
    await seedUser('u1');
    await loader().hydrateIfNeeded();
    final catalog = CatalogRepository(DatabaseHelper());
    final before = await catalog.catalogCounts();
    final data =
        jsonDecode(await File(CatalogLoader.defaultAssetPath).readAsString())
            as Map<String, dynamic>;
    data['schemaVersion'] = 2;
    data['dataVersion'] = (data['dataVersion'] as num).toInt() + 1;
    data['card_products'] = [];
    final result = await CatalogLoader(
      remote: _InlineCatalogService(jsonEncode(data)),
    ).hydrateIfNeeded();
    expect(result, CatalogLoadResult.needsAppUpdate);
    expect(await catalog.catalogCounts(), before);
  });

  test(
    'fresh install with newer cached schemaVersion falls back to bundled catalog so DB is not empty',
    () async {
      await seedUser('u1');
      final data =
          jsonDecode(await File(CatalogLoader.defaultAssetPath).readAsString())
              as Map<String, dynamic>;
      data['schemaVersion'] = 2;
      final result = await CatalogLoader(
        remote: _InlineCatalogService(jsonEncode(data)),
      ).hydrateIfNeeded();
      expect(result, CatalogLoadResult.needsAppUpdate);
      final counts = await CatalogRepository(DatabaseHelper()).catalogCounts();
      expect(counts['card_products'], greaterThan(0));
    },
  );

  for (final raw in ['', '{broken']) {
    test(
      'invalid cached catalog ${jsonEncode(raw)} reports error without replacing data',
      () async {
        await seedUser('u1');
        await loader().hydrateIfNeeded();
        final before = await CatalogRepository(
          DatabaseHelper(),
        ).catalogCounts();
        final remote = _InlineCatalogService(raw);
        final result = await CatalogLoader(remote: remote).hydrateIfNeeded();
        expect(result, CatalogLoadResult.error);
        expect(remote.cleared, ['catalog']);
        expect(
          await CatalogRepository(DatabaseHelper()).catalogCounts(),
          before,
        );
        await pumpEventQueue();
        expect(crashlytics.errors, hasLength(1));
        expect(crashlytics.errors.single.reason, 'catalog_load_failed');
      },
    );
  }

  test(
    'fresh install with an unreadable cache falls back to the bundled catalog',
    () async {
      await seedUser('u1');
      final remote = _InlineCatalogService('{broken');
      final result = await CatalogLoader(remote: remote).hydrateIfNeeded();
      expect(result, CatalogLoadResult.loaded);
      // Dropped with its ETag, or the server's 304 would keep it forever.
      expect(remote.cleared, ['catalog']);
      final counts = await CatalogRepository(DatabaseHelper()).catalogCounts();
      expect(counts['card_products'], greaterThan(0));
    },
  );

  test('a cache miss falls back to the bundled offline floor', () async {
    await seedUser('u1');
    expect(
      await CatalogLoader(remote: _MissingCatalogService()).hydrateIfNeeded(),
      CatalogLoadResult.loaded,
    );
    final counts = await CatalogRepository(DatabaseHelper()).catalogCounts();
    expect(counts['card_products'], greaterThan(0));
  });

  /// The shipped floor with a newer dataVersion, as R2 would serve it.
  Map<String, dynamic> newerThanFloor() {
    final data =
        jsonDecode(File('assets/catalog/free.json').readAsStringSync())
            as Map<String, dynamic>;
    data['dataVersion'] = (data['dataVersion'] as num).toInt() + 1;
    return data;
  }

  group('background refresh after a start with nothing loaded', () {
    test('a fresh install asks for one, the next start does not', () async {
      await seedUser('u1');
      final l = CatalogLoader(remote: _MissingCatalogService());
      await l.hydrateIfNeeded();
      expect(l.remoteRefreshDue, isTrue);
      await l.hydrateIfNeeded();
      expect(l.remoteRefreshDue, isFalse);
    });

    test('a migration that reloads the saved copy asks for one', () async {
      await seedUser('u1');
      final l = CatalogLoader(remote: _DiskCatalogService());
      await l.hydrateIfNeeded();
      expect(await l.hydrateIfNeeded(), CatalogLoadResult.upToDate);
      expect(l.remoteRefreshDue, isFalse);

      await CatalogRepository(DatabaseHelper()).setLoadedDataVersion(0);
      expect(await l.hydrateIfNeeded(), CatalogLoadResult.loaded);
      expect(l.remoteRefreshDue, isTrue);
    });

    test('a saved copy newer than what is loaded does not', () async {
      await seedUser('u1');
      final remote = _DiskCatalogService();
      final l = CatalogLoader(remote: remote);
      await l.hydrateIfNeeded();
      await CatalogRepository(
        DatabaseHelper(),
      ).setLoadedDataVersion(remote.version! - 1);
      expect(await l.hydrateIfNeeded(), CatalogLoadResult.loaded);
      expect(l.remoteRefreshDue, isFalse, reason: 'the server was just asked');
    });

    test(
      'an unreadable saved copy, replaced by the floor, asks for one',
      () async {
        await seedUser('u1');
        final l = CatalogLoader(remote: _InlineCatalogService('{broken'));
        expect(await l.hydrateIfNeeded(), CatalogLoadResult.loaded);
        expect(l.remoteRefreshDue, isTrue);
      },
    );

    test('a saved copy that needs an app update does not', () async {
      await seedUser('u1');
      final data = newerThanFloor()..['schemaVersion'] = 2;
      final l = CatalogLoader(remote: _InlineCatalogService(jsonEncode(data)));
      expect(await l.hydrateIfNeeded(), CatalogLoadResult.needsAppUpdate);
      expect(l.remoteRefreshDue, isFalse);
    });

    test('a failure is reported non-fatally, never thrown', () async {
      await seedUser('u1');
      final data = newerThanFloor();
      // Rules referencing products that aren't there: the import's FK check
      // fails inside the transaction.
      data['card_products'] = [
        {'card_product_id': 'x', 'issuer': 'X', 'display_name': 'X'},
      ];
      final l = CatalogLoader(remote: _RemoteCatalogService(jsonEncode(data)));
      await l.hydrateIfNeeded();

      expect(await l.refreshFromRemote(), isFalse);
      await pumpEventQueue();
      expect(crashlytics.errors, hasLength(1));
      expect(crashlytics.errors.single.reason, 'catalog_refresh_failed');
      expect(crashlytics.errors.single.fatal, isFalse);
    });

    test('a newer catalog reaches the snapshot without a restart', () async {
      await seedUser('u1');
      final data = newerThanFloor();
      final first = (data['card_products'] as List).first as Map;
      first['display_name'] = 'Fetched From R2';
      first['version_note'] = 'Opened before Nov 18, 2026';
      final productId = first['card_product_id'] as String;
      final container = ProviderContainer(
        overrides: [
          authProvider.overrideWith(_Auth.new),
          onboardingSeenProvider.overrideWith(_Onboarded.new),
          catalogLoaderProvider.overrideWithValue(
            CatalogLoader(remote: _RemoteCatalogService(jsonEncode(data))),
          ),
        ],
      );
      addTearDown(container.dispose);
      final sub = container.listen(catalogSnapshotProvider, (_, _) {});
      addTearDown(sub.close);

      final boot = await container.read(catalogSnapshotProvider.future);
      expect(boot.products[productId]?.displayName, isNot('Fetched From R2'));

      for (var i = 0; i < 50; i++) {
        await Future<void>.delayed(const Duration(milliseconds: 20));
        final now = container.read(catalogSnapshotProvider).value;
        if (now?.products[productId]?.displayName == 'Fetched From R2') break;
      }
      final after = await container.read(catalogSnapshotProvider.future);
      expect(after.products[productId]?.displayName, 'Fetched From R2');
      expect(
        after.products[productId]?.versionNote,
        'Opened before Nov 18, 2026',
      );
    });
  });

  group('cards after the background refresh', () {
    /// A hand-added card of a product only the live catalog has.
    const cardId = 'manual:x.live-only';

    ProviderContainer start(CatalogLoader loader) {
      final container = ProviderContainer(
        overrides: [
          authProvider.overrideWith(_Auth.new),
          onboardingSeenProvider.overrideWith(_Onboarded.new),
          catalogLoaderProvider.overrideWithValue(loader),
        ],
      );
      addTearDown(container.dispose);
      return container;
    }

    Future<Database> addCard() async {
      await seedUser('u1');
      final db = await DatabaseHelper().database;
      await db.insert('cards', {
        'id': cardId,
        'user_id': 'u1',
        'source': 'manual',
        'provider': 'X',
        'name': 'As Added',
      });
      return db;
    }

    Map<String, dynamic> liveCatalog() {
      final data = newerThanFloor();
      (data['card_products'] as List).add({
        'card_product_id': 'x.live-only',
        'issuer': 'X',
        'display_name': 'Live Name',
        'catalog_version': 'live',
        'image_url': 'https://example.invalid/live.png',
      });
      return data;
    }

    Future<void> until(Future<bool> Function() done) async {
      for (var i = 0; i < 200 && !await done(); i++) {
        await Future<void>.delayed(const Duration(milliseconds: 10));
      }
    }

    Future<String> storedName(Database db) async =>
        (await db.query('cards')).single['name'] as String;

    for (final migrated in [false, true]) {
      test(
        'are bound and read again after ${migrated ? 'a migration' : 'a fresh install'}',
        () async {
          await addCard();
          final live = jsonEncode(liveCatalog());
          if (migrated) {
            await CatalogLoader(
              remote: _DiskCatalogService(),
            ).hydrateIfNeeded();
            await CatalogRepository(DatabaseHelper()).setLoadedDataVersion(0);
          }
          final container = start(
            CatalogLoader(
              remote: migrated
                  ? _SavedCopyCatalogService(live)
                  : _RemoteCatalogService(live),
            ),
          );
          final cards = container.listen(cardsProvider, (_, _) {});
          final links = container.listen(cardLinksProvider, (_, _) {});
          final snapshot = container.listen(catalogSnapshotProvider, (_, _) {});
          addTearDown(cards.close);
          addTearDown(links.close);
          addTearDown(snapshot.close);
          expect(
            (await container.read(cardsProvider.future)).single.name,
            'As Added',
          );

          await until(
            () async => cards.read().value?.single.name == 'Live Name',
          );
          final card = (await container.read(cardsProvider.future)).single;
          expect(card.name, 'Live Name');
          expect(card.imageUrl, 'https://example.invalid/live.png');
          expect(
            (await container.read(
              cardLinksProvider.future,
            )).single.cardProductId,
            'x.live-only',
          );
          expect(
            (await container.read(catalogSnapshotProvider.future)).products,
            contains('x.live-only'),
          );
        },
      );
    }

    test(
      'a failed binding is not thrown and the catalog still shows',
      () async {
        final db = await addCard();
        await db.execute(
          'CREATE TRIGGER no_update BEFORE UPDATE ON cards '
          "BEGIN SELECT RAISE(ABORT, 'synthetic'); END",
        );
        final container = start(
          CatalogLoader(
            remote: _RemoteCatalogService(jsonEncode(liveCatalog())),
          ),
        );
        final sub = container.listen(catalogSnapshotProvider, (_, _) {});
        addTearDown(sub.close);
        await until(
          () async =>
              sub.read().value?.products.containsKey('x.live-only') ?? false,
        );
        expect(sub.read().value?.products, contains('x.live-only'));
        expect(await storedName(db), 'As Added');
      },
    );

    test('every open catalog list is read again, and only then', () async {
      final db = await addCard();
      // Linked from the start, so only the catalog's content changes.
      const old = {
        'card_product_id': 'x.live-only',
        'issuer': 'X',
        'display_name': 'Old Name',
        'catalog_version': 'old',
      };
      final now = DateTime.now();
      final floor = newerThanFloor();
      (floor['card_products'] as List).add(old);
      final live = newerThanFloor();
      live['dataVersion'] = (live['dataVersion'] as int) + 1;
      final pointSystem = (live['point_systems'] as List).first as Map;
      Map<String, dynamic> rule(String kind) => {
        'rule_id': 'x.live-only#$kind',
        'card_product_id': 'x.live-only',
        'kind': kind,
        'category': 'dining',
        'rate': 5.0,
        'point_system_id': pointSystem['point_system_id'],
      };
      (live['card_products'] as List).addAll([
        {...old, 'foreign_tx_fee_pct': 2.5},
        {...old, 'card_product_id': 'y.new', 'issuer': 'Y'},
      ]);
      (live['reward_rules'] as List).addAll([
        rule('category'),
        {
          ...rule('rotating'),
          'rotation_year': now.year,
          'rotation_quarter': (now.month + 2) ~/ 3,
        },
      ]);
      (live['product_perks'] as List).add({
        'card_product_id': 'x.live-only',
        'perk_id': 'x.perk',
        'kind': 'BENEFIT',
        'title': 'Live Perk',
      });
      live['bonus_selections'] = [
        ...?live['bonus_selections'] as List?,
        {'id': 'x.group', 'card_product_id': 'x.live-only', 'choose': 1},
      ];
      final loader = _RefreshLater(jsonEncode(floor), jsonEncode(live));
      final container = start(loader);

      final reads = <String, int>{};
      final values = <String, Object? Function()>{};
      void open<T>(String name, FutureProvider<T> provider) {
        final sub = container.listen(provider, (_, next) {
          if (!next.isLoading) reads[name] = (reads[name] ?? 0) + 1;
        });
        addTearDown(sub.close);
        values[name] = () => sub.read().value;
      }

      open('issuers', catalogIssuersProvider);
      open('names', catalogProductNamesByIssuerProvider);
      open('perks', cardPerksProvider(cardId));
      open('rewards', cardRewardsByCardProvider(cardId));
      open('product', cardProductProvider(cardId));
      open('rotating', cardRotatingScheduleProvider(cardId));
      open('groups', bonusSelectionGroupsProvider('x.live-only'));
      await until(() async => reads.length == values.length);
      await pumpEventQueue();
      expect(await db.query('card_links'), hasLength(1));
      expect(reads.values, everyElement(1), reason: 'one read at start');
      List<String> issuers() => [
        for (final i in values['issuers']!() as List<CatalogIssuer>) i.id,
      ];
      expect(issuers(), isNot(contains('Y')));
      expect(values['perks']!(), isEmpty);
      expect(values['rewards']!(), isEmpty);
      double? fee() => (values['product']!() as CardProduct).foreignTxFeePct;
      expect(fee(), isNull);
      expect(values['rotating']!(), isNull);
      expect(values['groups']!(), isEmpty);

      loader.release.complete();
      await until(() async => reads.values.every((n) => n > 1));
      expect(reads.values, everyElement(2), reason: '$reads');
      expect(issuers(), contains('Y'));
      expect(values['names']!() as Map, contains('y'));
      expect(values['perks']!(), hasLength(1));
      expect(values['rewards']!(), hasLength(1));
      expect(fee(), 2.5);
      expect(values['rotating']!(), isNotNull);
      expect(values['groups']!(), hasLength(1));
    });

    test(
      'a refresh that lands after the account is gone does nothing',
      () async {
        final db = await addCard();
        final loader = _HeldRefresh(jsonEncode(liveCatalog()));
        final container = start(loader);
        await container.read(catalogReadyProvider.future);
        await loader.applied.future;
        container.dispose();
        loader.release.complete();
        await Future<void>.delayed(const Duration(milliseconds: 300));
        expect(await storedName(db), 'As Added');
      },
    );

    test('a refresh binds the cards of whoever signed in meanwhile', () async {
      final db = await addCard();
      final loader = _HeldRefresh(jsonEncode(liveCatalog()));
      final container = start(loader);
      final sub = container.listen(catalogReadyProvider, (_, _) {});
      addTearDown(sub.close);
      await container.read(catalogReadyProvider.future);
      await loader.applied.future;
      await DatabaseHelper().reassignUserId(from: 'u1', to: 'uid');
      container.read(authProvider.notifier).state = AuthState(
        isLoggedIn: true,
        userId: 'uid',
      );
      await db.update('cards', {'name': 'As Added'});
      loader.release.complete();
      await until(() async => await storedName(db) == 'Live Name');
      expect(await storedName(db), 'Live Name');
      expect(container.read(catalogGenerationProvider), 1);
    });

    test('the account may go while the cards are being bound', () async {
      final db = await addCard();
      final loader = _HeldRefresh(jsonEncode(liveCatalog()));
      final container = start(loader);
      await container.read(catalogReadyProvider.future);
      await loader.applied.future;
      loader.release.complete();
      await pumpEventQueue(times: 1);
      expect(await storedName(db), 'As Added', reason: 'still binding');
      container.dispose();
      await until(() async => await storedName(db) == 'Live Name');
      // An unguarded ref would throw here, outside any caller.
      await pumpEventQueue();
      expect(await storedName(db), 'Live Name');
    });
  });

  test('a card list read before the import is read again after it', () async {
    await seedUser('u1');
    // Hand-added as Venture X, bound to Venture by an older release.
    final db = await DatabaseHelper().database;
    await db.insert('cards', {
      'id': 'manual:capitalone.venture-x-rewards',
      'user_id': 'u1',
      'source': 'manual',
      'provider': 'Capitalone',
      'name': 'Old Wrong Name',
    });
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Auth.new),
        onboardingSeenProvider.overrideWith(_Onboarded.new),
        catalogLoaderProvider.overrideWithValue(
          CatalogLoader(remote: _RemoteCatalogService('{}')),
        ),
      ],
    );
    addTearDown(container.dispose);
    final sub = container.listen(cardsProvider, (_, _) {});
    addTearDown(sub.close);
    final before = await container.read(cardsProvider.future);
    expect(before.single.name, 'Old Wrong Name');

    await container.read(catalogReadyProvider.future);
    final after = await container.read(cardsProvider.future);
    expect(after.single.name, contains('Venture X'));
  });

  group('unchanged catalog at launch', () {
    test(
      'a cache without a stored version is read once, then skipped',
      () async {
        await seedUser('u1');
        final remote = _DiskCatalogService();
        final l = CatalogLoader(remote: remote);
        expect(await l.hydrateIfNeeded(), CatalogLoadResult.loaded);
        expect(remote.reads, 1);
        expect(remote.version, greaterThan(0));

        expect(await l.hydrateIfNeeded(), CatalogLoadResult.upToDate);
        expect(remote.reads, 1, reason: 'the loaded cache must not be re-read');
      },
    );

    test(
      'a forced re-hydrate (loaded version reset to 0) reads it again',
      () async {
        await seedUser('u1');
        final remote = _DiskCatalogService();
        final l = CatalogLoader(remote: remote);
        await l.hydrateIfNeeded();
        await CatalogRepository(DatabaseHelper()).setLoadedDataVersion(0);

        expect(await l.hydrateIfNeeded(), CatalogLoadResult.loaded);
        expect(remote.reads, 2);
      },
    );

    test('a cache newer than what is loaded is read and loaded', () async {
      await seedUser('u1');
      final remote = _DiskCatalogService();
      final l = CatalogLoader(remote: remote);
      await l.hydrateIfNeeded();
      final catalog = CatalogRepository(DatabaseHelper());
      await catalog.setLoadedDataVersion(remote.version! - 1);

      expect(await l.hydrateIfNeeded(), CatalogLoadResult.loaded);
      expect(remote.reads, 2);
      expect(await catalog.loadedDataVersion(), remote.version);
    });
  });

  test("a point system's unit is imported (older catalogs: null)", () async {
    await seedUser('u1');
    final data =
        jsonDecode(await File(CatalogLoader.defaultAssetPath).readAsString())
            as Map<String, dynamic>;
    final systems = data['point_systems'] as List;
    (systems.first as Map)['unit'] = 'miles';
    await CatalogLoader(
      remote: _InlineCatalogService(jsonEncode(data)),
    ).hydrateIfNeeded();
    final snap = await CatalogRepository(DatabaseHelper()).loadSnapshot();
    final first = (systems.first as Map)['point_system_id'] as String;
    expect(snap.pointSystems[first]?.unit, 'miles');
    final second = (systems[1] as Map)['point_system_id'] as String;
    expect(snap.pointSystems[second]?.unit, isNull);
  });

  test('migrated perks surface for a linked card', () async {
    await seedUser('u1');
    await loader().hydrateIfNeeded();
    final db = await DatabaseHelper().database;
    // Pick any product that carries perks, link a card to it.
    final pr = await db.query('product_perks', limit: 1);
    expect(pr, isNotEmpty);
    final productId = pr.first['card_product_id'] as String;
    await db.insert('cards', {
      'id': 'c1',
      'user_id': 'u1',
      'source': 'manual',
      'name': 'X',
    });
    final catalog = CatalogRepository(DatabaseHelper());
    await catalog.upsertLink(
      userId: 'u1',
      cardId: 'c1',
      cardProductId: productId,
      source: 'user_confirmed',
    );
    final perks = await catalog.perksForCard('u1', 'c1');
    final stored = await db.query(
      'product_perks',
      where: 'card_product_id = ?',
      whereArgs: [productId],
    );
    expect(perks, hasLength(stored.length));
    expect(
      perks.map((p) => p.title).toSet(),
      stored.map((r) => r['title']).toSet(),
    );
  });

  test(
    'unknown category strings in reward_rules are dropped instead of turning into RewardCategory.other (§6)',
    () async {
      await seedUser('u1');
      final catalog = CatalogRepository(DatabaseHelper());
      await catalog.replaceCatalog(
        pointSystems: const [
          {
            'point_system_id': 'usd',
            'display_name': 'USD',
            'baseline_cent_value': 1.0,
          },
        ],
        cardProducts: const [
          {
            'card_product_id': 'p1',
            'issuer': 'Chase',
            'display_name': 'Test Card',
            'catalog_version': '1',
          },
        ],
        rewardRules: const [
          {
            'rule_id': 'p1#base',
            'card_product_id': 'p1',
            'kind': 'baseline',
            'rate': 1.0,
            'point_system_id': 'usd',
          },
          {
            'rule_id': 'p1#other',
            'card_product_id': 'p1',
            'kind': 'category',
            'category': 'other',
            'rate': 2.0,
            'point_system_id': 'usd',
          },
          {
            'rule_id': 'p1#future',
            'card_product_id': 'p1',
            'kind': 'category',
            'category': 'futureSpaceTravel',
            'rate': 10.0,
            'point_system_id': 'usd',
          },
        ],
        exclusions: const [],
      );

      final snap = await catalog.loadSnapshot();
      final ruleIds = snap.rulesByProduct['p1']!.map((r) => r.ruleId).toList();
      expect(ruleIds, containsAll(['p1#base', 'p1#other']));
      expect(ruleIds, isNot(contains('p1#future')));
    },
  );
}

/// Reads the bundled catalog directly from disk to bypass rootBundle.
class _DiskCatalogService extends RemoteAssetService {
  int reads = 0;
  int? version;

  @override
  Future<int?> cachedDataVersion(String key) async => version;

  @override
  Future<void> saveCachedDataVersion(String key, int v) async => version = v;

  @override
  Future<String?> readCached(String key) async {
    if (key != 'catalog') return null;
    reads++;
    try {
      return await File(CatalogLoader.defaultAssetPath).readAsString();
    } catch (_) {
      return null;
    }
  }
}

class _InlineCatalogService extends RemoteAssetService {
  _InlineCatalogService(this.raw);
  final String raw;
  final cleared = <String>[];

  @override
  Future<void> clearCached(String key) async => cleared.add(key);

  @override
  Future<String?> readCached(String key) async => key == 'catalog' ? raw : null;
}

/// No local cache; R2 serves [raw].
class _RemoteCatalogService extends RemoteAssetService {
  _RemoteCatalogService(this.raw);
  final String raw;

  @override
  Future<String?> readCached(String key) async => null;

  @override
  Future<String?> fetchIfUpdated(String key, String url) async =>
      key == 'catalog' ? raw : null;
}

/// A saved copy (the test fixture) with [raw] newer on R2.
class _SavedCopyCatalogService extends _RemoteCatalogService {
  _SavedCopyCatalogService(super.raw);

  @override
  Future<String?> readCached(String key) async =>
      File(CatalogLoader.defaultAssetPath).readAsString();

  @override
  Future<void> saveCachedDataVersion(String key, int version) async {}
}

/// Starts on [saved]; [live] is on R2, fetched once [release] completes.
class _RefreshLater extends CatalogLoader {
  _RefreshLater(String saved, String live)
    : super(remote: _SavedThenLive(saved, live));
  final release = Completer<void>();

  @override
  Future<bool> refreshFromRemote() async {
    await release.future;
    return super.refreshFromRemote();
  }
}

class _SavedThenLive extends _RemoteCatalogService {
  _SavedThenLive(this.saved, super.live);
  final String saved;

  @override
  Future<String?> readCached(String key) async =>
      key == 'catalog' ? saved : null;

  @override
  Future<void> saveCachedDataVersion(String key, int version) async {}
}

/// Applies [_RemoteCatalogService]'s catalog, then waits for [release] before
/// saying so.
class _HeldRefresh extends CatalogLoader {
  _HeldRefresh(String raw) : super(remote: _RemoteCatalogService(raw));
  final applied = Completer<void>();
  final release = Completer<void>();

  @override
  Future<bool> refreshFromRemote() async {
    final result = await super.refreshFromRemote();
    applied.complete();
    await release.future;
    return result;
  }
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}

class _Onboarded extends OnboardingSeenNotifier {
  @override
  Future<bool> build() async => true;
}

class _MissingCatalogService extends RemoteAssetService {
  @override
  Future<String?> readCached(String key) async => null;
}

class _CoreHost extends MockFirebaseApp {
  @override
  Future<List<CoreInitializeResponse>> initializeCore() async {
    final apps = await super.initializeCore();
    apps.single.pluginConstants['plugins.flutter.io/firebase_crashlytics'] = {
      'isCrashlyticsCollectionEnabled': false,
    };
    return apps;
  }
}

class _CrashlyticsHost implements TestFirebaseCrashlyticsHostApi {
  final errors = <RecordErrorRequest>[];
  @override
  Future<void> recordError(RecordErrorRequest request) async =>
      errors.add(request);
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
