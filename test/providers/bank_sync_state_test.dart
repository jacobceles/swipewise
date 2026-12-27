import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/account_api.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/sophtron_auth_service.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/bank_sync_provider.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/sync/bank_sync_engine.dart';
import 'package:swipewise/sync/sync_progress_event.dart';

import '../support/entitlement_fakes.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  setUp(() async {
    SophtronConfig.debugConfigured = true;
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
          version: 1,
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
        authProvider.overrideWith(_Auth.new),
        proEntitlementProvider.overrideWith(ProUser.new),
      ],
    );
    addTearDown(c.dispose);
    return c;
  }

  test('a failure before the engine runs ends in error, not loading', () async {
    final db = await DatabaseHelper().database;
    await db.execute('DROP TABLE settings'); // the first read throws
    final c = make();
    final sub = c.listen(bankSyncProvider, (_, _) {});
    addTearDown(sub.close);

    await c.read(bankSyncProvider.notifier).runSync();

    expect(c.read(bankSyncProvider).hasError, isTrue);
    expect(c.read(bankSyncProvider).isLoading, isFalse);
  });

  test('a throw after taking the lock releases it', () async {
    final db = await DatabaseHelper().database;
    await db.execute('DROP TABLE sync_runs'); // startSyncRun throws
    final c = make();
    final sub = c.listen(bankSyncProvider, (_, _) {});
    addTearDown(sub.close);

    await c.read(bankSyncProvider.notifier).runSync();

    expect(c.read(bankSyncProvider).hasError, isTrue);
    expect(c.read(bankDataLockProvider).isLocked, isFalse);
  });

  test('a sync waits while a reconnect wipe holds the bank lock', () async {
    final c = make();
    final sub = c.listen(bankSyncProvider, (_, _) {});
    addTearDown(sub.close);
    final release = await c.read(bankDataLockProvider).acquire();

    final run = c.read(bankSyncProvider.notifier).runSync();
    await Future<void>.delayed(const Duration(milliseconds: 100));
    final db = await DatabaseHelper().database;
    expect(c.read(bankSyncProvider).isLoading, isTrue);
    expect(await db.query('sync_runs'), isEmpty, reason: 'must not start');

    release();
    await run;
    expect(await db.query('sync_runs'), isNotEmpty);
    expect(c.read(bankDataLockProvider).isLocked, isFalse);
  });

  test('without a Google sign-in, sync does not start', () async {
    final c = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_LocalAuth.new),
        proEntitlementProvider.overrideWith(ProUser.new),
      ],
    );
    addTearDown(c.dispose);
    final sub = c.listen(bankSyncProvider, (_, _) {});
    addTearDown(sub.close);

    await c.read(bankSyncProvider.notifier).runSync();

    final db = await DatabaseHelper().database;
    expect(await db.query('sync_runs'), isEmpty);
    expect(c.read(bankSyncProvider).hasValue, isTrue);
  });

  test('a sync that ends after its session shows nothing', () async {
    final c = make();
    final sub = c.listen(bankSyncProvider, (_, _) {});
    addTearDown(sub.close);
    final release = await c.read(bankDataLockProvider).acquire();
    final notifier = c.read(bankSyncProvider.notifier);
    notifier.runSync().ignore();
    expect(c.read(bankSyncProvider).isLoading, isTrue);

    AccountApi.endedSessions++;
    final cleared = notifier.clearForLogout();
    expect(c.read(bankSyncProvider).isLoading, isFalse, reason: 'at once');
    release();
    await cleared;
    expect(c.read(bankSyncProvider).hasError, isFalse);
    expect(c.read(bankSyncProvider).requireValue.lastProgress, isNull);
  });

  group('bankSyncJustSucceeded', () {
    const result = BankSyncResult(cardCount: 0, txCount: 0, errors: []);
    final done = AsyncValue.data(
      BankSyncState(lastProgress: SyncCompleted(result)),
    );

    test('an error is never a success', () {
      expect(
        bankSyncJustSucceeded(
          const AsyncValue.loading(),
          AsyncValue<BankSyncState>.error('x', StackTrace.empty),
        ),
        isFalse,
      );
    });

    test('completion is a success, the loading flip is not', () {
      expect(
        bankSyncJustSucceeded(const AsyncValue.data(BankSyncState()), done),
        isTrue,
      );
      expect(
        bankSyncJustSucceeded(
          const AsyncValue.data(BankSyncState()),
          const AsyncValue.loading(),
        ),
        isFalse,
      );
    });

    test('leaving loading without completing is not a success', () {
      expect(
        bankSyncJustSucceeded(
          const AsyncValue.loading(),
          const AsyncValue.data(BankSyncState()),
        ),
        isFalse,
      );
    });
  });
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() =>
      AuthState(isLoggedIn: true, userId: 'u1', email: 'u1@example.com');
}

class _LocalAuth extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}
