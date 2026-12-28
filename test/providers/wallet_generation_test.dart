import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/sophtron_auth_service.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/backup_provider.dart';
import 'package:swipewise/providers/bank_sync_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/sync/bank_sync_engine.dart';
import 'package:swipewise/sync/sync_progress_event.dart';
import 'package:swipewise/sync/wallet_backup_client.dart';
import 'package:swipewise/sync/wallet_snapshot.dart';

import '../support/entitlement_fakes.dart';

/// Data providers cache what they read. After a sync or a restore rewrites the
/// wallet's tables, they must read again — without anyone listing them.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  setUp(() async {
    SophtronConfig.debugConfigured = true;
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
    await db.insert('users', {'id': 'u1', 'identifier': 'U'});
  });

  tearDown(() async {
    SophtronConfig.debugConfigured = null;
    await (await DatabaseHelper().database).close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  ProviderContainer make() {
    final c = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_SignedIn.new),
        proEntitlementProvider.overrideWith(ProUser.new),
        bankSyncEngineProvider.overrideWithValue(_WritesACard()),
        backupSupportedProvider.overrideWithValue(true),
        walletBackupClientProvider.overrideWithValue(_Backup()),
      ],
    );
    addTearDown(c.dispose);
    return c;
  }

  Future<List<String>> cardIds(ProviderContainer c) async =>
      (await c.read(cardsProvider.future)).map((card) => card.cardId).toList();

  test('a successful sync makes data providers read again', () async {
    final c = make();
    final sub = c.listen(cardsProvider, (_, _) {});
    addTearDown(sub.close);
    expect(await cardIds(c), isEmpty);

    await c.read(bankSyncProvider.notifier).runSync();

    expect(c.read(bankSyncProvider).value?.lastProgress, isA<SyncCompleted>());
    expect(await cardIds(c), ['synced']);
  });

  test('a restore makes data providers read again', () async {
    final c = make();
    final sub = c.listen(cardsProvider, (_, _) {});
    addTearDown(sub.close);
    expect(await cardIds(c), isEmpty);

    expect(
      await c.read(walletBackupControllerProvider).restoreNow(),
      RestoreOutcome.restored,
    );

    expect(await cardIds(c), ['restored']);
  });

  test('a restore succeeds even when binding its cards fails', () async {
    final db = await DatabaseHelper().database;
    await db.execute('ALTER TABLE card_products RENAME TO gone');
    final c = make();
    expect(
      await c.read(walletBackupControllerProvider).restoreNow(),
      RestoreOutcome.restored,
    );
    expect(await db.query('cards'), hasLength(1));
  });

  test('a restore erases the bank sign-ins that are not used', () async {
    const channel = MethodChannel('com.appsoflife/offers');
    final calls = <MethodCall>[];
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (c) async {
      calls.add(c);
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await make().read(walletBackupControllerProvider).restoreNow();
    expect(calls.single.method, 'keepOnly');
    expect(calls.single.arguments, isEmpty);
  });

  test('a restore binds the restored cards', () async {
    final db = await DatabaseHelper().database;
    await db.insert('card_products', {
      'card_product_id': 'x.restored',
      'issuer': 'X',
      'display_name': 'Restored',
      'catalog_version': 't',
    });
    await make().read(walletBackupControllerProvider).restoreNow();
    final link = (await db.query('card_links')).single;
    expect(link['card_product_id'], 'x.restored');
  });
}

class _SignedIn extends AuthNotifier {
  @override
  AuthState build() =>
      AuthState(isLoggedIn: true, userId: 'u1', email: 'u1@example.com');
}

/// Stands in for a bank sync: writes one card and reports success.
class _WritesACard extends BankSyncEngine {
  _WritesACard() : super(DataRepository());

  @override
  Future<BankSyncResult> run({
    required String userId,
    required bool firstSyncCompleted,
    int transactionDays = 365 * 10,
    bool includeDebitAccounts = false,
    bool forceRefresh = false,
    void Function(SyncProgressEvent)? onProgress,
    String? waitForMemberId,
  }) async {
    final db = await DatabaseHelper().database;
    await db.insert('cards', {
      'id': 'synced',
      'user_id': userId,
      'source': 'manual',
      'name': 'Synced',
    });
    return const BankSyncResult(cardCount: 1, txCount: 0, errors: []);
  }
}

class _Backup extends WalletBackupClient {
  @override
  Future<BackupResult> pull() async => BackupResult(
    BackupStatus.ok,
    WalletSnapshot(
      schemaVersion: WalletSnapshot.currentSchemaVersion,
      capturedAt: DateTime.now(),
      cards: const [
        {'id': 'restored', 'source': 'manual', 'name': 'Restored'},
      ],
      cardOverrides: const [],
      cardLinks: const [],
      settings: const {},
    ),
  );
}
