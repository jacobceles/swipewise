import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';

Future<Database> _openDatabase(
  String path, {
  OpenDatabaseOptions? options,
}) async {
  final handle = await databaseFactoryFfi.openDatabase(path, options: options);
  addTearDown(() async {
    // Some tests close early before opening an independent fresh database.
    if (handle.isOpen) {
      await handle.close();
    }
  });
  return handle;
}

/// Pins catalog/schema migrations, foreign-key behavior, and repeat-upgrade
/// guards. The v3 migration intentionally clears user-scoped data.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  // Real upgrade path: build a database exactly as an old release's _onCreate
  // left it (fixtures dumped from git history: v13 = oldest commit, v21 = the
  // release before v22, v22 = the release before v23, v23 = the release
  // before v24), run the real _onUpgrade, and require the end state to
  // equal a fresh install's schema.
  const currentVersion = 29;

  Future<Map<String, String>> schemaOf(Database db) async {
    final rows = await db.rawQuery(
      "SELECT type, name, sql FROM sqlite_master "
      "WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%'",
    );
    // Whitespace-insensitive: ALTER TABLE ADD COLUMN appends where _onCreate
    // may order differently, so compare columns/indexes structurally below.
    return {
      for (final r in rows)
        '${r['type']}:${r['name']}': (r['sql'] as String).replaceAll(
          RegExp(r'\s+'),
          ' ',
        ),
    };
  }

  Future<Map<String, Set<String>>> columnsOf(Database db) async {
    final out = <String, Set<String>>{};
    final tables = await db.rawQuery(
      "SELECT name FROM sqlite_master WHERE type='table' "
      "AND name NOT LIKE 'sqlite_%'",
    );
    for (final t in tables) {
      final name = t['name'] as String;
      final cols = await db.rawQuery('PRAGMA table_info($name)');
      out[name] = {
        for (final c in cols)
          '${c['name']} ${c['type']} nn=${c['notnull']} '
              'dflt=${c['dflt_value']} pk=${c['pk']}',
      };
    }
    return out;
  }

  for (final from in [13, 21, 22, 23]) {
    test(
      'real upgrade from v$from lands on the fresh-install schema',
      () async {
        final fixture = File('test/fixtures/schema_v$from.sql')
            .readAsStringSync();
        final dir = Directory.systemTemp.createTempSync('swipewise_mig');
        addTearDown(() => dir.deleteSync(recursive: true));
        final old = await _openDatabase('${dir.path}/old.db');
        for (final stmt in fixture.split(RegExp(r';\s*\n\s*\n'))) {
          final sql = stmt.trim().replaceAll(RegExp(r';$'), '');
          if (sql.isNotEmpty) await old.execute(sql);
        }
        await DatabaseHelper.runUpgrade(old, from, currentVersion);

        final fresh = await _openDatabase('${dir.path}/fresh.db');
        await DatabaseHelper.bootstrapSchema(fresh);

        final upgradedCols = await columnsOf(old);
        final freshCols = await columnsOf(fresh);
        expect(upgradedCols.keys.toSet(), freshCols.keys.toSet());
        for (final t in freshCols.keys) {
          expect(upgradedCols[t], freshCols[t], reason: 'columns of $t');
        }
        final upgraded = await schemaOf(old);
        final freshSchema = await schemaOf(fresh);
        expect(
          upgraded.keys.where((k) => k.startsWith('index:')).toSet(),
          freshSchema.keys.where((k) => k.startsWith('index:')).toSet(),
          reason: 'indexes',
        );
      },
    );
  }

  test(
    'v22→23 keeps a real bank wallet intact and records card owners',
    () async {
      // A v22 wallet as the owner's phone holds it: two linked banks (one login
      // each), a leftover second connection at a third bank, a manual card, and
      // everything keyed by card id.
      final dir = Directory.systemTemp.createTempSync('swipewise_mig');
      addTearDown(() => dir.deleteSync(recursive: true));
      final db = await _openDatabase('${dir.path}/v22.db');
      final fixture = File('test/fixtures/schema_v22.sql').readAsStringSync();
      for (final stmt in fixture.split(RegExp(r';\s*\n\s*\n'))) {
        final sql = stmt.trim().replaceAll(RegExp(r';$'), '');
        if (sql.isNotEmpty) await db.execute(sql);
      }
      await db.execute('PRAGMA foreign_keys = ON');
      await db.insert('users', {'id': 'uid', 'identifier': 'Owner'});
      for (final (mid, iid) in [
        ('m-chase', 'i-chase'),
        ('m-citi', 'i-citi'),
        ('m-amex-1', 'i-amex'),
        ('m-amex-2', 'i-amex'),
      ]) {
        await db.insert('bank_connections', {
          'user_institution_id': mid,
          'user_id': 'uid',
          'member_id': mid,
          'institution_id': iid,
          'institution_name': iid,
          'last_synced_at': '2026-10-01 00:00:00',
          'last_sync_status': 'ok',
          'created_at': '2026-01-01 00:00:00',
        });
      }
      const cardIds = [
        'bank:i-chase:1111:sapphire',
        'bank:i-chase:2222:freedom',
        'bank:i-citi:3333:double',
        'bank:i-amex:4444:gold',
        'manual:visa:5555',
      ];
      for (final id in cardIds) {
        final bank = id.startsWith('bank:');
        await db.insert('cards', {
          'id': id,
          'user_id': 'uid',
          'source': bank ? 'bank' : 'manual',
          'name': id,
          'last_four': id.split(':')[2],
          'institution_id': bank ? id.split(':')[1] : null,
        });
        await db.insert('transactions', {
          'id': '$id:2026-01-01:500:abc',
          'user_id': 'uid',
          'card_id': id,
          'amount': 5.0,
          'posted_at': '2026-01-01',
        });
        await db.insert('card_overrides', {
          'card_id': id,
          'user_id': 'uid',
          'custom_name': 'mine $id',
        });
        await db.insert('card_links', {
          'user_id': 'uid',
          'card_id': id,
          'card_product_id': 'p-$id',
          'source': 'user',
        });
      }
      await db.insert('settings', {
        'user_id': 'uid',
        'key': 'card_preference_order',
        'value': cardIds.join(','),
      });
      Future<Map<String, List<Map<String, Object?>>>> snapshot() async => {
        for (final t in [
          'users',
          'bank_connections',
          'transactions',
          'card_overrides',
          'card_links',
          'settings',
        ])
          t: await db.query(t, orderBy: 'rowid'),
        'cards': [
          for (final r in await db.query('cards', orderBy: 'id'))
            {...r}..remove('member_id'),
        ],
      };
      final before = await snapshot();

      await DatabaseHelper.runUpgrade(db, 22, 23);
      await DatabaseHelper.runUpgrade(db, 22, 23); // re-runnable

      expect(await snapshot(), before, reason: 'no row lost or changed');
      final owners = {
        for (final r in await db.query('cards'))
          r['id'] as String: r['member_id'] as String?,
      };
      expect(owners, {
        'bank:i-chase:1111:sapphire': 'm-chase',
        'bank:i-chase:2222:freedom': 'm-chase',
        'bank:i-citi:3333:double': 'm-citi',
        // Two connections at one bank: the owner is unknown until the next
        // sync claims it, so it is left unset rather than guessed.
        'bank:i-amex:4444:gold': null,
        'manual:visa:5555': null,
      });
    },
  );

  test('onUpgrade(1→3) creates the catalog tables on a v1 DB', () async {
    // A minimal "v1" schema: just the `users` table the new FKs reference.
    final db = await _openDatabase(
      inMemoryDatabasePath,
      options: OpenDatabaseOptions(
        onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
      ),
    );
    await db.execute(
      'CREATE TABLE users (id TEXT PRIMARY KEY, identifier TEXT NOT NULL)',
    );
    await db.insert('users', {'id': 'u1', 'identifier': 'u1@test'});

    // Run through v3, which clears the users table so it can be
    // repopulated by Google Sign-In on next launch.
    await DatabaseHelper.runUpgrade(db, 1, 3);
    // Re-insert user to exercise the FK path (mirrors a post-login state).
    await db.insert('users', {'id': 'u1', 'identifier': 'u1@test'});

    final tables = (await db.rawQuery(
      "SELECT name FROM sqlite_master WHERE type='table'",
    )).map((r) => r['name'] as String).toSet();
    expect(
      tables,
      containsAll(<String>[
        'point_systems',
        'card_products',
        'reward_rules',
        'reward_rule_exclusions',
        'card_links',
        'rotating_activations',
      ]),
    );

    // FK to users(id) is live: a link for the existing user inserts cleanly.
    await db.insert('card_links', {
      'user_id': 'u1',
      'card_id': 'c1',
      'card_product_id': 'chase.freedom-flex',
      'source': 'heuristic',
    });
    final n = await db.rawQuery('SELECT COUNT(*) AS n FROM card_links');
    expect(n.first['n'], 1);

    await db.close();
  });

  test(
    'onUpgrade(3→4) adds reward_rules.earn_constraint; fresh install has it',
    () async {
      // A DB physically created at v2/v3 (old _createCatalogTables, no column) — the only
      // state lacking earn_constraint. v4 must ALTER it in.
      final db = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
        ),
      );
      await db.execute(
        'CREATE TABLE reward_rules (rule_id TEXT PRIMARY KEY, notes TEXT)', // pre-column shape
      );
      var cols = (await db.rawQuery('PRAGMA table_info(reward_rules)'))
          .map((r) => r['name'] as String)
          .toSet();
      expect(cols.contains('earn_constraint'), isFalse);

      await DatabaseHelper.runUpgrade(db, 3, 4);
      cols = (await db.rawQuery('PRAGMA table_info(reward_rules)'))
          .map((r) => r['name'] as String)
          .toSet();
      expect(cols, contains('earn_constraint'));
      await db.close();

      // Fresh install lands the column directly via _onCreate.
      final fresh = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      );
      final freshCols = (await fresh.rawQuery(
        'PRAGMA table_info(reward_rules)',
      )).map((r) => r['name'] as String).toSet();
      expect(freshCols, contains('earn_constraint'));
      await fresh.close();
    },
  );

  test('onUpgrade(4→5) adds reward_rules.excluded_categories; fresh install has it', () async {
    // A DB at v4 (has earn_constraint, lacks excluded_categories). v5 must ALTER it in.
    final db = await _openDatabase(
      inMemoryDatabasePath,
      options: OpenDatabaseOptions(
        onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
      ),
    );
    await db.execute(
      'CREATE TABLE reward_rules (rule_id TEXT PRIMARY KEY, notes TEXT, earn_constraint TEXT)',
    );
    var cols = (await db.rawQuery('PRAGMA table_info(reward_rules)'))
        .map((r) => r['name'] as String)
        .toSet();
    expect(cols.contains('excluded_categories'), isFalse);

    await DatabaseHelper.runUpgrade(db, 4, 5);
    cols = (await db.rawQuery('PRAGMA table_info(reward_rules)'))
        .map((r) => r['name'] as String)
        .toSet();
    expect(cols, contains('excluded_categories'));
    await db.close();

    // Fresh install lands the column directly via _onCreate.
    final fresh = await _openDatabase(
      inMemoryDatabasePath,
      options: OpenDatabaseOptions(
        version: 1,
        onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
      ),
    );
    final freshCols = (await fresh.rawQuery('PRAGMA table_info(reward_rules)'))
        .map((r) => r['name'] as String)
        .toSet();
    expect(freshCols, contains('excluded_categories'));
    await fresh.close();
  });

  test(
    'onUpgrade(1→5) is guarded: the v2-created columns are not double-added',
    () async {
      // v1→v5 creates reward_rules WITH earn_constraint AND excluded_categories in the v2
      // block (via the current _createCatalogTables), so the later ALTERs must skip — not crash.
      final db = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
        ),
      );
      await db.execute(
        'CREATE TABLE users (id TEXT PRIMARY KEY, identifier TEXT NOT NULL)',
      );
      await DatabaseHelper.runUpgrade(
        db,
        1,
        5,
      ); // must not throw on the guarded ALTERs
      final cols = (await db.rawQuery('PRAGMA table_info(reward_rules)'))
          .map((r) => r['name'] as String)
          .toSet();
      expect(cols, contains('earn_constraint'));
      expect(cols, contains('excluded_categories'));
      await db.close();
    },
  );

  test('_onCreate also lands the catalog tables for fresh installs', () async {
    final db = await _openDatabase(
      inMemoryDatabasePath,
      options: OpenDatabaseOptions(
        version: 1,
        onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
      ),
    );
    final tables = (await db.rawQuery(
      "SELECT name FROM sqlite_master WHERE type='table'",
    )).map((r) => r['name'] as String).toSet();
    expect(tables, containsAll(<String>['reward_rules', 'card_links']));
    await db.close();
  });

  // Data survival: the migration chain must not silently destroy data it isn't
  // meant to. v3 *intentionally* clears users (forced Google Sign-In re-login),
  // which cascade-deletes user-scoped rows; this pins that contract AND that the
  // long-lived `institutions_cache` (no user FK, documented "never wiped")
  // survives, so orphan transactions keep their bank label after a re-login.
  test('upgrade preserves institutions_cache but clears user-scoped rows (intentional)', () async {
    final db = await _openDatabase(
      inMemoryDatabasePath,
      options: OpenDatabaseOptions(
        onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
      ),
    );
    await db.execute(
      'CREATE TABLE users (id TEXT PRIMARY KEY, identifier TEXT NOT NULL)',
    );
    // user-scoped table with the real cascade FK
    await db.execute('''
      CREATE TABLE cards (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        source TEXT NOT NULL,
        name TEXT NOT NULL,
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');
    // long-lived cache with NO user FK — must survive every migration
    await db.execute('''
      CREATE TABLE institutions_cache (
        institution_id TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        logo TEXT
      )
    ''');
    await db.insert('users', {'id': 'u1', 'identifier': 'u1@test'});
    await db.insert('cards', {
      'id': 'bank:inst1:1234:slug',
      'user_id': 'u1',
      'source': 'bank',
      'name': 'Test Card',
    });
    await db.insert('institutions_cache', {
      'institution_id': 'inst1',
      'name': 'Test Bank',
      'logo': null,
    });

    await DatabaseHelper.runUpgrade(db, 1, 3);

    final cache = await db.query('institutions_cache');
    expect(
      cache,
      hasLength(1),
      reason: 'institutions_cache must never be wiped by a migration',
    );
    expect(cache.first['name'], 'Test Bank');

    expect(
      await db.query('users'),
      isEmpty,
      reason: 'v3 intentionally clears users (forces re-login)',
    );
    expect(
      await db.query('cards'),
      isEmpty,
      reason: 'user-scoped rows cascade-delete when v3 clears users',
    );

    await db.close();
  });

  test(
    'onUpgrade(19→20) adds point_systems.unit; fresh install has it',
    () async {
      Future<Set<String>> cols(Database d) async =>
          (await d.rawQuery('PRAGMA table_info(point_systems)'))
              .map((r) => r['name'] as String)
              .toSet();
      final db = await _openDatabase(inMemoryDatabasePath);
      await db.execute('''
      CREATE TABLE point_systems (
        point_system_id TEXT PRIMARY KEY,
        display_name TEXT NOT NULL,
        baseline_cent_value REAL NOT NULL,
        currency TEXT
      )
    ''');
      await DatabaseHelper.runUpgrade(db, 19, 20);
      expect(await cols(db), contains('unit'));
      await DatabaseHelper.runUpgrade(db, 19, 20); // re-runnable
      await db.close();
      final fresh = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      );
      expect(await cols(fresh), contains('unit'));
      await fresh.close();
    },
  );

  test('onUpgrade(18→19) adds store_picks; fresh install has it', () async {
    Future<bool> has(Database d) async => (await d.rawQuery(
      "SELECT name FROM sqlite_master WHERE type='table' AND name='store_picks'",
    )).isNotEmpty;
    final db = await _openDatabase(inMemoryDatabasePath);
    expect(await has(db), isFalse);
    await DatabaseHelper.runUpgrade(db, 18, 19);
    expect(await has(db), isTrue);
    await DatabaseHelper.runUpgrade(db, 18, 19); // re-runnable
    await db.close();
    final fresh = await _openDatabase(
      inMemoryDatabasePath,
      options: OpenDatabaseOptions(
        version: 1,
        onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
      ),
    );
    expect(await has(fresh), isTrue);
    await fresh.close();
  });

  test('onUpgrade(17→18) adds tile-cache coverage columns', () async {
    final db = await _openDatabase(inMemoryDatabasePath);
    await db.execute('''
      CREATE TABLE merchant_tile_cache (
        cell_id TEXT NOT NULL,
        merchant_id TEXT NOT NULL,
        name TEXT NOT NULL,
        lat REAL NOT NULL,
        lng REAL NOT NULL,
        fetched_at INTEGER NOT NULL,
        last_accessed_at INTEGER NOT NULL,
        PRIMARY KEY (cell_id, merchant_id)
      )
    ''');
    const added = {'center_lat', 'center_lng', 'covered_m'};
    Future<Set<String>> cols(Database d) async =>
        (await d.rawQuery('PRAGMA table_info(merchant_tile_cache)'))
            .map((r) => r['name'] as String)
            .toSet();

    await DatabaseHelper.runUpgrade(db, 17, 18);
    expect((await cols(db)).containsAll(added), isTrue);
    // Re-runnable: a second pass must skip, not throw on duplicate columns.
    await DatabaseHelper.runUpgrade(db, 17, 18);
    await db.close();
  });

  test('onUpgrade(8→9) adds merchant_tile_cache.business_status', () async {
    // Pre-v9 cache shape (no business_status) — v9 must ALTER the column in so a
    // cached tile can carry the "Temporarily closed" status (N15).
    final db = await _openDatabase(
      inMemoryDatabasePath,
      options: OpenDatabaseOptions(
        onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
      ),
    );
    await db.execute('''
      CREATE TABLE merchant_tile_cache (
        cell_id TEXT NOT NULL,
        merchant_id TEXT NOT NULL,
        name TEXT NOT NULL,
        category TEXT,
        foursquare_category_id TEXT,
        lat REAL NOT NULL,
        lng REAL NOT NULL,
        fetched_at INTEGER NOT NULL,
        last_accessed_at INTEGER NOT NULL,
        PRIMARY KEY (cell_id, merchant_id)
      )
    ''');
    var cols = (await db.rawQuery('PRAGMA table_info(merchant_tile_cache)'))
        .map((r) => r['name'] as String)
        .toSet();
    expect(cols.contains('business_status'), isFalse);

    await DatabaseHelper.runUpgrade(db, 8, 9);
    cols = (await db.rawQuery('PRAGMA table_info(merchant_tile_cache)'))
        .map((r) => r['name'] as String)
        .toSet();
    expect(cols, contains('business_status'));
    await db.close();
  });

  test(
    'onUpgrade(8→9) is guarded when merchant_tile_cache is absent',
    () async {
      // A migration test with only a subset of tables must not crash on the ALTER —
      // the cache is disposable, so a missing table just skips.
      final db = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
        ),
      );
      await DatabaseHelper.runUpgrade(db, 8, 9); // must not throw
      await db.close();
    },
  );

  test(
    'onUpgrade(10→11) adds cards.originated_manual; fresh install has it',
    () async {
      // Pre-v11 `cards` shape (no originated_manual). v11 must ALTER it in.
      final db = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
        ),
      );
      await db.execute('''
      CREATE TABLE cards (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        source TEXT NOT NULL,
        name TEXT NOT NULL
      )
    ''');
      var cols = (await db.rawQuery('PRAGMA table_info(cards)'))
          .map((r) => r['name'] as String)
          .toSet();
      expect(cols.contains('originated_manual'), isFalse);

      await DatabaseHelper.runUpgrade(db, 10, 11);
      cols = (await db.rawQuery('PRAGMA table_info(cards)'))
          .map((r) => r['name'] as String)
          .toSet();
      expect(cols, contains('originated_manual'));
      await db.close();

      // Fresh install lands the column directly via _onCreate.
      final fresh = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      );
      final freshCols = (await fresh.rawQuery('PRAGMA table_info(cards)'))
          .map((r) => r['name'] as String)
          .toSet();
      expect(freshCols, contains('originated_manual'));
      await fresh.close();
    },
  );

  test('onUpgrade(10→11) is guarded when cards is absent', () async {
    final db = await _openDatabase(
      inMemoryDatabasePath,
      options: OpenDatabaseOptions(
        onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
      ),
    );
    await DatabaseHelper.runUpgrade(db, 10, 11); // must not throw
    await db.close();
  });

  test(
    'onUpgrade(20→21) drops dwell_outcomes; fresh install never has it',
    () async {
      Future<bool> hasTable(Database db) async => (await db.rawQuery(
        "SELECT name FROM sqlite_master WHERE type='table' AND name='dwell_outcomes'",
      )).isNotEmpty;

      final db = await _openDatabase(inMemoryDatabasePath);
      await db.execute(
        'CREATE TABLE dwell_outcomes (id INTEGER PRIMARY KEY, outcome TEXT)',
      );
      await DatabaseHelper.runUpgrade(db, 20, 21);
      expect(await hasTable(db), isFalse);
      await DatabaseHelper.runUpgrade(db, 20, 21); // re-runnable
      await db.close();

      final fresh = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      );
      expect(await hasTable(fresh), isFalse);
      await fresh.close();
    },
  );

  test('onUpgrade(15→16) clears the catalog version so FX fees re-hydrate', () async {
    // Existing rows hold 0.0 for every fee the crawl never captured, which reads
    // as "charges nothing". Nothing rewrites them until the catalog's dataVersion
    // moves, so the migration drops the marker to force one re-import.
    final db = await _openDatabase(
      inMemoryDatabasePath,
      options: OpenDatabaseOptions(
        version: 1,
        onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
      ),
    );
    await db.insert('settings', {
      'user_id': 'u1',
      'key': 'catalog_data_version',
      'value': '123',
    });
    await db.insert('settings', {
      'user_id': 'u1',
      'key': 'default_screen',
      'value': 'advisor',
    });

    await DatabaseHelper.runUpgrade(db, 15, 16);

    final keys = (await db.query('settings'))
        .map((r) => r['key'] as String)
        .toSet();
    expect(keys, isNot(contains('catalog_data_version')));
    // Only that one key — an over-broad delete would drop the user's settings.
    expect(keys, contains('default_screen'));
    await db.close();
  });

  test(
    'onUpgrade(16→17) adds the selectable-bonus schema and is re-runnable',
    () async {
      // A DB physically created at v16: catalog tables from the era before
      // `selection_group`, plus the settings row the migration has to clear.
      final db = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
        ),
      );
      await db.execute(
        'CREATE TABLE users (id TEXT PRIMARY KEY, identifier TEXT NOT NULL)',
      );
      await db.execute('''
        CREATE TABLE settings (
          user_id TEXT NOT NULL,
          key TEXT NOT NULL,
          value TEXT,
          PRIMARY KEY (user_id, key),
          FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
        )
      ''');
      await db.execute(
        'CREATE TABLE card_products (card_product_id TEXT PRIMARY KEY)',
      );
      await db.execute(
        'CREATE TABLE reward_rules (rule_id TEXT PRIMARY KEY, notes TEXT, '
        'earn_constraint TEXT, excluded_categories TEXT)',
      );
      await db.insert('users', {'id': 'u1', 'identifier': 'u1@test'});
      await db.insert('settings', {
        'user_id': 'u1',
        'key': 'catalog_data_version',
        'value': '123',
      });
      await db.insert('settings', {
        'user_id': 'u1',
        'key': 'default_screen',
        'value': 'advisor',
      });
      await db.insert('card_products', {'card_product_id': 'usbank.cash-plus'});

      Future<Set<String>> tables() async => (await db.rawQuery(
        "SELECT name FROM sqlite_master WHERE type='table'",
      )).map((r) => r['name'] as String).toSet();
      Future<Set<String>> ruleCols() async =>
          (await db.rawQuery('PRAGMA table_info(reward_rules)'))
              .map((r) => r['name'] as String)
              .toSet();

      expect(await ruleCols(), isNot(contains('selection_group')));

      await DatabaseHelper.runUpgrade(db, 16, 17);

      expect(await ruleCols(), contains('selection_group'));
      expect(
        await tables(),
        containsAll(<String>[
          'bonus_selection_groups',
          'user_bonus_selections',
        ]),
      );
      // Forces one catalog re-import so the new column/table actually fill —
      // and only that key, never the user's other settings.
      final keys = (await db.query('settings'))
          .map((r) => r['key'] as String)
          .toSet();
      expect(keys, isNot(contains('catalog_data_version')));
      expect(keys, contains('default_screen'));

      // A user's pick survives a replayed migration — the block is guarded, not
      // destructive.
      await db.insert('user_bonus_selections', {
        'group_id': 'usbank.cash-plus#sel-u1-quarter',
        'card_product_id': 'usbank.cash-plus',
        'category': 'gas',
        'chosen_at': '2026-08-22T00:00:00Z',
      });

      // Idempotent: a tester replaying the chain (or a v1 DB that already got
      // the column from _createCatalogTables) must not hit "duplicate column".
      await DatabaseHelper.runUpgrade(db, 16, 17);
      expect(await ruleCols(), contains('selection_group'));
      expect(await db.query('user_bonus_selections'), hasLength(1));
      await db.close();

      // Fresh install lands the same end state via _onCreate.
      final fresh = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      );
      final freshTables = (await fresh.rawQuery(
        "SELECT name FROM sqlite_master WHERE type='table'",
      )).map((r) => r['name'] as String).toSet();
      expect(
        freshTables,
        containsAll(<String>[
          'bonus_selection_groups',
          'user_bonus_selections',
        ]),
      );
      final freshCols = (await fresh.rawQuery(
        'PRAGMA table_info(reward_rules)',
      )).map((r) => r['name'] as String).toSet();
      expect(freshCols, contains('selection_group'));
      await fresh.close();
    },
  );

  test(
    'onUpgrade(1→17) is guarded when reward_rules already has the column',
    () async {
      final db = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
        ),
      );
      await db.execute(
        'CREATE TABLE users (id TEXT PRIMARY KEY, identifier TEXT NOT NULL)',
      );
      // v2 creates reward_rules WITH selection_group via _createCatalogTables,
      // so the v17 ALTER must skip rather than throw.
      await DatabaseHelper.runUpgrade(db, 1, 17);
      final cols = (await db.rawQuery('PRAGMA table_info(reward_rules)'))
          .map((r) => r['name'] as String)
          .toSet();
      expect(cols, contains('selection_group'));
      await db.close();
    },
  );

  test(
    'v23→24 moves the loaded-catalog marker to the device, keeping its value',
    () async {
      // Upgrading must not re-import an already-loaded catalog, and the marker
      // must stop living in per-user settings (which sign-out cascades).
      final fixture = File('test/fixtures/schema_v23.sql').readAsStringSync();
      final dir = Directory.systemTemp.createTempSync('swipewise_mig');
      addTearDown(() => dir.deleteSync(recursive: true));
      final db = await _openDatabase('${dir.path}/v23.db');
      for (final stmt in fixture.split(RegExp(r';\s*\n\s*\n'))) {
        final sql = stmt.trim().replaceAll(RegExp(r';$'), '');
        if (sql.isNotEmpty) await db.execute(sql);
      }
      await db.insert('users', {'id': 'u1', 'identifier': 'U'});
      await db.insert('settings', {
        'user_id': 'u1',
        'key': 'catalog_data_version',
        'value': '123',
      });
      await db.insert('settings', {
        'user_id': 'u1',
        'key': 'default_screen',
        'value': 'advisor',
      });
      await db.insert('settings', {
        'user_id': 'u1',
        'key': 'nearby_dwell_by_category',
        'value': '{"Dining":60}',
      });

      await DatabaseHelper.runUpgrade(db, 23, 24);
      await DatabaseHelper.runUpgrade(db, 23, 24); // re-runnable

      expect(await db.query('catalog_state'), [
        {'id': 1, 'data_version': 123},
      ]);
      final keys = (await db.query('settings'))
          .map((r) => r['key'] as String)
          .toSet();
      expect(keys, {'default_screen'});
      final tables = (await db.rawQuery(
        "SELECT name FROM sqlite_master WHERE type='table'",
      )).map((r) => r['name']).toSet();
      expect(tables, isNot(contains('sync_state')));
      expect(tables, isNot(contains('categories')));
      expect(tables, isNot(contains('merchant_tile_cache')));
      expect(tables, isNot(contains('active_geofences')));
      expect(tables, isNot(contains('boundary_geofence')));

      // Nor does a fresh install create them.
      final fresh = await _openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      );
      final freshTables = (await fresh.rawQuery(
        "SELECT name FROM sqlite_master WHERE type='table'",
      )).map((r) => r['name']).toSet();
      expect(freshTables, isNot(contains('categories')));
      expect(freshTables, isNot(contains('merchant_tile_cache')));
      expect(freshTables, isNot(contains('active_geofences')));
      expect(freshTables, isNot(contains('boundary_geofence')));
      await fresh.close();
    },
  );

  group('v23→24 drops users.bank_customer_id by a table rebuild', () {
    Future<Database> v23File(String path) async {
      final db = await databaseFactoryFfi.openDatabase(path);
      final fixture = File('test/fixtures/schema_v23.sql').readAsStringSync();
      for (final stmt in fixture.split(RegExp(r';\s*\n\s*\n'))) {
        final sql = stmt.trim().replaceAll(RegExp(r';$'), '');
        if (sql.isNotEmpty) await db.execute(sql);
      }
      await db.execute('PRAGMA user_version = 23');
      await db.execute('PRAGMA foreign_keys = ON');
      return db;
    }

    /// Every user-scoped table that cascades from `users`, row for row.
    Future<Map<String, List<Map<String, Object?>>>> children(
      Database db,
    ) async => {
      for (final t in [
        'bank_connections',
        'cards',
        'transactions',
        'card_overrides',
        'card_links',
        'settings',
        'financial_accounts',
        'rotating_activations',
        'sync_runs',
      ])
        t: await db.query(t, orderBy: 'rowid'),
    };

    test(
      'through the real open path, every child row survives and FKs enforce',
      () async {
        final dir = Directory.systemTemp.createTempSync('swipewise_mig');
        addTearDown(() => dir.deleteSync(recursive: true));
        final path = '${dir.path}/v23.db';
        final db = await v23File(path);
        await db.insert('users', {
          'id': 'uid',
          'identifier': 'Owner',
          'email': 'owner@example.com',
          'bank_customer_id': 'uid',
          'first_sync_completed_at': '2026-10-01T00:00:00Z',
          'auth_time': 1700000000,
        });
        await db.insert('bank_connections', {
          'user_institution_id': 'm-chase',
          'user_id': 'uid',
          'member_id': 'm-chase',
          'institution_id': 'i-chase',
          'institution_name': 'Chase',
          'created_at': '2026-01-01 00:00:00',
        });
        await db.insert(
          'financial_accounts',
          await _minimalRowFor(db, 'financial_accounts', 'uid'),
        );
        await db.insert(
          'rotating_activations',
          await _minimalRowFor(db, 'rotating_activations', 'uid'),
        );
        await db.insert('sync_runs', {
          'run_id': 'r1',
          'user_id': 'uid',
          'trigger': 'foreground',
          'started_at': 1,
        });
        for (final id in ['bank:i-chase:1111:sapphire', 'manual:visa:5555']) {
          await db.insert('cards', {
            'id': id,
            'user_id': 'uid',
            'source': id.startsWith('bank:') ? 'bank' : 'manual',
            'name': id,
            'member_id': id.startsWith('bank:') ? 'm-chase' : null,
          });
          for (var i = 0; i < 3; i++) {
            await db.insert('transactions', {
              'id': '$id:$i',
              'user_id': 'uid',
              'card_id': id,
              'amount': 5.0 + i,
              'posted_at': '2026-01-0${i + 1}',
            });
          }
          await db.insert('card_overrides', {
            'card_id': id,
            'user_id': 'uid',
            'custom_name': 'mine $id',
          });
          await db.insert('card_links', {
            'user_id': 'uid',
            'card_id': id,
            'card_product_id': 'p-$id',
            'source': 'user',
          });
        }
        await db.insert('settings', {
          'user_id': 'uid',
          'key': 'default_screen',
          'value': 'advisor',
        });
        final before = await children(db);
        for (final rows in before.values) {
          expect(rows, isNotEmpty);
        }
        await db.close();

        final upgraded = await DatabaseHelper.openWithAppOptionsForTesting(
          databaseFactoryFfi,
          path,
        );
        addTearDown(upgraded.close);

        expect(await children(upgraded), before, reason: 'no cascade');
        expect(await upgraded.query('users'), [
          {
            'id': 'uid',
            'identifier': 'Owner',
            'email': 'owner@example.com',
            'first_sync_completed_at': '2026-10-01T00:00:00Z',
            'auth_time': 1700000000,
          },
        ]);
        expect(await upgraded.getVersion(), currentVersion);
        expect(await upgraded.rawQuery('PRAGMA foreign_key_check'), isEmpty);
        // Foreign keys are back on and point at the rebuilt table.
        expect((await upgraded.rawQuery('PRAGMA foreign_keys')).single.values, [
          1,
        ]);
        await expectLater(
          upgraded.insert('settings', {
            'user_id': 'nobody',
            'key': 'k',
            'value': 'v',
          }),
          throwsA(isA<DatabaseException>()),
        );
        await upgraded.delete('users');
        expect(await upgraded.query('cards'), isEmpty, reason: 'cascade works');
      },
    );

    test(
      'refuses to rebuild with foreign keys on, leaving users intact',
      () async {
        final dir = Directory.systemTemp.createTempSync('swipewise_mig');
        addTearDown(() => dir.deleteSync(recursive: true));
        final db = await v23File('${dir.path}/v23.db');
        addTearDown(db.close);
        await db.insert('users', {'id': 'uid', 'identifier': 'Owner'});
        await db.insert('cards', {
          'id': 'c',
          'user_id': 'uid',
          'source': 'manual',
          'name': 'c',
        });

        await expectLater(
          DatabaseHelper.runUpgrade(db, 23, 24),
          throwsA(isA<Exception>()),
        );
        expect(await db.query('users'), hasLength(1));
        expect(await db.query('cards'), hasLength(1));
      },
    );
  });

  test('v25→26 replaces the saturated column with cap_reach_m', () async {
    final db = await _openDatabase(inMemoryDatabasePath);
    await DatabaseHelper.bootstrapSchema(db);
    await db.execute('DROP TABLE merchant_search_cache');
    await db.execute('''
      CREATE TABLE merchant_search_cache (
        cell_id TEXT NOT NULL, query_key TEXT NOT NULL,
        center_lat REAL NOT NULL, center_lng REAL NOT NULL,
        covered_m REAL NOT NULL, partial INTEGER NOT NULL,
        merchants_json TEXT NOT NULL, fetched_at INTEGER NOT NULL,
        last_accessed_at INTEGER NOT NULL,
        saturated INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY (cell_id, query_key, center_lat, center_lng)
      )
    ''');
    await db.insert('merchant_search_cache', {
      'cell_id': '1:1',
      'query_key': 'k',
      'center_lat': 0.01,
      'center_lng': 0.01,
      'covered_m': 42.0,
      'partial': 0,
      'merchants_json': '[]',
      'fetched_at': 1,
      'last_accessed_at': 1,
      'saturated': 1,
    });
    await DatabaseHelper.runUpgrade(db, 25, 26);
    expect(await db.query('merchant_search_cache'), isEmpty);
    final cols = (await db.rawQuery('PRAGMA table_info(merchant_search_cache)'))
        .map((r) => r['name']);
    expect(cols, contains('cap_reach_m'));
    expect(cols, isNot(contains('saturated')));
  });

  test(
    'v24→26 rebuilds the saved store searches empty and nothing else',
    () async {
      final db = await _openDatabase(inMemoryDatabasePath);
      await DatabaseHelper.bootstrapSchema(db);
      // The v24 table, before `saturated`.
      await db.execute('DROP TABLE merchant_search_cache');
      await db.execute('''
      CREATE TABLE merchant_search_cache (
        cell_id TEXT NOT NULL, query_key TEXT NOT NULL,
        center_lat REAL NOT NULL, center_lng REAL NOT NULL,
        covered_m REAL NOT NULL, partial INTEGER NOT NULL,
        merchants_json TEXT NOT NULL, fetched_at INTEGER NOT NULL,
        last_accessed_at INTEGER NOT NULL,
        PRIMARY KEY (cell_id, query_key, center_lat, center_lng)
      )
    ''');
      await db.insert('merchant_search_cache', {
        'cell_id': '1:1',
        'query_key': 'k',
        'center_lat': 0.01,
        'center_lng': 0.01,
        'covered_m': 40233.5,
        'partial': 0,
        'merchants_json': '[]',
        'fetched_at': 1,
        'last_accessed_at': 1,
      });
      await db.insert('store_picks', {'merchant_id': 'p', 'picked_at': 1});
      await DatabaseHelper.runUpgrade(db, 24, 26);
      await DatabaseHelper.runUpgrade(db, 24, 26); // re-runnable
      expect(await db.query('merchant_search_cache'), isEmpty);
      final cols = (await db.rawQuery(
        'PRAGMA table_info(merchant_search_cache)',
      )).map((r) => r['name']);
      expect(cols, contains('cap_reach_m'));
      expect(cols, isNot(contains('saturated')));
      expect(await db.query('store_picks'), hasLength(1));
    },
  );

  test('v26→27 adds version_note and imports the catalog again', () async {
    final db = await _openDatabase(inMemoryDatabasePath);
    await DatabaseHelper.bootstrapSchema(db);
    await db.execute('ALTER TABLE card_products DROP COLUMN version_note');
    await db.insert('catalog_state', {'id': 1, 'data_version': 7});
    await DatabaseHelper.runUpgrade(db, 26, 27);
    final cols = (await db.rawQuery('PRAGMA table_info(card_products)'))
        .map((r) => r['name']);
    expect(cols, contains('version_note'));
    expect(await db.query('catalog_state'), isEmpty);
    await DatabaseHelper.runUpgrade(db, 26, 27); // re-runnable
  });

  test('v28→29 adds the earlier offer lists', () async {
    final db = await _openDatabase(inMemoryDatabasePath);
    await DatabaseHelper.bootstrapSchema(db);
    final fresh = await db.rawQuery('PRAGMA table_info(offer_copies)');
    await db.execute('DROP TABLE offer_copies');
    await DatabaseHelper.runUpgrade(db, 28, 29);
    await DatabaseHelper.runUpgrade(db, 28, 29); // re-runnable
    expect(await db.rawQuery('PRAGMA table_info(offer_copies)'), fresh);
    expect(fresh, isNotEmpty);
  });

  test('v27→28 adds the bank offer tables', () async {
    const tables = [
      'offer_connections',
      'offer_bank_cards',
      'bank_offers',
      'bank_offer_status',
    ];
    final db = await _openDatabase(inMemoryDatabasePath);
    await DatabaseHelper.bootstrapSchema(db);
    Future<List<Object?>> shape(String t) async => [
      for (final c in await db.rawQuery('PRAGMA table_info($t)')) '$c',
    ];
    final fresh = {for (final t in tables) t: await shape(t)};
    for (final t in tables) {
      await db.execute('DROP TABLE $t');
    }
    await DatabaseHelper.runUpgrade(db, 27, 28);
    await DatabaseHelper.runUpgrade(db, 27, 28); // re-runnable
    for (final t in tables) {
      expect(await shape(t), fresh[t], reason: t);
      expect(fresh[t], isNotEmpty, reason: t);
    }
  });
}

/// A row for [table] filling only its NOT NULL columns without defaults.
Future<Map<String, Object?>> _minimalRowFor(
  Database db,
  String table,
  String userId,
) async {
  final cols = await db.rawQuery('PRAGMA table_info($table)');
  return {
    for (final c in cols)
      if (c['name'] == 'user_id')
        'user_id': userId
      else if (c['notnull'] == 1 && c['dflt_value'] == null)
        c['name'] as String:
            (c['type'] as String).toUpperCase().contains('INT') ||
                (c['type'] as String).toUpperCase().contains('REAL')
            ? 1
            : 'x-${c['name']}',
  };
}
