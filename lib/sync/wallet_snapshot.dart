import 'dart:convert';

import 'package:crypto/crypto.dart';
import 'package:sqflite/sqflite.dart';

import '../api/database_helper.dart';
import '../api/settings_repository.dart';

/// The portable half of a wallet: what a user would expect to find waiting on
/// a new phone.
///
/// The wallet's tables and the bank offers, and deliberately nothing else. **Transactions are not here and
/// must never be** — moving spend history server-side would contradict the
/// on-device privacy position the app is built and marketed on, and turn a
/// recommendation app into a financial data processor. Nor are
/// `bank_connections`: a bank link is bound to aggregator credentials that
/// cannot follow a device, so a restored phone re-links rather than pretending
/// the connection came along.
///
/// What is here is the wallet as the user thinks of it — which cards they
/// carry, what they renamed and tuned, which catalog product each maps to, and
/// their preferences.
class WalletSnapshot {
  const WalletSnapshot({
    required this.schemaVersion,
    required this.capturedAt,
    required this.cards,
    required this.cardOverrides,
    required this.cardLinks,
    required this.settings,
    this.mutedMerchants = const [],
    this.hasMutedMerchants = true,
    this.offers,
  });

  /// Bumped when the shape changes incompatibly. The service stores it
  /// alongside the payload so a newer app can recognise an older backup
  /// instead of misreading it, and an older app refuses to restore a newer
  /// one (`RestoreOutcome.needsAppUpdate`).
  static const int currentSchemaVersion = 1;

  final int schemaVersion;
  final DateTime capturedAt;
  final List<Map<String, Object?>> cards;
  final List<Map<String, Object?>> cardOverrides;
  final List<Map<String, Object?>> cardLinks;
  final Map<String, String> settings;

  /// Stores the user silenced for arrival alerts.
  ///
  /// The odd one out: `muted_merchants` has no `user_id`, because the native
  /// geofence receivers read it with no user context. It is carried anyway —
  /// from the user's side it is a preference sitting in Profile next to ones
  /// that already travel, and a new phone that starts alerting for every store
  /// they had silenced reads as a bug, not as a scoping decision.
  final List<Map<String, Object?>> mutedMerchants;

  /// False for a backup written before muted stores were carried: it says
  /// nothing about mutes, so restoring it leaves this phone's list alone
  /// rather than wiping it.
  final bool hasMutedMerchants;

  /// Bank offers by table ([WalletBackupRepository.offerColumns]), for the
  /// banks this phone connected or disconnected. Null for a backup written
  /// before offers were carried, which leaves this phone's alone.
  final Map<String, List<Map<String, Object?>>>? offers;

  Set<Object?> get _offerBanks => {
    for (final c in offers?['offer_connections'] ?? const [])
      c['connection_id'],
  };

  /// This snapshot with [stored]'s offers for every bank this phone knows
  /// nothing about. Two phones share one backup, and the one that never
  /// connected a bank must not erase the other's offers. A disconnected bank
  /// is known here, so disconnecting does reach the backup.
  WalletSnapshot keepingOffersOf(WalletSnapshot? stored) {
    final theirs = stored?.offers;
    if (theirs == null) return this;
    final known = _offerBanks;
    return WalletSnapshot(
      schemaVersion: schemaVersion,
      capturedAt: capturedAt,
      cards: cards,
      cardOverrides: cardOverrides,
      cardLinks: cardLinks,
      settings: settings,
      mutedMerchants: mutedMerchants,
      hasMutedMerchants: hasMutedMerchants,
      offers: {
        for (final table in WalletBackupRepository.offerColumns.keys)
          table: [
            ...?offers?[table],
            for (final row in theirs[table] ?? const <Map<String, Object?>>[])
              if (!known.contains(row['connection_id'])) row,
          ],
      },
    );
  }

  /// Nothing worth restoring. Used to decide that a pulled backup should not
  /// overwrite a populated device with emptiness.
  bool get isEmpty =>
      cards.isEmpty &&
      cardOverrides.isEmpty &&
      cardLinks.isEmpty &&
      settings.isEmpty &&
      mutedMerchants.isEmpty &&
      _offerBanks.isEmpty;

  /// Identifies the content, ignoring [capturedAt]: two captures of an
  /// unchanged wallet match, so automatic backup can skip the upload, and a
  /// pulled backup matching what this phone last uploaded was not touched by
  /// another phone since. Map keys are sorted, so a round trip through the
  /// service doesn't change it.
  String get fingerprint {
    Object? canonical(Object? v) => switch (v) {
      Map() => {
        for (final k in v.keys.map((k) => k.toString()).toList()..sort())
          k: canonical(v[k]),
      },
      List() => v.map(canonical).toList(),
      _ => v,
    };
    final json = toJson()..remove('capturedAt');
    return sha256.convert(utf8.encode(jsonEncode(canonical(json)))).toString();
  }

  Map<String, Object?> toJson() => {
    'schemaVersion': schemaVersion,
    'capturedAt': capturedAt.toUtc().toIso8601String(),
    'cards': cards,
    'cardOverrides': cardOverrides,
    'cardLinks': cardLinks,
    'settings': settings,
    'mutedMerchants': mutedMerchants,
    'bankOffers': ?offers,
  };

  factory WalletSnapshot.fromJson(Map<String, Object?> json) {
    List<Map<String, Object?>> maps(Object? list) => (list as List? ?? [])
        .whereType<Map>()
        .map((r) => r.map((k, v) => MapEntry(k.toString(), v)))
        .toList();
    List<Map<String, Object?>> rows(String key) => maps(json[key]);
    final offers = json['bankOffers'];

    return WalletSnapshot(
      schemaVersion: (json['schemaVersion'] as num?)?.toInt() ?? 0,
      capturedAt:
          DateTime.tryParse(json['capturedAt'] as String? ?? '')?.toUtc() ??
          DateTime.fromMillisecondsSinceEpoch(0, isUtc: true),
      cards: rows('cards'),
      cardOverrides: rows('cardOverrides'),
      cardLinks: rows('cardLinks'),
      // Absent in backups written before muted stores were carried. Additive,
      // which is why schemaVersion does not move; see [hasMutedMerchants].
      mutedMerchants: rows('mutedMerchants'),
      hasMutedMerchants: json.containsKey('mutedMerchants'),
      offers: offers is! Map
          ? null
          : {
              for (final table in WalletBackupRepository.offerColumns.keys)
                table: maps(offers[table]),
            },
      settings: ((json['settings'] as Map?) ?? {}).map(
        (k, v) => MapEntry(k.toString(), v?.toString() ?? ''),
      ),
    );
  }
}

/// Reads and writes [WalletSnapshot]s against the local database.
class WalletBackupRepository {
  WalletBackupRepository([DatabaseHelper? helper])
    : _dbHelper = helper ?? DatabaseHelper();

  final DatabaseHelper _dbHelper;

  /// `user_id` is stripped on capture and re-stamped on apply, so a snapshot
  /// is not welded to the id it was taken under.
  static const _ownerColumn = 'user_id';

  /// Explicit per-table column allowlists. Only the columns that belong to a
  /// portable manual wallet backup travel — internal/bank-sync/bookkeeping
  /// columns (`account_slug`, `sub_type`, `originated_manual`, `created_at`,
  /// `updated_at`, `linked_at`) are never exported or written on restore.
  static const List<String> cardColumns = [
    'id',
    'source',
    'provider',
    'name',
    'last_four',
    'network',
    'image_url',
    'institution_id',
    'institution_logo',
    'account_type',
  ];

  static const List<String> cardOverrideColumns = [
    'card_id',
    'manual_credit_limit',
    'custom_name',
    'product_identification',
    'identification_source',
    'due_day',
    'reminder_enabled',
    'reminder_lead_days',
  ];

  static const List<String> cardLinkColumns = [
    'card_id',
    'card_product_id',
    'source',
    'confidence',
  ];

  static const List<String> mutedMerchantColumns = [
    'merchant_id',
    'name',
    'muted_at',
  ];

  /// Not here on purpose: `profile` (this phone's bank sign-in), `terms`
  /// (long, and read again at the next sync), and `uses_count`,
  /// `last_used_on` and `last_used_amount`, which are spending history.
  static const Map<String, List<String>> offerColumns = {
    'offer_connections': [
      'connection_id',
      'connected_at',
      'disconnected_at',
      'last_synced_at',
      'last_outcome',
      'added_count',
      'total_count',
    ],
    'offer_bank_cards': [
      'connection_id',
      'bank_card_id',
      'label',
      'last_four',
      'card_id',
      'matched_by',
    ],
    'bank_offers': [
      'connection_id',
      'offer_id',
      'store',
      'category',
      'reward_kind',
      'reward_value',
      'max_back',
      'min_spend',
      'max_uses',
      'starts_at',
      'ends_at',
      'ends_on',
      'channel',
      'subscription',
    ],
    'bank_offer_status': [
      'connection_id',
      'offer_id',
      'bank_card_id',
      'state',
      'used_by_user',
    ],
  };

  /// Whether there is anything on this device worth protecting.
  ///
  /// Drives the one automatic decision this feature makes: a backup is pulled
  /// down on launch only onto an empty wallet. Any other combination is left
  /// to the user, because overwriting cards they can see is not a choice code
  /// should make for them.
  Future<bool> isWalletEmpty(String userId) async {
    final db = await _dbHelper.database;
    final rows = await db.rawQuery(
      'SELECT COUNT(*) AS n FROM cards WHERE user_id = ?',
      [userId],
    );
    return (rows.single['n'] as int) == 0;
  }

  /// Card ids on this device, for deciding whether an upload would lose
  /// anything. Cheaper than a full [capture] when only the ids matter.
  Future<Set<String>> localCardIds(String userId) async {
    final db = await _dbHelper.database;
    final rows = await db.query(
      'cards',
      columns: ['id'],
      where: '$_ownerColumn = ?',
      whereArgs: [userId],
    );
    return rows.map((r) => r['id'] as String).toSet();
  }

  Future<WalletSnapshot> capture(String userId) async {
    final db = await _dbHelper.database;

    Future<List<Map<String, Object?>>> table(
      String name,
      List<String> columns,
    ) async {
      final rows = await db.query(
        name,
        columns: columns,
        where: '$_ownerColumn = ?',
        whereArgs: [userId],
      );
      return rows.map((r) => {...r}).toList(growable: false);
    }

    final settingRows = await db.query(
      'settings',
      columns: ['key', 'value'],
      where: '$_ownerColumn = ?',
      whereArgs: [userId],
    );

    // No `user_id` to filter on — the table is device-global by design, so the
    // whole thing is the user's mute list.
    final muted = await db.query(
      'muted_merchants',
      columns: mutedMerchantColumns,
    );

    final offers = {
      for (final MapEntry(:key, :value) in offerColumns.entries)
        key: await table(key, value),
    };
    // Only banks with something to say: a sign-in that never got as far as a
    // full read is this phone's own business.
    final banks = {
      for (final c in offers['offer_connections']!)
        if (c['connected_at'] != null || c['disconnected_at'] != null)
          c['connection_id'],
    };

    return WalletSnapshot(
      schemaVersion: WalletSnapshot.currentSchemaVersion,
      capturedAt: DateTime.now().toUtc(),
      cards: await table('cards', cardColumns),
      cardOverrides: await table('card_overrides', cardOverrideColumns),
      cardLinks: await table('card_links', cardLinkColumns),
      mutedMerchants: muted.map((r) => {...r}).toList(growable: false),
      offers: {
        for (final MapEntry(:key, :value) in offers.entries)
          key: [
            for (final row in value)
              if (banks.contains(row['connection_id'])) row,
          ],
      },
      settings: {
        for (final row in settingRows)
          if (SettingsRepository.syncableSettingsKeys.contains(row['key']))
            row['key'] as String: (row['value'] as String?) ?? '',
      },
    );
  }

  /// Replaces this user's wallet with [snapshot], in one transaction.
  ///
  /// Destructive by design — it is the "restore" half of a restore, and every
  /// caller either found the wallet empty or asked the user first.
  ///
  /// Transactions are left alone. They have no foreign key to `cards`
  /// (deleting a bank link deliberately preserves spend history), so replacing
  /// the card rows cannot cascade into them.
  Future<void> apply(WalletSnapshot snapshot, {required String userId}) async {
    final db = await _dbHelper.database;

    // Intersect the allowlist with the columns the *local* schema actually has.
    // A backup written by a newer build can carry a column this one has never
    // heard of, and an unfiltered insert would throw on it — so drift degrades
    // to a dropped field rather than a failed restore.
    Future<Set<String>> columnsOf(String table, List<String> allowed) async {
      final info = await db.rawQuery('PRAGMA table_info($table)');
      final present = info.map((c) => c['name'] as String).toSet();
      return allowed.where(present.contains).toSet();
    }

    final cardCols = await columnsOf('cards', cardColumns);
    final overrideCols = await columnsOf('card_overrides', cardOverrideColumns);
    final linkCols = await columnsOf('card_links', cardLinkColumns);
    final mutedCols = await columnsOf('muted_merchants', mutedMerchantColumns);
    final offerCols = {
      for (final MapEntry(:key, :value) in offerColumns.entries)
        key: await columnsOf(key, value),
    };

    // Restore can finish after an account was removed in another isolate.
    // In particular it must never replace the next guest's global mute list.
    await _dbHelper.writeAs(userId, (txn) async {
      for (final table in ['cards', 'card_overrides', 'card_links']) {
        await txn.delete(
          table,
          where: '$_ownerColumn = ?',
          whereArgs: [userId],
        );
      }

      // `scoped` false for the one table with no `user_id` to stamp.
      Future<void> insertAll(
        String table,
        List<Map<String, Object?>> rows,
        Set<String> allowed, {
        bool scoped = true,
      }) async {
        for (final row in rows) {
          final clean = <String, Object?>{if (scoped) _ownerColumn: userId};
          for (final entry in row.entries) {
            if (entry.key == _ownerColumn) continue;
            if (!allowed.contains(entry.key)) continue;
            clean[entry.key] = entry.value;
          }
          if (clean.isEmpty) continue;
          await txn.insert(
            table,
            clean,
            conflictAlgorithm: ConflictAlgorithm.replace,
          );
        }
      }

      await insertAll('cards', snapshot.cards, cardCols);
      await insertAll('card_overrides', snapshot.cardOverrides, overrideCols);
      await insertAll('card_links', snapshot.cardLinks, linkCols);

      // Device-global, so the delete is unfiltered — there is no user whose
      // mutes these are, only this device's. Replaced wholesale like the rest,
      // unless the backup predates mutes and so carries no list at all.
      if (snapshot.hasMutedMerchants) {
        await txn.delete('muted_merchants');
        await insertAll(
          'muted_merchants',
          snapshot.mutedMerchants,
          mutedCols,
          scoped: false,
        );
      }

      if (snapshot.offers case final offers?) {
        final profiles = await txn.query(
          'offer_connections',
          columns: ['connection_id', 'profile'],
          where: '$_ownerColumn = ? AND profile IS NOT NULL',
          whereArgs: [userId],
        );
        for (final MapEntry(key: table, value: columns) in offerCols.entries) {
          await txn.delete(
            table,
            where: '$_ownerColumn = ?',
            whereArgs: [userId],
          );
          await insertAll(table, offers[table] ?? const [], columns);
        }
        // Earlier lists of what was just replaced.
        await txn.delete(
          'offer_copies',
          where: '$_ownerColumn = ?',
          whereArgs: [userId],
        );
        // This phone may already be signed in to a bank: that is not in the
        // backup, and losing the name would leave the sign-in behind.
        // Not for a bank that the backup says was disconnected.
        for (final p in profiles) {
          await txn.insert('offer_connections', {
            ...p,
            _ownerColumn: userId,
          }, conflictAlgorithm: ConflictAlgorithm.ignore);
          await txn.update(
            'offer_connections',
            {'profile': p['profile']},
            where:
                '$_ownerColumn = ? AND connection_id = ? '
                'AND disconnected_at IS NULL',
            whereArgs: [userId, p['connection_id']],
          );
        }
      }

      // Filtered again on the way in. The payload arrives over the network,
      // so it is untrusted input: without this, a stale or tampered backup
      // could set `permissions_asked` or `onboarding_seen` — device-local
      // facts a backup has no business asserting.
      for (final entry in snapshot.settings.entries) {
        if (!SettingsRepository.syncableSettingsKeys.contains(entry.key)) {
          continue;
        }
        await txn.insert('settings', {
          _ownerColumn: userId,
          'key': entry.key,
          'value': entry.value,
        }, conflictAlgorithm: ConflictAlgorithm.replace);
      }
    });
  }
}
