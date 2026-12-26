import 'dart:convert';

import 'package:firebase_crashlytics/firebase_crashlytics.dart';
import 'package:flutter/foundation.dart' show compute, visibleForTesting;
import 'package:flutter/services.dart' show rootBundle;

import '../util/logger.dart';
import 'catalog_repository.dart';
import 'database_helper.dart';
import 'remote_asset_service.dart';

/// Outcome of a [CatalogLoader.hydrateIfNeeded] call.
enum CatalogLoadResult {
  /// Catalog tables were (re)hydrated from the bundle.
  loaded,

  /// Bundle `dataVersion` already matches what's loaded — no-op.
  upToDate,

  /// Bundle `schemaVersion` is newer than this build understands. The DB was
  /// left untouched; the UI should prompt "update SwipeWise".
  needsAppUpdate,

  /// The asset failed to load/parse. DB untouched.
  error,
}

/// Hydrates the catalog into the six global catalog tables (point_systems,
/// card_products, reward_rules, reward_rule_exclusions, product_perks,
/// bonus_selection_groups) from the first available source: R2 (ETag-gated) →
/// the local R2 cache → the bundled asset (the offline floor shipped with the
/// app). So even a first launch with no network gets a working rewards engine
/// instead of empty tables.
///
/// Idempotent and cheap to call on every boot: it re-hydrates only when the
/// bundle's `dataVersion` differs from what's recorded as loaded.
class CatalogLoader {
  CatalogLoader({CatalogRepository? catalog, RemoteAssetService? remote})
    : _catalog = catalog ?? CatalogRepository(DatabaseHelper()),
      _remote = remote ?? RemoteAssetService();

  /// Path used by tests to locate the catalog JSON on disk.
  static const String defaultAssetPath = 'test/fixtures/catalog.json';

  /// The offline floor: a catalog snapshot shipped in the app bundle, loaded when
  /// R2 is unreachable and there's no local cache yet (e.g. a first launch with no
  /// network).
  ///
  /// Deliberately allowed to go stale. It is a floor, not a mirror: [hydrateIfNeeded]
  /// tries R2 on every boot, so this is only ever read by an install that has never
  /// once fetched successfully, and their first online launch replaces it. Its
  /// freshness is bounded by the last refresh before the release build (checked
  /// by `tool/check_catalog_floor.py`, which `tool/release.sh` runs) — which is
  /// all the freshness it can have anyway, since the APK freezes it at build time. A pre-commit hook used to re-sync it on every card edit; that was
  /// removed because it churned 2.3 MB through git history without changing what
  /// any user ever saw.
  static const String _bundledCatalogAsset = 'assets/catalog/free.json';

  /// Highest catalog `schemaVersion` this build can read. A bundle declaring
  /// a higher schema means the app binary is behind the catalog structure.
  static const int supportedSchemaVersion = 1;

  final CatalogRepository _catalog;
  final RemoteAssetService? _remote;

  /// True after a [hydrateIfNeeded] that started with nothing loaded (a fresh
  /// install, or a migration that forces a re-hydrate) and loaded the saved copy
  /// or the bundled floor without trying R2. The caller then runs
  /// [refreshFromRemote] in the background, and refreshes whatever reads the
  /// catalog if it applies.
  bool get remoteRefreshDue => _remoteRefreshDue;
  bool _remoteRefreshDue = false;

  Future<CatalogLoadResult> hydrateIfNeeded() async {
    _remoteRefreshDue = false;
    final loaded = await _catalog.loadedDataVersion();
    // On a fresh install, check the local cache first without blocking up to
    // 25s on a remote fetch; if there is no cached copy yet, hydrate from the
    // bundled floor immediately and refresh from R2 in the background.
    String? cached;
    Map<String, dynamic>? remoteData;
    if (loaded == 0) {
      cached = await _remote?.readCached('catalog');
      if (cached == null) {
        final bundledRaw = await _loadBundledCatalog();
        if (bundledRaw != null) {
          try {
            final bundledData = await compute(_decode, bundledRaw);
            await _applyCatalog(bundledData);
            _remoteRefreshDue = true;
            return CatalogLoadResult.loaded;
          } catch (e) {
            Log.w(
              'catalog',
              'failed to hydrate bundled catalog on fresh install',
              e,
            );
          }
        }
      }
    } else {
      // Try R2 first (ETag-gated — free if catalog hasn't changed).
      remoteData = await _fetchRemote();
    }

    Map<String, dynamic> data;
    if (remoteData != null) {
      data = remoteData;
    } else {
      // Unchanged (304) or offline, and the cached copy is what's loaded: done,
      // without reading and decoding a multi-MB file on every launch. A
      // migration that forces a re-hydrate resets the loaded version to 0, so
      // it still reloads.
      if (loaded != 0) {
        final cachedVersion = await _remote?.cachedDataVersion('catalog');
        if (cachedVersion != null &&
            cachedVersion != 0 &&
            cachedVersion == loaded) {
          return CatalogLoadResult.upToDate;
        }
        cached = await _remote?.readCached('catalog');
      }
      // Fall back to the local R2 cache (written on a previous launch), then the
      // bundled asset — the offline floor shipped with the app, so a first launch
      // with no network still gets a working rewards engine instead of empty tables.
      final raw = cached ?? await _loadBundledCatalog();
      if (raw == null) {
        Log.w(
          'catalog',
          'no catalog data — R2 unreachable, no local cache, no bundled asset',
        );
        // ignore: unawaited_futures
        FirebaseCrashlytics.instance.recordError(
          StateError(
            'catalog unavailable: R2 unreachable, no cache, no bundle',
          ),
          StackTrace.current,
          reason: 'catalog_load_failed',
          fatal: false,
        );
        return CatalogLoadResult.error;
      }
      try {
        data = await compute(_decode, raw);
      } catch (e, st) {
        Log.e('catalog', 'failed to parse catalog (cache/bundle)', e, st);
        // ignore: unawaited_futures
        FirebaseCrashlytics.instance.recordError(
          e,
          st,
          reason: 'catalog_load_failed',
          fatal: false,
        );
        // An unreadable cache is dropped with its ETag, so the next fetch
        // downloads the catalog again instead of a 304 keeping it.
        if (cached != null) await _remote?.clearCached('catalog');
        // A fresh install has no catalog yet, so an unreadable cache must not
        // leave it empty: fall back to the bundled floor. With a catalog
        // already loaded, keep it rather than replace it with an older bundle.
        final bundled = loaded == 0 && cached != null
            ? await _loadBundledCatalog()
            : null;
        if (bundled == null) return CatalogLoadResult.error;
        // Not the cache's contents, so its version must not be recorded below.
        cached = null;
        try {
          data = await compute(_decode, bundled);
        } catch (e) {
          Log.w('catalog', 'failed to fall back to bundled catalog', e);
          return CatalogLoadResult.error;
        }
      }
    }

    final schemaVersion = (data['schemaVersion'] as num?)?.toInt() ?? 1;
    if (schemaVersion > supportedSchemaVersion) {
      Log.w(
        'catalog',
        'bundled schemaVersion=$schemaVersion exceeds supported '
            '$supportedSchemaVersion — app update required; leaving DB as-is',
      );
      if (loaded == 0) {
        final fallbackRaw = await _loadBundledCatalog();
        if (fallbackRaw != null) {
          try {
            final fallbackData = await compute(_decode, fallbackRaw);
            final fallbackSchema =
                (fallbackData['schemaVersion'] as num?)?.toInt() ?? 1;
            if (fallbackSchema <= supportedSchemaVersion) {
              await _applyCatalog(fallbackData);
            }
          } catch (e) {
            Log.w('catalog', 'failed to fall back to bundled catalog', e);
          }
        }
      }
      return CatalogLoadResult.needsAppUpdate;
    }

    final dataVersion = (data['dataVersion'] as num?)?.toInt() ?? 0;
    // A cache written before versions were stored: record it, so the next
    // launch can skip it.
    if (cached != null) {
      await _remote?.saveCachedDataVersion('catalog', dataVersion);
    }
    if (loaded == dataVersion && dataVersion != 0) {
      return CatalogLoadResult.upToDate;
    }

    await _applyCatalog(data);
    _remoteRefreshDue = loaded == 0;
    return CatalogLoadResult.loaded;
  }

  /// Fetches the R2 catalog and applies it when it differs from what's
  /// loaded. Returns true when it applied one. Never throws: it runs
  /// unawaited, where a throw would be reported as a fatal crash.
  Future<bool> refreshFromRemote() async {
    try {
      final remoteData = await _fetchRemote();
      if (remoteData == null) return false;
      final schemaVersion = (remoteData['schemaVersion'] as num?)?.toInt() ?? 1;
      if (schemaVersion > supportedSchemaVersion) return false;
      final dataVersion = (remoteData['dataVersion'] as num?)?.toInt() ?? 0;
      final loaded = await _catalog.loadedDataVersion();
      if (loaded == dataVersion && dataVersion != 0) return false;
      await _applyCatalog(remoteData);
      return true;
    } catch (e, st) {
      Log.w('catalog', 'background catalog refresh failed', e);
      // ignore: unawaited_futures
      FirebaseCrashlytics.instance.recordError(
        e,
        st,
        reason: 'catalog_refresh_failed',
        fatal: false,
      );
      return false;
    }
  }

  Future<void> _applyCatalog(Map<String, dynamic> data) async {
    final dataVersion = (data['dataVersion'] as num?)?.toInt() ?? 0;
    await _catalog.replaceCatalog(
      pointSystems: _project(data['point_systems'], pointSystemCols),
      cardProducts: _markUnknownFxFee(
        _project(data['card_products'], cardProductCols),
      ),
      rewardRules: _jsonEncodeColumn(
        _project(data['reward_rules'], rewardRuleCols),
        'excluded_categories',
      ),
      exclusions: _project(data['reward_rule_exclusions'], exclusionCols),
      productPerks: _project(data['product_perks'], productPerkCols),
      bonusSelectionGroups: _bonusSelectionGroups(data['bonus_selections']),
    );
    await _catalog.setLoadedDataVersion(dataVersion);

    final counts = await _catalog.catalogCounts();
    Log.i('catalog', 'hydrated catalog dataVersion=$dataVersion $counts');
  }

  /// Projects each JSON object down to exactly the table's columns, so a
  /// stray key in the build artifact can never reach `INSERT` (which would
  /// throw "no column named …").
  ///
  /// Null/missing values are *omitted* from the row map rather than emitted as
  /// explicit `NULL`. SQLite only applies a column `DEFAULT` when the column is
  /// absent from the INSERT — an explicit `NULL` into a `NOT NULL DEFAULT x`
  /// column (e.g. `card_products.foreign_tx_fee_pct`) fails the constraint and
  /// rolls back the whole import. Omitting lets the default apply; nullable
  /// columns still resolve to NULL.
  static List<Map<String, Object?>> _project(
    Object? rows,
    List<String> columns,
  ) {
    if (rows is! List) return const [];
    return [
      for (final r in rows)
        if (r is Map)
          {
            for (final c in columns)
              if (r[c] != null) c: r[c] as Object?,
          },
    ];
  }

  /// Rewrites a missing `foreign_tx_fee_pct` to the negative "unknown" sentinel.
  ///
  /// [_project] drops nulls so column DEFAULTs apply, which is right for every
  /// other column and wrong for this one: the default is `0.0`, so a fee the
  /// crawl never captured became indistinguishable from a card that genuinely
  /// charges nothing. Half the catalog then claimed a no-FX-fee benefit without
  /// evidence, silently, because the fee is never displayed.
  ///
  /// A sentinel rather than a nullable column because `card_products` is
  /// `NOT NULL DEFAULT 0.0` with two FK dependents — dropping NOT NULL means a
  /// table rebuild, and no real fee is ever negative.
  static List<Map<String, Object?>> _markUnknownFxFee(
    List<Map<String, Object?>> rows,
  ) => [
    for (final r in rows)
      if (r.containsKey('foreign_tx_fee_pct'))
        r
      else
        {...r, 'foreign_tx_fee_pct': -1.0},
  ];

  /// Projects the bundle's `bonus_selections` array onto
  /// `bonus_selection_groups` rows. Hand-written rather than run through
  /// [_project] for one reason: the group's key is `id` in the JSON and
  /// `group_id` in the table (`id` alone is too generic for a column that
  /// joins against `reward_rules.selection_group`).
  ///
  /// A row missing either identity column is dropped rather than inserted:
  /// the whole import is one transaction, so a NOT NULL violation would take
  /// the entire catalog down with it. A catalog with no `bonus_selections` at
  /// all — every bundle published before N17, including the offline floor in
  /// the APK — yields an empty list.
  static List<Map<String, Object?>> _bonusSelectionGroups(Object? rows) {
    if (rows is! List) return const [];
    return [
      for (final r in rows)
        if (r is Map && r['id'] != null && r['card_product_id'] != null)
          {
            'group_id': r['id'] as Object?,
            'card_product_id': r['card_product_id'] as Object?,
            if (r['choose'] != null) 'choose': r['choose'] as Object?,
            if (r['mode'] != null) 'mode': r['mode'] as Object?,
            if (r['period'] != null) 'period': r['period'] as Object?,
          },
    ];
  }

  /// sqflite can't bind a List, so JSON-encode a list-valued column to a TEXT
  /// string before insert (decoded back in `CatalogRepository._rule`). No-op for
  /// rows where the column is absent or already a scalar.
  static List<Map<String, Object?>> _jsonEncodeColumn(
    List<Map<String, Object?>> rows,
    String column,
  ) {
    for (final r in rows) {
      if (r[column] is List) r[column] = jsonEncode(r[column]);
    }
    return rows;
  }

  @visibleForTesting
  static const pointSystemCols = [
    'point_system_id',
    'display_name',
    'baseline_cent_value',
    'valuation_source',
    'valuation_updated_at',
    'currency',
    'unit',
  ];
  @visibleForTesting
  static const cardProductCols = [
    'card_product_id',
    'issuer',
    'display_name',
    'network',
    'annual_fee_usd',
    'foreign_tx_fee_pct',
    'image_url',
    'catalog_version',
    'retired_at',
    'country',
    'currency',
    'version_note',
  ];
  @visibleForTesting
  static const rewardRuleCols = [
    'rule_id',
    'card_product_id',
    'kind',
    'category',
    'brand',
    'rate',
    'point_system_id',
    'valid_from',
    'valid_to',
    'rotation_year',
    'rotation_quarter',
    'requires_activation',
    'cap_spend_amount_usd',
    'cap_period',
    'cap_group',
    'notes',
    'earn_constraint',
    'excluded_categories',
    'selection_group',
  ];
  @visibleForTesting
  static const exclusionCols = ['rule_id', 'brand'];

  /// Loads the bundled offline-floor catalog, or null if absent/unreadable (e.g.
  /// in a test harness that doesn't ship the asset).
  Future<String?> _loadBundledCatalog() async {
    try {
      return await rootBundle.loadString(_bundledCatalogAsset);
    } catch (e) {
      Log.w('catalog', 'bundled catalog asset unavailable', e);
      return null;
    }
  }

  Future<Map<String, dynamic>?> _fetchRemote() async {
    if (_remote == null) return null;
    try {
      final raw = await _remote.fetchIfUpdated(
        'catalog',
        RemoteAssetService.catalogUrl(),
      );
      if (raw == null) return null;
      return await compute(_decode, raw);
    } catch (e) {
      Log.w('catalog', 'R2 fetch failed; falling back to bundle', e);
      return null;
    }
  }

  static Map<String, dynamic> _decode(String raw) =>
      jsonDecode(raw) as Map<String, dynamic>;

  @visibleForTesting
  static const productPerkCols = [
    'card_product_id',
    'perk_id',
    'kind',
    'title',
    'description',
    'frequency',
    'value_estimate',
    'calendar_max_year_amount',
    'how_to_earn',
    'image_uri',
    'redemption_url',
  ];
}
