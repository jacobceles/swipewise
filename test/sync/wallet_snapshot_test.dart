import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/settings_repository.dart';
import 'package:swipewise/sync/wallet_snapshot.dart';

/// Pins what a wallet backup carries — and, more importantly, what it refuses
/// to carry in either direction.
///
/// A backup is the one feature that both leaves the device and overwrites it,
/// so the interesting assertions are the negative ones: transactions never
/// leave, device-local settings never travel, and a payload arriving off the
/// network cannot assert facts about this device.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  const userId = 'uid-owner';

  setUp(() async {
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      ),
    );
    final db = await DatabaseHelper().database;
    await db.insert('users', {'id': userId, 'identifier': 'Owner'});
  });

  tearDown(() async {
    final db = await DatabaseHelper().database;
    await db.close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  Future<void> seedCard(String id, {String name = 'Sapphire'}) async {
    final db = await DatabaseHelper().database;
    await db.insert('cards', {
      'id': id,
      'user_id': userId,
      'source': 'manual',
      'name': name,
    });
  }

  test('capture takes the wallet but never the transactions', () async {
    final db = await DatabaseHelper().database;
    await seedCard('card-1');
    await db.insert('transactions', {
      'id': 'txn-1',
      'user_id': userId,
      'card_id': 'card-1',
      'amount': 42.0,
      'name': 'COFFEE',
      'posted_at': '2026-01-01T00:00:00Z',
    });

    final snapshot = await WalletBackupRepository().capture(userId);

    expect(snapshot.cards, hasLength(1));
    expect(
      jsonEncode(snapshot.toJson()),
      isNot(contains('txn-1')),
      reason:
          'transactions must never leave the device — moving spend history '
          'server-side is the thing the privacy position rules out',
    );
  });

  test('capture strips user_id so a backup is not welded to one id', () async {
    await seedCard('card-1');
    final snapshot = await WalletBackupRepository().capture(userId);
    expect(snapshot.cards.single.containsKey('user_id'), isFalse);
  });

  test(
    'a payload cannot write rows into its claimed foreign user_id',
    () async {
      final db = await DatabaseHelper().database;
      await db.insert('users', {'id': 'foreign', 'identifier': 'Other'});
      await db.insert('cards', {
        'id': 'other-card',
        'user_id': 'foreign',
        'source': 'manual',
        'name': 'Untouched',
      });
      final before = await db.query(
        'cards',
        where: 'user_id = ?',
        whereArgs: ['foreign'],
      );
      final snapshot = WalletSnapshot.fromJson({
        'schemaVersion': 1,
        'cards': [
          {
            'id': 'same',
            'user_id': 'foreign',
            'source': 'manual',
            'name': 'Incoming',
          },
        ],
        'cardOverrides': [
          {'user_id': 'foreign', 'card_id': 'same', 'custom_name': 'Incoming'},
        ],
        'cardLinks': [
          {
            'user_id': 'foreign',
            'card_id': 'same',
            'card_product_id': 'p',
            'source': 'manual',
          },
        ],
        'settings': {'default_screen': 'cards'},
      });
      await WalletBackupRepository().apply(snapshot, userId: userId);
      expect(
        await db.query('cards', where: 'user_id = ?', whereArgs: ['foreign']),
        before,
      );
      for (final table in [
        'cards',
        'card_links',
        'card_overrides',
        'settings',
      ]) {
        expect(
          await db.query(table, where: 'user_id = ?', whereArgs: [userId]),
          hasLength(1),
          reason: table,
        );
      }
      for (final table in ['card_links', 'card_overrides', 'settings']) {
        expect(
          await db.query(table, where: 'user_id = ?', whereArgs: ['foreign']),
          isEmpty,
          reason: table,
        );
      }
    },
  );

  test('capture carries only allowlisted settings', () async {
    final db = await DatabaseHelper().database;
    for (final entry in {
      'default_screen': 'cards', // syncable — a real preference
      'diagnostics_sharing': 'off', // syncable — the explicit choice
      'permissions_asked': 'true', // device-local
      'onboarding_seen': 'true', // device-local
      'backup_enabled': 'true', // must never travel
      'popular_banks_cache': '[]', // a cache
    }.entries) {
      await db.insert('settings', {
        'user_id': userId,
        'key': entry.key,
        'value': entry.value,
      });
    }

    final snapshot = await WalletBackupRepository().capture(userId);

    expect(snapshot.settings, {
      'default_screen': 'cards',
      'diagnostics_sharing': 'off',
    });
    expect(
      snapshot.settings.keys,
      everyElement(isIn(SettingsRepository.syncableSettingsKeys)),
    );
  });

  test('apply restores the wallet under the local user id', () async {
    final repo = WalletBackupRepository();
    await seedCard('card-1', name: 'Sapphire');
    final db = await DatabaseHelper().database;
    await db.insert('card_overrides', {
      'card_id': 'card-1',
      'user_id': userId,
      'custom_name': 'Travel card',
    });
    await db.insert('card_links', {
      'user_id': userId,
      'card_id': 'card-1',
      'card_product_id': 'chase-sapphire',
      'source': 'manual',
    });

    // Round-trip through JSON, the way the service would hand it back.
    final snapshot = WalletSnapshot.fromJson(
      jsonDecode(jsonEncode((await repo.capture(userId)).toJson()))
          as Map<String, Object?>,
    );

    // A fresh device: same account, nothing local.
    for (final t in ['cards', 'card_overrides', 'card_links']) {
      await db.delete(t);
    }
    expect(await repo.isWalletEmpty(userId), isTrue);

    await repo.apply(snapshot, userId: userId);

    final cards = await db.query('cards');
    expect(cards.single['name'], 'Sapphire');
    expect(cards.single['user_id'], userId);
    expect(
      (await db.query('card_overrides')).single['custom_name'],
      'Travel card',
    );
    expect(
      (await db.query('card_links')).single['card_product_id'],
      'chase-sapphire',
    );
  });

  test(
    'the explicit diagnostics choice round-trips through a backup',
    () async {
      final repo = WalletBackupRepository();
      final settings = SettingsRepository(DataRepository());
      await settings.setDiagnosticsSharing(userId, false);
      final snapshot = WalletSnapshot.fromJson(
        jsonDecode(jsonEncode((await repo.capture(userId)).toJson()))
            as Map<String, Object?>,
      );
      final db = await DatabaseHelper().database;
      await db.delete('settings');
      expect(await settings.getDiagnosticsSharing(userId), isNull);

      await repo.apply(snapshot, userId: userId);

      expect(await settings.getDiagnosticsSharing(userId), isFalse);
    },
  );

  test('apply refuses settings a backup has no business asserting', () async {
    final repo = WalletBackupRepository();
    final snapshot = WalletSnapshot(
      schemaVersion: WalletSnapshot.currentSchemaVersion,
      capturedAt: DateTime.utc(2026),
      cards: const [],
      cardOverrides: const [],
      cardLinks: const [],
      // The payload comes off the network, so treat it as hostile: a stale or
      // tampered backup must not be able to claim this device has already
      // asked for permissions or finished onboarding.
      settings: const {
        'default_screen': 'cards',
        'permissions_asked': 'true',
        'onboarding_seen': 'true',
        'backup_enabled': 'true',
      },
    );

    await repo.apply(snapshot, userId: userId);

    final db = await DatabaseHelper().database;
    final stored = {
      for (final row in await db.query('settings'))
        row['key'] as String: row['value'],
    };
    expect(stored, {'default_screen': 'cards'});
  });

  test(
    'a backup from a build with custom dwell waits still restores',
    () async {
      // Older builds synced `nearby_dwell_by_category`. The key is gone; its
      // value is skipped and everything else lands.
      final snapshot = WalletSnapshot(
        schemaVersion: WalletSnapshot.currentSchemaVersion,
        capturedAt: DateTime.utc(2026),
        cards: const [],
        cardOverrides: const [],
        cardLinks: const [],
        settings: const {
          'default_screen': 'cards',
          'nearby_dwell_by_category': '{"Dining":60,"Gas":10}',
        },
      );

      await WalletBackupRepository().apply(snapshot, userId: userId);

      final db = await DatabaseHelper().database;
      final stored = {
        for (final row in await db.query('settings'))
          row['key'] as String: row['value'],
      };
      expect(stored, {'default_screen': 'cards'});
    },
  );

  test('apply drops columns this build has never heard of', () async {
    final repo = WalletBackupRepository();
    final snapshot = WalletSnapshot(
      schemaVersion: WalletSnapshot.currentSchemaVersion,
      capturedAt: DateTime.utc(2026),
      cards: const [
        {
          'id': 'card-1',
          'source': 'manual',
          'name': 'Sapphire',
          // Written by a newer build; unfiltered this would throw and take the
          // whole restore down with it.
          'a_column_from_the_future': 'boom',
        },
      ],
      cardOverrides: const [],
      cardLinks: const [],
      settings: const {},
    );

    await repo.apply(snapshot, userId: userId);

    final db = await DatabaseHelper().database;
    expect((await db.query('cards')).single['name'], 'Sapphire');
  });

  test('apply leaves transactions alone', () async {
    final db = await DatabaseHelper().database;
    await seedCard('card-1');
    await db.insert('transactions', {
      'id': 'txn-1',
      'user_id': userId,
      'card_id': 'card-1',
      'amount': 42.0,
      'name': 'COFFEE',
      'posted_at': '2026-01-01T00:00:00Z',
    });

    await WalletBackupRepository().apply(
      WalletSnapshot(
        schemaVersion: WalletSnapshot.currentSchemaVersion,
        capturedAt: DateTime.utc(2026),
        cards: const [
          {'id': 'card-2', 'source': 'manual', 'name': 'Freedom'},
        ],
        cardOverrides: const [],
        cardLinks: const [],
        settings: const {},
      ),
      userId: userId,
    );

    expect(
      await db.query('transactions'),
      hasLength(1),
      reason:
          'replacing cards must not cascade into spend history — there is '
          'deliberately no foreign key from transactions to cards',
    );
  });

  // The one table in the snapshot with no `user_id`. It is device-global
  // because the native geofence receivers read it without a user context —
  // but from the user's side it is a preference in Profile, so it travels.
  test('muted stores survive a capture/restore round trip', () async {
    final repo = WalletBackupRepository();
    final db = await DatabaseHelper().database;
    await db.insert('muted_merchants', {
      'merchant_id': 'place-123',
      'name': 'Starbucks on Main',
      'muted_at': 1700000000,
    });

    final snapshot = WalletSnapshot.fromJson(
      jsonDecode(jsonEncode((await repo.capture(userId)).toJson()))
          as Map<String, Object?>,
    );
    expect(snapshot.mutedMerchants, hasLength(1));

    await db.delete('muted_merchants'); // a fresh device
    await repo.apply(snapshot, userId: userId);

    final restored = (await db.query('muted_merchants')).single;
    expect(restored['merchant_id'], 'place-123');
    expect(restored['name'], 'Starbucks on Main');
  });

  test(
    'restoring replaces this device mute list rather than merging',
    () async {
      final repo = WalletBackupRepository();
      final db = await DatabaseHelper().database;
      await db.insert('muted_merchants', {
        'merchant_id': 'stale-local',
        'name': 'Somewhere else',
        'muted_at': 1,
      });

      await repo.apply(
        WalletSnapshot(
          schemaVersion: WalletSnapshot.currentSchemaVersion,
          capturedAt: DateTime.utc(2026),
          cards: const [],
          cardOverrides: const [],
          cardLinks: const [],
          settings: const {},
          mutedMerchants: const [
            {'merchant_id': 'place-123', 'name': 'Starbucks', 'muted_at': 2},
          ],
        ),
        userId: userId,
      );

      final rows = await db.query('muted_merchants');
      expect(rows, hasLength(1));
      expect(rows.single['merchant_id'], 'place-123');
    },
  );

  test('a backup written before muted stores existed still restores, and '
      'leaves the mutes on this phone alone', () async {
    // Older payload: no `mutedMerchants` key at all. It says nothing about
    // mutes, so restoring it must neither throw nor wipe the local list.
    final db = await DatabaseHelper().database;
    await db.insert('muted_merchants', {
      'merchant_id': 'place-local',
      'name': 'Local',
      'muted_at': 1,
    });
    final snapshot = WalletSnapshot.fromJson({
      'schemaVersion': 1,
      'capturedAt': '2026-01-01T00:00:00.000Z',
      'cards': const [
        {'id': 'card-1', 'source': 'manual', 'name': 'Sapphire'},
      ],
      'cardOverrides': const [],
      'cardLinks': const [],
      'settings': const {},
    });

    await WalletBackupRepository().apply(snapshot, userId: userId);

    expect((await db.query('cards')).single['name'], 'Sapphire');
    expect(
      (await db.query('muted_merchants')).single['merchant_id'],
      'place-local',
    );
  });

  test('a backup with an empty mute list does clear local mutes', () async {
    final db = await DatabaseHelper().database;
    await db.insert('muted_merchants', {
      'merchant_id': 'place-local',
      'name': 'Local',
      'muted_at': 1,
    });
    final snapshot = WalletSnapshot.fromJson({
      'schemaVersion': 1,
      'capturedAt': '2026-01-01T00:00:00.000Z',
      'cards': const [],
      'cardOverrides': const [],
      'cardLinks': const [],
      'settings': const {},
      'mutedMerchants': const [],
    });
    await WalletBackupRepository().apply(snapshot, userId: userId);
    expect(await db.query('muted_merchants'), isEmpty);
  });

  test('isWalletEmpty is what gates automatic restore', () async {
    final repo = WalletBackupRepository();
    expect(await repo.isWalletEmpty(userId), isTrue);
    await seedCard('card-1');
    expect(await repo.isWalletEmpty(userId), isFalse);
  });

  test('capture exports only the documented allowlisted columns', () async {
    final db = await DatabaseHelper().database;
    await db.insert('cards', {
      'id': 'card-1',
      'user_id': userId,
      'source': 'manual',
      'provider': 'Chase',
      'name': 'Sapphire Preferred',
      'last_four': '4242',
      'account_slug': 'internal-slug',
      'institution_id': 'manual:chase',
      'network': 'Visa',
      'image_url': 'https://example.com/card.png',
      'institution_logo': 'https://example.com/logo.png',
      'account_type': 'Credit_Card',
      'sub_type': 'internal-subtype',
      'originated_manual': 1,
      'created_at': '2026-01-01T00:00:00Z',
    });
    await db.insert('card_overrides', {
      'card_id': 'card-1',
      'user_id': userId,
      'manual_credit_limit': 10000.0,
      'custom_name': 'Travel',
      'product_identification': 'chase-sapphire',
      'identification_source': 'user',
      'due_day': 15,
      'reminder_enabled': 1,
      'reminder_lead_days': 3,
      'updated_at': '2026-01-01T00:00:00Z',
    });
    await db.insert('card_links', {
      'user_id': userId,
      'card_id': 'card-1',
      'card_product_id': 'chase-sapphire',
      'source': 'manual',
      'confidence': 1.0,
      'linked_at': '2026-01-01T00:00:00Z',
    });
    await db.insert('muted_merchants', {
      'merchant_id': 'place-123',
      'name': 'Starbucks',
      'muted_at': 1700000000,
    });

    final snapshot = await WalletBackupRepository().capture(userId);

    expect(snapshot.cards.single.keys.toSet(), {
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
    });
    expect(snapshot.cardOverrides.single.keys.toSet(), {
      'card_id',
      'manual_credit_limit',
      'custom_name',
      'product_identification',
      'identification_source',
      'due_day',
      'reminder_enabled',
      'reminder_lead_days',
    });
    expect(snapshot.cardLinks.single.keys.toSet(), {
      'card_id',
      'card_product_id',
      'source',
      'confidence',
    });
    expect(snapshot.mutedMerchants.single.keys.toSet(), {
      'merchant_id',
      'name',
      'muted_at',
    });
  });
}
