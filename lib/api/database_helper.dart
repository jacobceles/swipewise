import 'package:sqflite/sqflite.dart';
import 'package:path/path.dart';

import '../util/logger.dart';

/// Every table keyed on `user_id` — i.e. everything that belongs to one
/// identity rather than to the device or the catalog.
///
/// Lives beside the schema because it has to move with it:
/// [DatabaseHelper.reassignUserId] rewrites exactly these tables, so a
/// user-scoped table missing from this list would be silently orphaned the
/// first time a free user upgrades to Pro. `test/api/user_rekey_test.dart`
/// derives the same set from `PRAGMA table_info` and fails if they diverge,
/// so adding a table without updating this list breaks the build rather than
/// someone's wallet.
const List<String> kUserScopedTables = [
  'cards',
  'transactions',
  'card_overrides',
  'settings',
  'financial_accounts',
  'bank_connections',
  'sync_runs',
  'card_links',
  'rotating_activations',
  'offer_connections',
  'offer_bank_cards',
  'bank_offers',
  'bank_offer_status',
  'offer_copies',
];

/// The database on disk was written by a newer build (schema
/// [storedVersion] > [appVersion]), e.g. an older APK side-loaded over a newer
/// one. Opening is refused so the wallet isn't misread or wiped.
class DatabaseDowngradeException implements Exception {
  const DatabaseDowngradeException(this.storedVersion, this.appVersion);

  final int storedVersion;
  final int appVersion;

  @override
  String toString() =>
      'DatabaseDowngradeException: stored schema v$storedVersion is newer '
      'than this build (v$appVersion)';
}

/// The v24 `users` rebuild found foreign keys on, where `DROP TABLE users`
/// would cascade-delete the wallet. Thrown inside the upgrade so it rolls back
/// untouched; [DatabaseHelper] reopens, which turns them off again.
class _ForeignKeysOnDuringRebuild implements Exception {
  const _ForeignKeysOnDuringRebuild();

  @override
  String toString() => 'foreign keys on during the v24 users rebuild';
}

/// Owns the sqflite handle and both schema paths: the `_onCreate` pass for
/// fresh installs and the `_onUpgrade` migration chain for existing ones.
///
/// The app is in internal testing, so testers carry live databases across
/// updates. A schema change is no longer just an `_onCreate` edit: bump
/// `version`, add an `if (oldVersion < N)` block to `_onUpgrade` that migrates
/// the existing schema in place (`ALTER TABLE` / new `CREATE TABLE`), and keep
/// `_onCreate` updated to the same end state so fresh installs land where
/// upgraders do. Test the upgrade path from the prior version, not just create.
class DatabaseHelper {
  static final DatabaseHelper _instance = DatabaseHelper._internal();
  static Database? _database;
  static Future<Database> Function()? _testInit;

  factory DatabaseHelper() => _instance;

  DatabaseHelper._internal();

  /// Test-only hook: override how the underlying database is opened.
  /// Pass a function that opens an in-memory or temp-file DB and runs
  /// `_onCreate` on it, then call `setTestDatabaseFactory(null)` in tearDown
  /// to restore production behavior. Setting this also busts the cached
  /// `_database`.
  static void setTestDatabaseFactory(Future<Database> Function()? init) {
    _testInit = init;
    _database = null;
    _opening = null;
  }

  /// Test-only: schema bootstrap that callers can invoke on a freshly opened
  /// DB to mirror the production CREATE statements without going through
  /// `path_provider`.
  static Future<void> bootstrapSchema(Database db) =>
      _instance._onCreate(db, 1);

  /// Test-only: runs the real `_onUpgrade` migration chain against an
  /// already-open DB, so the upgrade path (not just `_onCreate`) is
  /// exercised from a prior schema version.
  static Future<void> runUpgrade(Database db, int fromVersion, int toVersion) =>
      _instance._onUpgrade(db, fromVersion, toVersion);

  /// Test-only: drops the cached connection so the next `database` getter
  /// reopens. Use after `setTestDatabaseFactory(null)` if you want to force
  /// a re-init in the same process.
  static void resetForTesting() {
    _database = null;
  }

  /// Test-only: runs the real `_onConfigure` pragmas against an already-open
  /// DB. `setTestDatabaseFactory` opens its own connection and so never calls
  /// them, which left the whole of [_onConfigure] untested.
  static Future<void> configureForTesting(Database db) =>
      _instance._onConfigure(db);

  /// One open per isolate, shared by everyone who asks while it's in flight:
  /// two first callers used to both see `_database == null` and both open.
  Future<Database> get database async {
    if (_database != null) return _database!;
    final opening = _opening ??= () async {
      final init = _testInit;
      try {
        if (init == null) return _database = await _initDatabase();
        // Test factories open their own connection, so production's
        // onConfigure (foreign_keys = ON) would never run; apply it here.
        final db = await init();
        await _onConfigure(db);
        return _database = db;
      } finally {
        _opening = null;
      }
    }();
    return opening;
  }

  static Future<Database>? _opening;

  /// Set in the background `ReregisterWorker` engine when the app's UI is
  /// running in the same process: that engine then opens without a version
  /// and leaves create/upgrade to the UI.
  ///
  /// Both engines share ONE native connection (sqflite's single-instance map
  /// is process-wide) and sqflite runs every connection in the process on one
  /// worker thread. What went wrong:
  /// * Opening a native connection that is mid-transaction makes sqflite
  ///   force a ROLLBACK (`rollbackActiveTransactionOnOpen`, on by default in
  ///   debug builds, meant for hot restart). The background engine's open
  ///   rolled back the UI's upgrade: v19→v20 then failed COMMIT with "no
  ///   current transaction" (2026-10-19), v20→v21 recorded version 21 with
  ///   the DROP undone (2026-10-20). Both opens now pass false.
  /// * Separate connections (`singleInstance: false`, tried 2026-10-20)
  ///   deadlock instead: the waiter's BEGIN EXCLUSIVE holds the only thread
  ///   the lock holder needs to commit, so every first launch sat out the
  ///   10 s busy timeout (owner's phone).
  /// One connection, and one engine doing the handshake.
  static bool upgradeElsewhere = false;

  /// Backoff between open attempts. Three attempts total.
  static const List<Duration> _kOpenRetryDelays = [
    Duration(milliseconds: 500),
    Duration(seconds: 2),
  ];

  /// `onDowngrade` for the app's open: the stored schema is newer than this
  /// build understands, so refuse rather than misread or wipe it.
  static Future<void> refuseDowngrade(
    Database db,
    int oldVersion,
    int newVersion,
  ) => throw DatabaseDowngradeException(oldVersion, newVersion);

  /// Deletes the database file. Only for the launch gate's explicit "Reset app
  /// data", the one way past a [DatabaseDowngradeException].
  static Future<void> deleteDatabaseFile() async =>
      deleteDatabase(join(await getDatabasesPath(), 'swipewise.db'));

  /// Opens the database, retrying a lost startup race rather than dying.
  ///
  /// sqflite only wraps the version check in `BEGIN EXCLUSIVE` when the stored
  /// schema version differs from [version], so this races on exactly one
  /// launch: the first after an install or an upgrade. That is also when
  /// `ReregisterWorker` is most likely mid-write on its own connection, which
  /// is how 1.0.2+10 crashed in the field despite `busy_timeout`.
  ///
  /// The pragma only covers waits *inside* SQLite; when it expires the open
  /// still throws, and this is the startup path (`AuthNotifier.checkStatus`),
  /// so an uncaught throw takes the app down before first frame. Retrying the
  /// whole open is what makes losing the race survivable.
  ///
  /// Any DatabaseException, not only SQLITE_BUSY: on 2026-10-19 (v19→v20) the
  /// losing connection got "no current transaction" on the upgrade's COMMIT,
  /// was not retried, and the launch gate read the failure as "never
  /// onboarded" — the welcome screen for a signed-in user. Reopening is safe:
  /// the upgrade re-reads the stored version and each step is guarded.
  Future<Database> _initDatabase() async {
    final String path = join(await getDatabasesPath(), 'swipewise.db');
    for (int attempt = 0; ; attempt++) {
      try {
        if (upgradeElsewhere) {
          // No version: no create/upgrade handshake from this engine.
          return await openDatabase(
            path,
            options: OpenDatabaseOptions(
              onConfigure: _onConfigure,
              rollbackActiveTransactionOnOpen: false,
            ),
          );
        }
        return await openDatabase(path, options: _openOptions());
      } on DatabaseException catch (e) {
        if (attempt >= _kOpenRetryDelays.length) rethrow;
        Log.w('db', 'open failed, retrying', e);
        await Future<void>.delayed(_kOpenRetryDelays[attempt]);
      } on _ForeignKeysOnDuringRebuild catch (e) {
        // Rolled back untouched; the reopen turns foreign keys off again.
        if (attempt >= _kOpenRetryDelays.length) rethrow;
        Log.w('db', 'open failed, retrying', e);
        await Future<void>.delayed(_kOpenRetryDelays[attempt]);
      }
    }
  }

  OpenDatabaseOptions _openOptions() => OpenDatabaseOptions(
    version: 29,
    onConfigure: _onConfigureVersioned,
    onCreate: _onCreate,
    onUpgrade: _onUpgrade,
    onOpen: _onOpen,
    // An older build side-loaded over a newer DB. Refused with a
    // typed error that the launch gate (main.dart) shows, with an
    // explicit "Reset app data" choice — never a silent wipe of the
    // wallet, which lives only on this device.
    onDowngrade: refuseDowngrade,
    rollbackActiveTransactionOnOpen: false,
  );

  /// Test-only: opens [path] through [factory] with the app's real open
  /// options, so an upgrade runs exactly as on a device — configure outside
  /// the transaction, the migrations inside `BEGIN EXCLUSIVE`, then open.
  static Future<Database> openWithAppOptionsForTesting(
    DatabaseFactory factory,
    String path,
  ) => factory.openDatabase(path, options: _instance._openOptions());

  /// [_onConfigure], plus foreign keys OFF when an upgrade is about to rebuild
  /// `users` (see the v24 block). `PRAGMA foreign_keys` is a no-op inside a
  /// transaction and sqflite runs `onUpgrade` inside one, so this is the last
  /// point it can be set. [_onOpen] turns them back on after the commit.
  Future<void> _onConfigureVersioned(Database db) async {
    await _onConfigure(db);
    final stored =
        Sqflite.firstIntValue(await db.rawQuery('PRAGMA user_version')) ?? 0;
    if (stored > 0 && stored < 24) {
      await db.execute('PRAGMA foreign_keys = OFF');
    }
  }

  /// Rebuilds `users` without `bank_customer_id`, by SQLite's documented
  /// 12-step procedure (https://sqlite.org/lang_altertable.html#otheralter).
  /// Runs inside the upgrade transaction with foreign keys OFF: with them on,
  /// `DROP TABLE users` deletes every user row first, and every user-scoped
  /// table cascades on that delete — the whole wallet.
  static Future<void> _dropUsersBankCustomerId(Database db) async {
    final cols = (await db.rawQuery('PRAGMA table_info(users)'))
        .map((r) => r['name'] as String)
        .toList();
    if (!cols.contains('bank_customer_id')) return;
    final fkOn = Sqflite.firstIntValue(
      await db.rawQuery('PRAGMA foreign_keys'),
    );
    if (fkOn != 0) throw const _ForeignKeysOnDuringRebuild();

    final dependents = await db.rawQuery(
      "SELECT sql FROM sqlite_master WHERE tbl_name = 'users' "
      "AND type IN ('index', 'trigger') AND sql IS NOT NULL",
    );
    await db.execute('DROP TABLE IF EXISTS users_new');
    await db.execute(_createUsersSql.replaceFirst('users', 'users_new'));
    final kept = cols.where((c) => c != 'bank_customer_id').join(', ');
    await db.execute('INSERT INTO users_new ($kept) SELECT $kept FROM users');
    await db.execute('DROP TABLE users');
    await db.execute('ALTER TABLE users_new RENAME TO users');
    for (final d in dependents) {
      await db.execute(d['sql'] as String);
    }
    final violations = await db.rawQuery('PRAGMA foreign_key_check');
    if (violations.isNotEmpty) {
      throw StateError('users rebuild broke foreign keys: $violations');
    }
  }

  static const String _createUsersSql = '''
    CREATE TABLE IF NOT EXISTS users (
      id TEXT PRIMARY KEY,
      identifier TEXT NOT NULL,
      email TEXT,
      first_sync_completed_at TEXT,
      auth_time INTEGER
    )
  ''';

  /// When the user last chose each store from a "you may be at one of these"
  /// list. The native dwell check puts the most recent pick first, so two
  /// stores sharing one address stop being a guess after the first tap.
  /// Device-level like `muted_merchants`; capped by [DataRepository.recordStorePick].
  static const String _createMerchantSearchCacheSql = '''
    CREATE TABLE IF NOT EXISTS merchant_search_cache (
      cell_id TEXT NOT NULL,
      query_key TEXT NOT NULL,
      center_lat REAL NOT NULL,
      center_lng REAL NOT NULL,
      covered_m REAL NOT NULL,
      partial INTEGER NOT NULL,
      merchants_json TEXT NOT NULL,
      fetched_at INTEGER NOT NULL,
      last_accessed_at INTEGER NOT NULL,
      cap_reach_m REAL,
      PRIMARY KEY (cell_id, query_key, center_lat, center_lng)
    )
  ''';

  static const String _createStorePicksSql = '''
    CREATE TABLE IF NOT EXISTS store_picks (
      merchant_id TEXT PRIMARY KEY,
      picked_at INTEGER NOT NULL
    )
  ''';

  /// Device-level per-store mute list for dwell notifications. A row here
  /// suppresses geofence registration (Dart, in `GeofenceManager`) and, as a
  /// belt-and-braces guard for fences registered before the mute, the native
  /// dwell post. Keyed by the Google place id. Not user-scoped — the native
  /// receivers read it without a user context, exactly like the cooldown
  /// tables. Mute/unmute writes happen only in Dart; native only reads.
  static const String _createMutedMerchantsSql = '''
    CREATE TABLE IF NOT EXISTS muted_merchants (
      merchant_id TEXT PRIMARY KEY,
      name TEXT NOT NULL,
      muted_at INTEGER NOT NULL
    )
  ''';

  /// Migrates an existing tester's database forward. Each `if (oldVersion < N)`
  /// block brings the schema from version N-1 to N and runs in order, so a
  /// tester two versions behind replays every block between their version and
  /// the current one. Rules:
  ///   • Never edit or remove a block that has shipped — add a new one and bump
  ///     `version` in `_initDatabase`.
  ///   • Mirror every change into `_onCreate` so fresh installs reach the same
  ///     end state.
  ///   • `onConfigure` (foreign_keys = ON) already ran before this.
  ///
  /// Example for the next schema change (bump `version` to 2 alongside it):
  ///   if (oldVersion < 2) {
  ///     await db.execute('ALTER TABLE cards ADD COLUMN nickname TEXT');
  ///   }
  Future<void> _onUpgrade(Database db, int oldVersion, int newVersion) async {
    // v2: the catalog-driven RewardEngine replaces the bundled reward seed.
    // Create the catalog tables (point_systems/card_products/reward_rules/
    // reward_rule_exclusions/product_perks are global; card_links/
    // rotating_activations are user-side) and drop the now-dead seed tables —
    // `wallet_rewards` (rewards) and `card_perks` (perks, now `product_perks`).
    if (oldVersion < 2) {
      await _createCatalogTables(db);
      await db.execute('DROP TABLE IF EXISTS wallet_rewards');
      await db.execute('DROP TABLE IF EXISTS card_perks');
    }
    // v3: migrated to Google Places and Firebase Auth. Clear the tile cache
    // (stale place IDs), the old place-type root-id setting, and the users table
    // (forces Google Sign-In re-login; user-scoped rows cascade-delete).
    //
    // Each statement guards against partial schemas (e.g. migration tests that
    // only create a minimal subset of tables).
    if (oldVersion < 3) {
      final tableNames = (await db.rawQuery(
        "SELECT name FROM sqlite_master WHERE type='table'",
      )).map((r) => r['name'] as String).toSet();
      if (tableNames.contains('merchant_tile_cache')) {
        await db.execute('DELETE FROM merchant_tile_cache');
      }
      if (tableNames.contains('settings')) {
        await db.execute(
          "DELETE FROM settings WHERE key = 'nearby_fsq_root_ids'",
        );
      }
      if (tableNames.contains('users')) {
        await db.execute('DELETE FROM users');
      }
    }
    // v4: `reward_rules.earn_constraint` — a display caveat for "top N spend categories"
    // earns (the bonus reaches only N of the listed categories), shown as inline subtext on
    // the Rewards tab. Guarded: a v1→v4 upgrade already gets the column from
    // `_createCatalogTables` (run in the v2 block above), so only add it when absent.
    if (oldVersion < 4) {
      final ruleCols = (await db.rawQuery('PRAGMA table_info(reward_rules)'))
          .map((r) => r['name'] as String)
          .toSet();
      if (!ruleCols.contains('earn_constraint')) {
        await db.execute(
          'ALTER TABLE reward_rules ADD COLUMN earn_constraint TEXT',
        );
      }
    }
    // v5: `reward_rules.excluded_categories` — JSON array of RewardCategory names a rule
    // does NOT extend to via the travel-superset match (Citi Costco's "travel" excludes
    // transit). Guarded like v4: a fresh v<5 install already gets the column from
    // `_createCatalogTables`, so only add it when absent.
    if (oldVersion < 5) {
      final ruleCols = (await db.rawQuery('PRAGMA table_info(reward_rules)'))
          .map((r) => r['name'] as String)
          .toSet();
      if (!ruleCols.contains('excluded_categories')) {
        await db.execute(
          'ALTER TABLE reward_rules ADD COLUMN excluded_categories TEXT',
        );
      }
    }
    // v6: `debug_trail` was a disposable breadcrumb log; dropped in v8 below.
    // v7: `muted_merchants` — device-level per-store mute list for dwell
    // notifications (see [_createMutedMerchantsSql]).
    if (oldVersion < 7) {
      await db.execute(_createMutedMerchantsSql);
    }
    // v8: drop the disposable `debug_trail` — the geofence/dwell pipeline is
    // proven, so the breadcrumb rig is gone. `IF EXISTS` covers testers who
    // upgrade from before v6 and so never had the table.
    if (oldVersion < 8) {
      await db.execute('DROP TABLE IF EXISTS debug_trail');
    }
    // v9: carry Google Places `businessStatus` onto cached tiles so the
    // "Temporarily closed" badge survives a cache hit (N15). Guarded against a
    // partial schema (migration tests may not create the cache table) — the
    // cache is disposable, so a miss here just means the column arrives on the
    // next fresh install / cache rebuild.
    if (oldVersion < 9) {
      final cacheCols = (await db.rawQuery(
        'PRAGMA table_info(merchant_tile_cache)',
      )).map((r) => r['name'] as String).toSet();
      if (cacheCols.isNotEmpty && !cacheCols.contains('business_status')) {
        await db.execute(
          'ALTER TABLE merchant_tile_cache ADD COLUMN business_status TEXT',
        );
      }
    }
    // v10: manual card linking stores the optional payment due day from the
    // add-card flow. It is intentionally an override: bank-synced due dates
    // remain owned by the sync payload when that support lands.
    if (oldVersion < 10) {
      final overrideCols = (await db.rawQuery(
        'PRAGMA table_info(card_overrides)',
      )).map((r) => r['name'] as String).toSet();
      if (overrideCols.isNotEmpty && !overrideCols.contains('due_day')) {
        await db.execute(
          'ALTER TABLE card_overrides ADD COLUMN due_day INTEGER',
        );
      }
    }
    // v11: `cards.originated_manual` marks a `source='bank'` row that was
    // originally a manual card merged into a live bank link (see
    // `mergeManualCardsWithBank`). Read by `dropMissingInstitutions` so a
    // server-side-detected connection loss demotes the card back to
    // `source='manual'` instead of deleting it outright.
    if (oldVersion < 11) {
      final tableNames = (await db.rawQuery(
        "SELECT name FROM sqlite_master WHERE type='table'",
      )).map((r) => r['name'] as String).toSet();
      if (tableNames.contains('cards')) {
        final cardCols = (await db.rawQuery('PRAGMA table_info(cards)'))
            .map((r) => r['name'] as String)
            .toSet();
        if (!cardCols.contains('originated_manual')) {
          await db.execute(
            'ALTER TABLE cards ADD COLUMN originated_manual INTEGER NOT NULL DEFAULT 0',
          );
        }
      }
    }

    // v12 — one-shot repair for the account-rename card split.
    //
    // `cards.id` is `bank:<institution>:<lastFour>:<accountSlug>`, and the slug
    // comes from the issuer's account NAME. So when Discover relabelled
    // "Discover it Card" to "Discover Card", the id changed: the rebuild wrote
    // the new card, the old id's transactions stayed behind with no `cards` row,
    // and the orphan-recovery read resurrected them as a DUPLICATE wallet card.
    //
    // `BankWriteRepository` now re-keys on rename, but that only prevents NEW
    // splits — it cannot heal one that already happened, because the stale id no
    // longer matches any incoming account. Hence this repair.
    //
    // Only unambiguous cases are touched: the orphan is adopted only when the
    // same institution + last four resolves to exactly ONE surviving card. Two
    // real cards can share a last four at one issuer, and merging those would
    // destroy data — worse than the duplicate being fixed.
    if (oldVersion < 12) {
      await _repairRenamedCardSplits(db);
    }

    // v13 — per-card payment-reminder overrides. The wireframe puts the
    // "Remind me before it's due" toggle and the "How far ahead" choice on the
    // CARD sheet, not only in Settings, so each card can opt out or use its own
    // lead time while Settings supplies the default. NULL = inherit.
    if (oldVersion < 13) {
      final overrideCols = (await db.rawQuery(
        'PRAGMA table_info(card_overrides)',
      )).map((r) => r['name'] as String).toSet();
      if (overrideCols.isNotEmpty) {
        if (!overrideCols.contains('reminder_enabled')) {
          await db.execute(
            'ALTER TABLE card_overrides ADD COLUMN reminder_enabled INTEGER',
          );
        }
        if (!overrideCols.contains('reminder_lead_days')) {
          await db.execute(
            'ALTER TABLE card_overrides ADD COLUMN reminder_lead_days INTEGER',
          );
        }
      }
    }

    // v14 — country + currency on the catalog, for Canada. Both are additive and
    // NULL-means-US/USD, so an old bundle keeps importing unchanged; the columns
    // simply stay empty until a catalog that carries them arrives.
    if (oldVersion < 14) {
      final productCols = (await db.rawQuery(
        'PRAGMA table_info(card_products)',
      )).map((r) => r['name'] as String).toSet();
      if (productCols.isNotEmpty) {
        if (!productCols.contains('country')) {
          await db.execute('ALTER TABLE card_products ADD COLUMN country TEXT');
        }
        if (!productCols.contains('currency')) {
          await db.execute(
            'ALTER TABLE card_products ADD COLUMN currency TEXT',
          );
        }
      }
      final psCols = (await db.rawQuery('PRAGMA table_info(point_systems)'))
          .map((r) => r['name'] as String)
          .toSet();
      if (psCols.isNotEmpty && !psCols.contains('currency')) {
        await db.execute('ALTER TABLE point_systems ADD COLUMN currency TEXT');
      }
    }

    // v16 — force one catalog re-hydrate so `foreign_tx_fee_pct` picks up the
    // negative "unknown" sentinel. Existing rows hold 0.0 for every card whose
    // fee was never captured, which reads as "charges nothing" and is the bug
    // being fixed; nothing rewrites them until the catalog's dataVersion moves,
    // which could be weeks. Clearing the loaded-version marker makes the next
    // launch re-import from the bundle it already has. Catalog data is derived,
    // so this costs one import and no user data.
    if (oldVersion < 16) {
      // Guarded like every other block here: migration tests (and a v1 DB)
      // reach this with only a subset of tables created.
      final hasSettings = (await db.rawQuery(
        "SELECT name FROM sqlite_master WHERE type='table' AND name='settings'",
      )).isNotEmpty;
      if (hasSettings) {
        await db.delete(
          'settings',
          where: 'key = ?',
          whereArgs: ['catalog_data_version'],
        );
      }
    }

    // v15: `dwell_outcomes` was a disposable diagnostic trail; dropped in v21.

    // v17 — selectable bonus categories (N17). Some cards pay their bonus only
    // on a category the cardholder SELECTED (or one the issuer picks from
    // spend), and the app credited every such rule unconditionally: a BoA
    // Customized Cash was recommended for EV charging at 6% to someone who had
    // chosen home improvement and would actually earn 1%.
    //
    // Three additive pieces: `reward_rules.selection_group` (which group a rule
    // belongs to), `bonus_selection_groups` (catalog: the group's mode/choose/
    // period) and `user_bonus_selections` (the user's pick — see the table's
    // own note on why it is NOT part of the catalog wipe).
    //
    // Column guard mirrors v4/v13/v14: a v1 DB reaches here having already
    // gained the column from `_createCatalogTables` in the v2 block, and a
    // migration test may present only a subset of tables.
    if (oldVersion < 17) {
      final ruleCols = (await db.rawQuery('PRAGMA table_info(reward_rules)'))
          .map((r) => r['name'] as String)
          .toSet();
      if (ruleCols.isNotEmpty && !ruleCols.contains('selection_group')) {
        await db.execute(
          'ALTER TABLE reward_rules ADD COLUMN selection_group TEXT',
        );
      }
      await db.execute(_createBonusSelectionGroupsSql);
      await db.execute(_createUserBonusSelectionsSql);

      // Force one catalog re-hydrate, exactly as v16 did. The new column and
      // table are empty until an import fills them, and the loader no-ops
      // while the bundle's `dataVersion` still matches what's recorded — so an
      // install that already fetched a bonus-selection-carrying catalog (whose
      // `selection_group` was dropped for want of a column) would keep ranking
      // on the bug indefinitely. Catalog data is derived; this costs one
      // import and no user data.
      final hasSettings = (await db.rawQuery(
        "SELECT name FROM sqlite_master WHERE type='table' AND name='settings'",
      )).isNotEmpty;
      if (hasSettings) {
        await db.delete(
          'settings',
          where: 'key = ?',
          whereArgs: ['catalog_data_version'],
        );
      }
    }
    // v18: each cached search records the circle it actually covered (its
    // centre and how far out it returned every place), so a cache read only
    // counts when the user is inside it (`TileCache.read`). Rows from older
    // builds keep NULLs and never count as covering — the first read near them
    // searches afresh. Guarded like v9: the cache is disposable.
    if (oldVersion < 18) {
      final cacheCols = (await db.rawQuery(
        'PRAGMA table_info(merchant_tile_cache)',
      )).map((r) => r['name'] as String).toSet();
      if (cacheCols.isNotEmpty) {
        for (final col in ['center_lat', 'center_lng', 'covered_m']) {
          if (!cacheCols.contains(col)) {
            await db.execute(
              'ALTER TABLE merchant_tile_cache ADD COLUMN $col REAL',
            );
          }
        }
      }
    }
    // v19: store_picks (see [_createStorePicksSql]). Additive.
    if (oldVersion < 19) {
      await db.execute(_createStorePicksSql);
    }
    // v20: point_systems.unit, the catalog's own "points" / "miles" word.
    // Nullable and filled by the next catalog import — the catalog that
    // carries it has a new dataVersion, so no forced re-hydrate is needed.
    if (oldVersion < 20) {
      final psCols = (await db.rawQuery('PRAGMA table_info(point_systems)'))
          .map((r) => r['name'] as String)
          .toSet();
      if (psCols.isNotEmpty && !psCols.contains('unit')) {
        await db.execute('ALTER TABLE point_systems ADD COLUMN unit TEXT');
      }
    }
    // v21: drop the disposable `dwell_outcomes` — `files/walkin.log` (debug
    // builds) replaced it. Never written in store builds. `IF EXISTS` covers
    // upgrades from before v15.
    if (oldVersion < 21) {
      await db.execute('DROP TABLE IF EXISTS dwell_outcomes');
    }
    if (oldVersion < 22 && newVersion >= 22) {
      await db.execute(_createMerchantSearchCacheSql);
      // Search data is disposable; wallets and user choices are not.
      final oldCache = await db.rawQuery(
        "SELECT name FROM sqlite_master WHERE name = 'merchant_tile_cache'",
      );
      if (oldCache.isNotEmpty) await db.delete('merchant_tile_cache');
    }
    // v23: cards.member_id (see `cards` in [_onCreate]). Additive: no row is
    // changed except to record the owner, and only where the card's bank has
    // exactly one connection; elsewhere it stays NULL for the next sync to
    // claim rather than being guessed.
    if (oldVersion < 23) {
      final cardCols = (await db.rawQuery('PRAGMA table_info(cards)'))
          .map((r) => r['name'] as String)
          .toSet();
      if (cardCols.isNotEmpty && !cardCols.contains('member_id')) {
        await db.execute('ALTER TABLE cards ADD COLUMN member_id TEXT');
      }
      final hasConnections = (await db.rawQuery(
        "SELECT name FROM sqlite_master WHERE name = 'bank_connections'",
      )).isNotEmpty;
      if (hasConnections) {
        await db.execute('''
          UPDATE cards SET member_id = (
            SELECT bc.user_institution_id FROM bank_connections bc
            WHERE bc.user_id = cards.user_id
              AND bc.institution_id = cards.institution_id
          )
          WHERE source = 'bank' AND (
            SELECT COUNT(*) FROM bank_connections bc
            WHERE bc.user_id = cards.user_id
              AND bc.institution_id = cards.institution_id
          ) = 1 AND member_id IS NULL
        ''');
      }
    }
    // v24: drop `sync_state`, the cross-isolate sync lock. Bank sync only
    // ever ran on the UI isolate, so an in-process lock replaced it
    // (`bankDataLockProvider`). Its rows were transient lock state.
    //
    // Also v24: the loaded-catalog marker moves from per-user `settings` to
    // the device-level `catalog_state` (see [_createCatalogStateSql]). Carried
    // over, so upgrading doesn't re-import a catalog that is already loaded.
    //
    // Also v24: `users.bank_customer_id` (vestigial) is dropped by a table
    // rebuild — see [_dropUsersBankCustomerId].
    //
    // Also v24: drop tables nothing reads: `categories` (never written),
    // `merchant_tile_cache` (replaced by `merchant_search_cache` in v22), and
    // `active_geofences` / `boundary_geofence` (never written; fence state
    // lives natively in `GeofenceMetadataStore`). Their indexes go with them.
    if (oldVersion < 24 && newVersion >= 24) {
      await db.execute('DROP TABLE IF EXISTS sync_state');
      await db.execute('DROP TABLE IF EXISTS categories');
      await db.execute('DROP TABLE IF EXISTS merchant_tile_cache');
      await db.execute('DROP TABLE IF EXISTS active_geofences');
      await db.execute('DROP TABLE IF EXISTS boundary_geofence');
      await _dropUsersBankCustomerId(db);
      await db.execute(_createCatalogStateSql);
      final hasSettings = (await db.rawQuery(
        "SELECT name FROM sqlite_master WHERE type='table' AND name='settings'",
      )).isNotEmpty;
      if (hasSettings) {
        final loaded = Sqflite.firstIntValue(
          await db.rawQuery(
            "SELECT MAX(CAST(value AS INTEGER)) FROM settings "
            "WHERE key = 'catalog_data_version'",
          ),
        );
        if (loaded != null && loaded > 0) {
          await db.insert('catalog_state', {
            'id': 1,
            'data_version': loaded,
          }, conflictAlgorithm: ConflictAlgorithm.replace);
        }
        await db.delete(
          'settings',
          where: 'key = ?',
          whereArgs: ['catalog_data_version'],
        );
        // The per-category dwell waits were never user-settable; the
        // stored copy was unread.
        await db.delete(
          'settings',
          where: 'key = ?',
          whereArgs: ['nearby_dwell_by_category'],
        );
      }
    }
    // v25: saved searches recorded a reply short of Google's 20-place cap as
    // covering the whole search radius (25 mi), so one could stand in for
    // every search nearby for 7 days. They can't be told apart from honest
    // rows; the cache is disposable and refills as the user moves.
    if (oldVersion < 25 && newVersion >= 25) {
      await db.delete('merchant_search_cache');
    }
    // v26: one `saturated` flag (internal-testing v25 only) could not answer
    // both "is the area crowded" and "did the cap set the coverage" when the
    // search's replies disagree. `cap_reach_m` (the shortest reach of a reply
    // that hit the 20-place cap) answers both. Disposable: rebuilt empty.
    if (oldVersion < 26 && newVersion >= 26) {
      await db.execute('DROP TABLE IF EXISTS merchant_search_cache');
      await db.execute(_createMerchantSearchCacheSql);
    }
    // v27: which version of a card a product is. The catalog on the device may
    // already carry the text, dropped on import because the column was missing,
    // so clear the loaded marker: the next launch imports it again.
    if (oldVersion < 27 && newVersion >= 27) {
      final productCols = (await db.rawQuery(
        'PRAGMA table_info(card_products)',
      )).map((r) => r['name'] as String).toSet();
      if (productCols.isNotEmpty && !productCols.contains('version_note')) {
        await db.execute(
          'ALTER TABLE card_products ADD COLUMN version_note TEXT',
        );
        await db.delete('catalog_state');
      }
    }
    // v28: bank offers.
    if (oldVersion < 28 && newVersion >= 28) await _createOfferTables(db);
    // v29: earlier offer lists, to go back to.
    if (oldVersion < 29 && newVersion >= 29) {
      await db.execute(_createOfferCopiesSql);
    }
  }

  /// Re-points transactions stranded under a card id that no longer exists onto
  /// the surviving card for the same institution + last four. See the v12 note.
  static Future<void> _repairRenamedCardSplits(Database db) async {
    final tables = (await db.rawQuery(
      "SELECT name FROM sqlite_master WHERE type='table'",
    )).map((r) => r['name'] as String).toSet();
    if (!tables.contains('cards') || !tables.contains('transactions')) return;

    final orphans = await db.rawQuery('''
      SELECT DISTINCT t.user_id AS user_id, t.card_id AS card_id
      FROM transactions t
      LEFT JOIN cards c ON c.id = t.card_id AND c.user_id = t.user_id
      WHERE c.id IS NULL AND t.card_id LIKE 'bank:%'
    ''');

    for (final row in orphans) {
      final orphanId = row['card_id'] as String?;
      final userId = row['user_id'] as String?;
      if (orphanId == null || userId == null) continue;
      // bank:<institution>:<lastFour>:<slug>
      final parts = orphanId.split(':');
      if (parts.length < 4) continue;
      final institutionId = parts[1];
      final lastFour = parts[2];
      if (lastFour.isEmpty || lastFour == '----') continue;

      final matches = await db.query(
        'cards',
        columns: ['id'],
        where: 'user_id = ? AND institution_id = ? AND last_four = ?',
        whereArgs: [userId, institutionId, lastFour],
      );
      if (matches.length != 1) continue; // absent or ambiguous — leave it alone
      final survivingId = matches.first['id'] as String;
      if (survivingId == orphanId) continue;

      await db.update(
        'transactions',
        {'card_id': survivingId},
        where: 'user_id = ? AND card_id = ?',
        whereArgs: [userId, orphanId],
      );
      // The stale link would otherwise keep pointing at a card that no longer
      // exists; the surviving card has its own row.
      if (tables.contains('card_links')) {
        await db.delete(
          'card_links',
          where: 'user_id = ? AND card_id = ?',
          whereArgs: [userId, orphanId],
        );
      }
    }
  }

  /// sqflite defaults `PRAGMA foreign_keys` OFF. Without this, every
  /// `FOREIGN KEY ... ON DELETE CASCADE` we declare is decorative.
  /// Cleans up after an upgrade the two-engine race half-undid (see
  /// [upgradeElsewhere]): v21 was recorded on the owner's phone with
  /// `dwell_outcomes` still present. Idempotent and cheap.
  ///
  /// Also turns foreign keys back on after an upgrade that needed them off
  /// (see [_onConfigureVersioned]); a no-op otherwise.
  Future<void> _onOpen(Database db) async {
    await db.execute('DROP TABLE IF EXISTS dwell_outcomes');
    await db.execute('PRAGMA foreign_keys = ON');
  }

  Future<void> _onConfigure(Database db) async {
    await db.execute('PRAGMA foreign_keys = ON');
    // Two isolates open this same file: the UI engine, and the background
    // engine `ReregisterWorker` spins up to re-register geofences. They share
    // one native connection, but the native receivers open their own, so
    // writers genuinely contend. Without a busy
    // timeout the loser fails its open-time `BEGIN EXCLUSIVE` the instant the
    // other holds the lock — SQLITE_BUSY out of `_initDatabase`, which is
    // fatal because it surfaces during `AuthNotifier.checkStatus` at startup.
    //
    // 10s, not the 5s that shipped in 1.0.2+10 — that build still crashed in
    // the field. The holder is not necessarily a short write: `ReregisterWorker`
    // budgets its isolate two minutes (`ReregisterWorker.kt`) and writes the
    // tile cache between Places calls. [_initDatabase] retries on top of this
    // for the tail that still loses.
    //
    // Both of these are rawQuery, not execute: they report the value they set,
    // and Android's `execute` is `execSQL`, which rejects any statement that
    // returns rows ("Queries can be performed using ... query or rawQuery
    // methods only"). `foreign_keys` above returns nothing, so it stays execute.
    await db.rawQuery('PRAGMA busy_timeout = 10000');
    // WAL so a reader isn't blocked by the writer at all. This does NOT cover
    // the crash above: the open-time version check takes an EXCLUSIVE *write*
    // lock, and WAL leaves writer-writer contention exactly as it was.
    await db.rawQuery('PRAGMA journal_mode = WAL');
  }

  /// What [reassignUserId] renamed in this process, old id to new, until
  /// [wipeAccount]: the owner stayed the same.
  static final _renamed = <String, String>{};

  /// Moves every row owned by [from] onto [to] in one transaction, then
  /// retires the old `users` row. No-op when the ids match or [from] doesn't
  /// exist.
  ///
  /// This is the free → Pro upgrade path. A free user's identity is a
  /// device-local UUID (see `AuthNotifier`); when they sign in, the wallet
  /// they already built has to follow them onto the Firebase UID. Inserting a
  /// second `users` row instead would strand it — `AuthNotifier.checkStatus`
  /// reads `users` with `limit: 1` and would pick between the two arbitrarily.
  ///
  /// The ordering is dictated by `PRAGMA foreign_keys = ON` (see
  /// [_onConfigure]): every table in [kUserScopedTables] references
  /// `users(id)` and SQLite enforces that immediately, so the destination row
  /// must exist *before* anything is repointed at it and the source row can
  /// only be deleted *after*.
  ///
  /// Throws — inside the transaction, so nothing partial lands — if [to]
  /// already holds rows that collide with [from] on a primary key. That is a
  /// merge, not a re-key, and there is no sane silent answer to it.
  Future<void> reassignUserId({
    required String from,
    required String to,
  }) async {
    if (from == to) return;
    final db = await database;
    await db.transaction((txn) async {
      final rows = await txn.query(
        'users',
        where: 'id = ?',
        whereArgs: [from],
        limit: 1,
      );
      if (rows.isEmpty) return;
      await txn.insert('users', {...rows.first, 'id': to});
      for (final table in kUserScopedTables) {
        await txn.update(
          table,
          {'user_id': to},
          where: 'user_id = ?',
          whereArgs: [from],
        );
      }
      await txn.delete('users', where: 'id = ?', whereArgs: [from]);
      _renamed[from] = to;
    });
  }

  /// Empties this phone of its account, all or nothing: the owner with every
  /// table keyed on it, and what belongs to the owner without saying so.
  Future<void> wipeAccount() async {
    await (await database).transaction((txn) async {
      // Never re-key the old owner's wallet onto the guest.
      await txn.delete('users');
      for (final table in [
        'muted_merchants',
        'store_picks',
        'user_bonus_selections',
        'merchant_notification_cooldown',
        'category_notification_cooldown',
        // Where this account has been (nearby lookups) and its banks' names.
        'merchant_search_cache',
        'institutions_cache',
      ]) {
        await txn.delete(table);
      }
    });
    _renamed.clear();
  }

  /// The one way to write account data into a table without a `user_id`
  /// (store lists, mutes, picks, bonus choices, bank names). [write] runs only
  /// while [userId] is still this phone's account, checked in the same
  /// transaction, so work that outlives a sign-out leaves nothing behind for
  /// the next account. What a guest does while signing in lands in the account
  /// the guest became. Tables with a `user_id` get the same from their foreign
  /// key. Returns whether it ran: only then may the screen say "saved".
  Future<bool> writeAs(
    String userId,
    Future<void> Function(Transaction txn) write,
  ) async => (await database).transaction((txn) async {
    final owner = await txn.query(
      'users',
      columns: ['id'],
      where: 'id IN (?, ?)',
      whereArgs: [userId, _renamed[userId]],
    );
    if (owner.isEmpty) return false;
    await write(txn);
    return true;
  });

  Future _onCreate(Database db, int version) async {
    // Single-row users table: `id` is the local UUID or the Firebase UID,
    // `identifier` the display name. No aggregator credentials live here.
    //
    // `email` is set exactly when signed in with Google. The account service
    // maps that account to its aggregator Customer, which is how a reinstall
    // (or a second device) gets the user's prior banks back.
    //
    // `first_sync_completed_at` gates the orphan-Member cleanup pass in
    // the sync engine: on a fresh-install / post-reinstall sync the
    // local DB is empty so every Sophtron Member would look like an
    // orphan; skipping cleanup until at least one successful sync has
    // landed prevents recovery from accidentally wiping banks at
    // Sophtron.
    await db.execute(_createUsersSql);

    // ────── cards ──────
    //
    // `id` shape: `bank:<institution_id>:<last_four>:<account_slug>` for
    // Sophtron rows, free-form for manual cards. `account_slug` is the
    // sanitized AccountName (or first 8 of AccountID when name is missing)
    // and disambiguates the joint-card case where two cards from the same
    // bank share `last_four`. See `stableCardId` in
    // `card_repository.dart`.
    //
    // No FK from `card_overrides` to `cards` on purpose: overrides survive
    // every sync-side wipe path — `rebuildInstitution`,
    // `dropMissingInstitutions`, `replaceBankData`, and
    // explicit disconnect — and re-attach the moment a card with the
    // same deterministic id reappears. The `id` shape above is stable
    // across re-links of the same physical card, so the user's saved
    // credit limit, Identify-Card pick, and custom rename hold through
    // every flow that wasn't an outright bank disconnect by the user.
    //
    // `originated_manual` is set on a `source='bank'` row when
    // `mergeManualCardsWithBank` collapses a manual card into it. It's the
    // breadcrumb `dropMissingInstitutions` reads to demote the row back to
    // `source='manual'` (rather than delete it) when Sophtron stops
    // returning the connection server-side — see [BankWriteRepository].
    //
    // `member_id` is the Sophtron member (bank login) whose sync wrote a bank
    // card. Card ids are per account, so two logins at one institution keep
    // separate cards; the owner scopes each login's rebuild, drop and
    // disconnect to its own cards. NULL = not yet claimed (pre-v23 rows at a
    // bank with several connections, manual cards).
    await db.execute('''
      CREATE TABLE IF NOT EXISTS cards (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        source TEXT NOT NULL,
        provider TEXT,
        name TEXT NOT NULL,
        last_four TEXT,
        account_slug TEXT,
        institution_id TEXT,
        network TEXT,
        image_url TEXT,
        institution_logo TEXT,
        account_type TEXT,
        sub_type TEXT,
        originated_manual INTEGER NOT NULL DEFAULT 0,
        created_at TEXT DEFAULT CURRENT_TIMESTAMP,
        member_id TEXT,
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');

    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_cards_user ON cards(user_id)',
    );
    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_cards_institution ON cards(institution_id)',
    );

    // ────── transactions ──────
    //
    // `id` is a stable composite built from (card_id, posted_date, abs_amount
    // in cents, normalized_description_hash). Normalization (description
    // lowercased + whitespace collapsed; amount in integer cents) so a
    // re-sync that emits a re-cased description or sign-flipped amount
    // doesn't double-insert. See `transactionStableId` in
    // `transaction_repository.dart`.
    //
    // Foreign key to users cascades (logout wipes everything); NOT cascading
    // from cards (deleting a bank link preserves spend history).
    //
    // `brand_id` is a free-form text column referring to a logical brand
    // slug in the in-code registry (`reward_category_mapper.dart`). No FK:
    // the registry is the single source of truth, never empty, and only
    // produces slugs the registry itself defines, so a FK would only ever
    // catch our own ordering bugs (which it did, repeatedly). Display
    // names + categories for the slug come from `brandDisplayNameFor()`
    // and `brandDefaultCategory()` at read time.
    //
    // Two category columns, deliberately separate:
    //   `category`        — display only. The bank's free-text label
    //                       ("Food & Drink"), falling back to the
    //                       classifier's human label when the bank gives
    //                       none. Never parsed back into an enum.
    //   `reward_category` — canonical `RewardCategory.name` ('onlineGrocery'),
    //                       set by the classifier for every debit. This is
    //                       the engine / insights input; it matches the
    //                       catalog's `reward_rules.category` (the enum `.name`).
    await db.execute('''
      CREATE TABLE IF NOT EXISTS transactions (
        id TEXT NOT NULL,
        user_id TEXT NOT NULL,
        posted_at TEXT,
        created_at TEXT,
        name TEXT,
        merchant TEXT,
        category TEXT,
        reward_category TEXT,
        category_id TEXT,
        brand_id TEXT,
        type TEXT,
        amount REAL,
        currency TEXT,
        rewards_earned REAL,
        reward_multiplier REAL,
        card TEXT,
        card_id TEXT,
        card_last_four TEXT,
        status TEXT DEFAULT 'POSTED',
        raw_json TEXT,
        first_seen_at TEXT DEFAULT CURRENT_TIMESTAMP,
        last_seen_at TEXT DEFAULT CURRENT_TIMESTAMP,
        PRIMARY KEY (id, user_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');

    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_tx_user_posted ON transactions(user_id, posted_at DESC)',
    );
    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_tx_card ON transactions(card_id)',
    );
    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_tx_category_id ON transactions(category_id)',
    );
    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_tx_brand ON transactions(brand_id)',
    );

    // Long-lived snapshot of every Sophtron institution we've seen via
    // sync (`institution_id` -> name + logo). Never wiped, so orphan
    // transactions whose `bank_connections` row was deleted (manual
    // disconnect, or a different-catalog reconnect) can still render
    // their bank label and logo. Updated on every successful member
    // resolution.
    await db.execute('''
      CREATE TABLE IF NOT EXISTS institutions_cache (
        institution_id TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        logo TEXT,
        last_seen_at TEXT DEFAULT CURRENT_TIMESTAMP
      )
    ''');

    // User-set overrides keyed by the same stable card id `cards.id` uses.
    // Survives `replaceBankData` (which only wipes `cards`) so renames,
    // identifications, and manual credit limits re-attach automatically
    // when the next sync recreates the card row with the same id.
    //
    // `product_identification` replaces a prior provider-specific product-id
    // column. The catalog-rewrite §3 swap-in will reuse this column, paired with
    // `identification_source` ('user' / 'heuristic' / 'bin') to track how
    // the binding was made.
    await db.execute('''
      CREATE TABLE IF NOT EXISTS card_overrides (
        card_id TEXT NOT NULL,
        user_id TEXT NOT NULL,
        manual_credit_limit REAL,
        custom_name TEXT,
        product_identification TEXT,
        identification_source TEXT,
        due_day INTEGER,
        -- Per-card reminder overrides (N12). NULL = inherit the global setting:
        -- `reminder_enabled` NULL means "follow the master toggle", and
        -- `reminder_lead_days` NULL means "use the default lead time". Storing
        -- them here (not on `cards`) keeps them safe from the sync rebuild,
        -- which replaces `cards` wholesale.
        reminder_enabled INTEGER,
        reminder_lead_days INTEGER,
        updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
        PRIMARY KEY (card_id, user_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');

    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_card_overrides_user ON card_overrides(user_id)',
    );

    await db.execute('''
      CREATE TABLE IF NOT EXISTS settings (
        user_id TEXT NOT NULL,
        key TEXT NOT NULL,
        value TEXT,
        PRIMARY KEY (user_id, key),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');

    // Per-card balance snapshot from the aggregator. Columns cover only what
    // we consume today; the full FDX payload is kept in `raw_json` so a future
    // field (e.g. rewards, if an aggregator ever returns them) can be lit up by
    // adding a column + back-filling from raw_json — no re-sync, no breakage.
    await db.execute('''
      CREATE TABLE IF NOT EXISTS financial_accounts (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        linked_card_id TEXT,
        bank_name TEXT,
        mask TEXT,
        balance_available REAL,
        balance_current REAL,
        balance_limit REAL,
        raw_json TEXT,
        synced_at TEXT DEFAULT CURRENT_TIMESTAMP,
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
        FOREIGN KEY (linked_card_id) REFERENCES cards (id) ON DELETE CASCADE
      )
    ''');

    await db.execute(_createMerchantSearchCacheSql);

    // Per-merchant cooldown (e.g. don't re-notify the same Kohl's for 6h).
    await db.execute('''
      CREATE TABLE IF NOT EXISTS merchant_notification_cooldown (
        merchant_id TEXT PRIMARY KEY,
        last_notified_at INTEGER NOT NULL
      )
    ''');

    // Per-category cooldown (e.g. one Retail notification while walking
    // through a strip mall — don't fire for every store inside it).
    await db.execute('''
      CREATE TABLE IF NOT EXISTS category_notification_cooldown (
        category TEXT PRIMARY KEY,
        last_notified_at INTEGER NOT NULL
      )
    ''');

    // Device-level per-store mute list for dwell notifications.
    await db.execute(_createMutedMerchantsSql);
    await db.execute(_createStorePicksSql);

    // One row per bank Member (link) we resolve from Sophtron v2. Drives
    // the per-link transaction sync. `user_institution_id` holds the
    // Sophtron v2 MemberID despite the older-sounding column name.
    await db.execute('''
      CREATE TABLE IF NOT EXISTS bank_connections (
        user_institution_id TEXT NOT NULL,
        user_id TEXT NOT NULL,
        member_id TEXT,
        institution_id TEXT,
        institution_name TEXT,
        institution_logo TEXT,
        last_synced_at TEXT,
        last_sync_status TEXT,
        last_sync_error TEXT,
        created_at TEXT DEFAULT CURRENT_TIMESTAMP,
        PRIMARY KEY (user_institution_id, user_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');

    // ────── sync_runs ──────
    //
    // Per-run timing + outcome. Powers diagnostics ("why did sync take
    // 90s?") that the progress-event stream can't answer after the fact.
    // Pruned via an LRU sweep so the table doesn't grow unbounded.
    await db.execute('''
      CREATE TABLE IF NOT EXISTS sync_runs (
        run_id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        trigger TEXT NOT NULL,
        started_at INTEGER NOT NULL,
        ended_at INTEGER,
        member_count INTEGER,
        card_count INTEGER,
        tx_count INTEGER,
        error_count INTEGER,
        outcome TEXT,
        members_json TEXT,
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');

    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_sync_runs_user_started ON sync_runs(user_id, started_at DESC)',
    );

    // ────── api_circuit_breakers ──────
    //
    // Cross-isolate breaker state for external APIs (Google Places, Sophtron, etc.).
    // Replaces the per-isolate `static` fields that diverged between
    // foreground and the geofence-reregister entry. `opened_until` is
    // a future ms-epoch; null means closed.
    await db.execute('''
      CREATE TABLE IF NOT EXISTS api_circuit_breakers (
        service TEXT PRIMARY KEY,
        failure_count INTEGER NOT NULL DEFAULT 0,
        opened_until INTEGER,
        last_failure_at INTEGER
      )
    ''');

    await _createCatalogTables(db);
    await db.execute(_createCatalogStateSql);
    await _createOfferTables(db);
    await db.execute(_createOfferCopiesSql);
  }

  /// A login's offers as an earlier sync left them, as JSON: what
  /// `OfferRepository.undoSyncs` goes back to. On this phone only.
  static const String _createOfferCopiesSql = '''
    CREATE TABLE IF NOT EXISTS offer_copies (
      user_id TEXT NOT NULL,
      connection_id TEXT NOT NULL,
      synced_at INTEGER NOT NULL,
      content TEXT NOT NULL,
      PRIMARY KEY (user_id, connection_id, synced_at),
      FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
    )
  ''';

  /// Bank offers (`lib/offers/`), kept apart from `bank_connections`: the
  /// aggregator's sync drops every connection it doesn't know.
  ///
  /// No foreign keys between the four. [reassignUserId] moves one table at a
  /// time with foreign keys on, so a composite key holding `user_id` would
  /// refuse it. `OfferRepository` deletes them together instead.
  static Future<void> _createOfferTables(Database db) async {
    // `profile` names this phone's WebView profile, null until it signs in.
    // A disconnected bank keeps its row, so a backup can tell "disconnected"
    // from "never seen on this phone".
    await db.execute('''
      CREATE TABLE IF NOT EXISTS offer_connections (
        user_id TEXT NOT NULL,
        connection_id TEXT NOT NULL,
        profile TEXT,
        connected_at INTEGER,
        disconnected_at INTEGER,
        last_synced_at INTEGER,
        last_outcome TEXT,
        added_count INTEGER,
        total_count INTEGER,
        PRIMARY KEY (user_id, connection_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');
    // `bank_card_id` is a hash of the bank's own id. `card_id` is the wallet
    // card, without a foreign key like `card_overrides`.
    await db.execute('''
      CREATE TABLE IF NOT EXISTS offer_bank_cards (
        user_id TEXT NOT NULL,
        connection_id TEXT NOT NULL,
        bank_card_id TEXT NOT NULL,
        label TEXT NOT NULL,
        last_four TEXT,
        card_id TEXT,
        matched_by TEXT,
        PRIMARY KEY (user_id, connection_id, bank_card_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');
    await db.execute('''
      CREATE TABLE IF NOT EXISTS bank_offers (
        user_id TEXT NOT NULL,
        connection_id TEXT NOT NULL,
        offer_id TEXT NOT NULL,
        store TEXT NOT NULL,
        category TEXT,
        reward_kind TEXT NOT NULL,
        reward_value REAL NOT NULL,
        max_back REAL,
        min_spend REAL,
        max_uses INTEGER,
        starts_at INTEGER,
        ends_at INTEGER,
        ends_on TEXT,
        channel TEXT NOT NULL,
        subscription INTEGER NOT NULL DEFAULT 0,
        terms TEXT,
        PRIMARY KEY (user_id, connection_id, offer_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');
    // `bank_card_id` is '*' when the bank has one list for all eligible cards.
    // `uses_count`, `last_used_on` and `last_used_amount` are spending history:
    // never backed up.
    await db.execute('''
      CREATE TABLE IF NOT EXISTS bank_offer_status (
        user_id TEXT NOT NULL,
        connection_id TEXT NOT NULL,
        offer_id TEXT NOT NULL,
        bank_card_id TEXT NOT NULL,
        state TEXT NOT NULL,
        used_by_user INTEGER NOT NULL DEFAULT 0,
        uses_count INTEGER,
        last_used_on TEXT,
        last_used_amount REAL,
        PRIMARY KEY (user_id, connection_id, offer_id, bank_card_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');
  }

  /// Which catalog `dataVersion` is hydrated into the catalog tables. One row,
  /// device-level like the tables it describes: it used to live in per-user
  /// `settings`, so every sign-out (which cascades `settings`) forced a full
  /// re-import of an unchanged catalog. A migration that needs to force a
  /// re-hydrate deletes this row.
  static const String _createCatalogStateSql = '''
    CREATE TABLE IF NOT EXISTS catalog_state (
      id INTEGER PRIMARY KEY CHECK (id = 1),
      data_version INTEGER NOT NULL
    )
  ''';

  /// The catalog-driven RewardEngine schema (Track B), shared by `_onCreate`
  /// (fresh installs) and the v2 `_onUpgrade` block (existing testers).
  ///
  /// Everything up to and including `bonus_selection_groups` is the
  /// **catalog**: global, read-mostly, hydrated from the bundled
  /// `catalog-v{version}.json` by `CatalogLoader`. They carry no user FK —
  /// they're the same for everyone and survive user-scoped wipes.
  /// `card_links` / `rotating_activations` / `user_bonus_selections` are the
  /// **user-side** tables, which a catalog re-hydrate must never touch.
  ///
  /// Creation order matters: `onConfigure` turns `foreign_keys` ON, so a
  /// referenced table must exist before its referencer — point_systems and
  /// card_products before reward_rules, reward_rules before its exclusions.
  ///
  /// Like `card_overrides`, `card_links`/`rotating_activations` carry **no FK
  /// on `card_id`** so they survive `replaceBankData` and re-attach when a card
  /// with the same stable id reappears; the binding outlives a re-link.
  /// Catalog half of a **selectable bonus**: "choose 1 of 9 categories" (Bank
  /// of America Customized Cash) or "your top 2 spend categories each cycle"
  /// (Amex Business Gold). Global catalog data, hydrated from the bundle's
  /// `bonus_selections` array and wiped with the rest of the catalog.
  ///
  /// Keyed by GROUP, never by card: U.S. Bank Cash+ carries two independent
  /// groups (choose 1 of 3 *and* choose 2 of 6, different rates, both
  /// quarterly), and a per-card key would collapse them into one.
  ///
  /// Only the identity columns are NOT NULL. `choose`/`mode`/`period` are
  /// nullable because the whole catalog import is one transaction: a single
  /// group row missing a field would otherwise roll back every table. An
  /// unreadable `mode` is handled where it matters — the ranker refuses to
  /// credit a group it can't prove is available.
  static const String _createBonusSelectionGroupsSql = '''
    CREATE TABLE IF NOT EXISTS bonus_selection_groups (
      group_id TEXT PRIMARY KEY,
      card_product_id TEXT NOT NULL REFERENCES card_products(card_product_id),
      -- How many of the group's categories earn the bonus at once.
      choose INTEGER,
      -- 'user_choice' (the cardholder picks) | 'automatic' (the issuer picks
      -- from spend, which the app cannot see).
      mode TEXT,
      -- 'month' | 'quarter' | 'year' | NULL — how often the pick can change.
      period TEXT
    )
  ''';

  /// The categories the user picked for a `user_choice` group — **user data**,
  /// and the one table in the catalog family a catalog refresh must never
  /// touch. `CatalogRepository.replaceCatalog` wipes every catalog table on
  /// every sync; this one is deliberately absent from that list.
  ///
  /// Carries no foreign key, for the same reason `card_links` carries none on
  /// `card_id`: the row has to outlive the thing it points at. A catalog
  /// re-hydrate deletes and re-inserts every `bonus_selection_groups` row, and
  /// an FK would either cascade the user's choice away or abort the import.
  ///
  /// Not user-scoped (no `user_id`, so it stays out of [kUserScopedTables]):
  /// the pick is a property of the physical card in the wallet, so it must
  /// survive a sign-in re-key. Logout explicitly clears this device-global
  /// table along with `muted_merchants`. One row per chosen category.
  static const String _createUserBonusSelectionsSql = '''
    CREATE TABLE IF NOT EXISTS user_bonus_selections (
      group_id TEXT NOT NULL,
      card_product_id TEXT NOT NULL,
      category TEXT NOT NULL,
      chosen_at TEXT,
      PRIMARY KEY (group_id, category)
    )
  ''';

  Future<void> _createCatalogTables(Database db) async {
    await db.execute('''
      CREATE TABLE IF NOT EXISTS point_systems (
        point_system_id TEXT PRIMARY KEY,
        display_name TEXT NOT NULL,
        baseline_cent_value REAL NOT NULL,
        valuation_source TEXT,
        valuation_updated_at TEXT,
        -- Which currency `baseline_cent_value` is denominated in. NULL = USD.
        -- Values are NOT converted between currencies — see the ranking note in
        -- reward_engine.dart.
        currency TEXT,
        -- 'cash' | 'points' | 'miles' | 'other' (v20). NULL on catalogs
        -- published before the engine sent it: see rewardCurrencyLabel.
        unit TEXT
      )
    ''');

    await db.execute('''
      CREATE TABLE IF NOT EXISTS card_products (
        card_product_id TEXT PRIMARY KEY,
        issuer TEXT NOT NULL,
        display_name TEXT NOT NULL,
        network TEXT,
        annual_fee_usd REAL,
        -- NOT NULL, so "never captured" is carried as a NEGATIVE sentinel
        -- written by CatalogLoader rather than NULL — this table has two FK
        -- dependents and dropping NOT NULL would mean a rebuild. 0.0 means the
        -- card genuinely charges nothing; < 0 means unknown. No real fee is
        -- negative. See CatalogLoader._markUnknownFxFee.
        foreign_tx_fee_pct REAL NOT NULL DEFAULT 0.0,
        image_url TEXT,
        catalog_version TEXT NOT NULL,
        retired_at TEXT,
        -- NULL means US/USD: catalogs published before Canada carried neither
        -- column, and every card in them was American.
        country TEXT,
        currency TEXT,
        -- Tells apart two versions of one card (v27). NULL for all others.
        version_note TEXT
      )
    ''');

    await db.execute('''
      CREATE TABLE IF NOT EXISTS reward_rules (
        rule_id TEXT PRIMARY KEY,
        card_product_id TEXT NOT NULL REFERENCES card_products(card_product_id),
        kind TEXT NOT NULL,
        category TEXT,
        brand TEXT,
        rate REAL NOT NULL,
        point_system_id TEXT NOT NULL REFERENCES point_systems(point_system_id),
        valid_from TEXT,
        valid_to TEXT,
        rotation_year INTEGER,
        rotation_quarter INTEGER,
        requires_activation INTEGER NOT NULL DEFAULT 0,
        cap_spend_amount_usd REAL,
        cap_period TEXT,
        cap_group TEXT,
        notes TEXT,
        earn_constraint TEXT,
        excluded_categories TEXT,
        selection_group TEXT
      )
    ''');

    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_rules_product ON reward_rules(card_product_id)',
    );
    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_rules_category ON reward_rules(category)',
    );
    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_rules_brand ON reward_rules(brand)',
    );
    await db.execute(
      'CREATE INDEX IF NOT EXISTS idx_rules_rotation ON reward_rules(rotation_year, rotation_quarter)',
    );

    await db.execute('''
      CREATE TABLE IF NOT EXISTS reward_rule_exclusions (
        rule_id TEXT NOT NULL REFERENCES reward_rules(rule_id),
        brand TEXT NOT NULL,
        PRIMARY KEY (rule_id, brand)
      )
    ''');

    await db.execute(_createBonusSelectionGroupsSql);

    // Card benefits/credits (travel insurance, purchase protection, lounge &
    // statement credits, …) attached to a product. Global catalog data, like
    // reward_rules; the user's card inherits them via card_links. Replaces the
    // old user-scoped, seed-populated `card_perks` table.
    await db.execute('''
      CREATE TABLE IF NOT EXISTS product_perks (
        card_product_id TEXT NOT NULL REFERENCES card_products(card_product_id),
        perk_id TEXT NOT NULL,
        kind TEXT,
        title TEXT,
        description TEXT,
        frequency TEXT,
        value_estimate REAL,
        calendar_max_year_amount REAL,
        how_to_earn TEXT,
        image_uri TEXT,
        redemption_url TEXT,
        PRIMARY KEY (card_product_id, perk_id)
      )
    ''');

    await db.execute('''
      CREATE TABLE IF NOT EXISTS card_links (
        user_id TEXT NOT NULL,
        card_id TEXT NOT NULL,
        card_product_id TEXT NOT NULL,
        source TEXT NOT NULL,
        confidence REAL,
        linked_at TEXT DEFAULT CURRENT_TIMESTAMP,
        PRIMARY KEY (user_id, card_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');

    await db.execute('''
      CREATE TABLE IF NOT EXISTS rotating_activations (
        user_id TEXT NOT NULL,
        card_id TEXT NOT NULL,
        rotation_year INTEGER NOT NULL,
        rotation_quarter INTEGER NOT NULL,
        activated_at TEXT,
        PRIMARY KEY (user_id, card_id, rotation_year, rotation_quarter),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      )
    ''');

    await db.execute(_createUserBonusSelectionsSql);
  }
}
