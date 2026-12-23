// ignore: depend_on_referenced_packages
import 'package:firebase_auth_platform_interface/firebase_auth_platform_interface.dart';
import 'package:firebase_core/firebase_core.dart';
// ignore: depend_on_referenced_packages
import 'package:firebase_core_platform_interface/test.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
// ignore: depend_on_referenced_packages
import 'package:google_sign_in_platform_interface/google_sign_in_platform_interface.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/backup_provider.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/settings_repository.dart';
import 'package:swipewise/sync/wallet_backup_client.dart';
import 'package:swipewise/sync/wallet_snapshot.dart';
import '../support/auth_fakes.dart';

/// The `users` row says whose wallet this is; only Firebase knows whether that
/// account is still signed in here. The two part ways when Android puts the
/// app's files back on a fresh install (Firebase can't read its session there)
/// and when Google ends the session. The app must then ask for a new sign-in
/// and keep the wallet.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  final firebase = FakeFirebase();
  final google = FakeGoogle();
  late Database db;
  late _Backups backups;

  setUpAll(() async {
    setupFirebaseCoreMocks();
    await Firebase.initializeApp();
    FirebaseAuthPlatform.instance = firebase;
    GoogleSignInPlatform.instance = google;
  });

  setUp(() async {
    backups = _Backups();
    firebase.user = null;
    firebase.onSignedIn = null;
    google.pick = null;
    google.whileOpen = null;
    db = await databaseFactoryFfi.openDatabase(
      inMemoryDatabasePath,
      options: OpenDatabaseOptions(
        version: 1,
        onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
        onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
      ),
    );
    DatabaseHelper.setTestDatabaseFactory(() async => db);
  });

  tearDown(() async {
    await db.close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  Future<void> savedAccount() async {
    await db.insert('users', {
      'id': 'uid-ada',
      'identifier': 'Ada',
      'email': 'ada@example.com',
    });
    await db.insert('cards', {
      'id': 'card-1',
      'user_id': 'uid-ada',
      'source': 'manual',
      'name': 'Card',
    });
  }

  Future<ProviderContainer> launch() async {
    final container = ProviderContainer(
      overrides: [
        backupSupportedProvider.overrideWithValue(true),
        walletBackupClientProvider.overrideWithValue(backups),
      ],
    );
    addTearDown(container.dispose);
    await container.read(authProvider.notifier).checkStatus();
    await pumpEventQueue();
    return container;
  }

  Future<List<Object?>> cardOwners() async => [
    for (final row in await db.query('cards')) row['user_id'],
  ];

  test('a saved account with its session is signed in', () async {
    await savedAccount();
    firebase.user = fakeUser('uid-ada', 'ada@example.com');
    final c = await launch();
    expect(c.read(authProvider).needsSignIn, isFalse);
    expect(c.read(backupAvailableProvider), isTrue);
  });

  test('a saved account without its session asks for a new sign-in', () async {
    await savedAccount();
    final c = await launch();
    final auth = c.read(authProvider);
    expect(auth.needsSignIn, isTrue);
    expect(auth.hasSession, isFalse);
    expect(auth.userId, 'uid-ada', reason: 'the wallet stays');
    expect(c.read(backupAvailableProvider), isFalse);
  });

  test("another account's session does not count", () async {
    await savedAccount();
    firebase.user = fakeUser('uid-bob', 'bob@example.com');
    expect((await launch()).read(authProvider).needsSignIn, isTrue);
  });

  test('someone who never signed in is not asked to', () async {
    final c = await launch();
    expect(c.read(authProvider).needsSignIn, isFalse);
  });

  test('a session Google ends while the app is open is noticed', () async {
    await savedAccount();
    firebase.user = fakeUser('uid-ada', 'ada@example.com');
    final c = await launch();
    firebase.set(null);
    await pumpEventQueue();
    expect(c.read(authProvider).needsSignIn, isTrue);
  });

  test('signing in again keeps the wallet', () async {
    await savedAccount();
    final c = await launch();
    google.pick = fakeUser('uid-ada', 'ada@example.com');
    await c.read(authProvider.notifier).signInWithGoogle();
    await pumpEventQueue();
    expect(c.read(authProvider).needsSignIn, isFalse);
    expect(c.read(backupAvailableProvider), isTrue);
    expect(await cardOwners(), ['uid-ada']);
  });

  test('a different account is refused, and gets none of the wallet', () async {
    await savedAccount();
    final c = await launch();
    google.pick = fakeUser('uid-bob', 'bob@example.com');
    await c.read(authProvider.notifier).signInWithGoogle();
    await pumpEventQueue();
    final auth = c.read(authProvider);
    expect(auth.error, contains('ada@example.com'));
    expect(auth.needsSignIn, isTrue);
    expect(auth.isLoading, isFalse);
    expect(firebase.user, isNull, reason: 'no session left for Bob');
    expect(await db.query('users'), hasLength(1));
    expect(await cardOwners(), ['uid-ada']);
  });

  test(
    'an account deleted elsewhere and made again keeps the wallet',
    () async {
      await savedAccount();
      final c = await launch();
      google.pick = fakeUser('uid-ada-2', 'Ada@example.com');
      await c.read(authProvider.notifier).signInWithGoogle();
      await pumpEventQueue();
      expect(c.read(authProvider).userId, 'uid-ada-2');
      expect(c.read(authProvider).needsSignIn, isFalse);
      expect(await db.query('users'), hasLength(1));
      expect(await cardOwners(), ['uid-ada-2']);
    },
  );

  test('a first sign-in still brings the wallet along', () async {
    final c = await launch();
    final guest = c.read(authProvider).userId!;
    await db.insert('cards', {
      'id': 'card-1',
      'user_id': guest,
      'source': 'manual',
      'name': 'Card',
    });
    google.pick = fakeUser('uid-ada', 'ada@example.com');
    await c.read(authProvider.notifier).signInWithGoogle();
    await pumpEventQueue();
    expect(c.read(authProvider).hasSession, isTrue);
    expect(await cardOwners(), ['uid-ada']);
  });

  test("leaving the app mid-way through the wrong account's sign-in sends "
      'that account nothing', () async {
    await savedAccount();
    await SettingsRepository(
      DataRepository(),
    ).setBackupEnabled('uid-ada', true);
    final c = await launch();
    final backup = c.read(walletBackupControllerProvider);
    google.pick = fakeUser('uid-bob', 'bob@example.com');
    firebase.onSignedIn = () async {
      await backup.maybeAutoBackup();
      await backup.backUpNow();
      await backup.restoreNow();
      await expectLater(backup.remoteInfo(), throwsA(isA<BackupUnreadable>()));
    };
    await c.read(authProvider.notifier).signInWithGoogle();
    expect(backups.calls, 0);
    expect(await cardOwners(), ['uid-ada']);
  });

  test('a session that ends while the picker is open is noticed', () async {
    await savedAccount();
    firebase.user = fakeUser('uid-ada', 'ada@example.com');
    final c = await launch();
    google.whileOpen = () => firebase.set(null);
    await c.read(authProvider.notifier).signInWithGoogle();
    await pumpEventQueue();
    expect(c.read(authProvider).isLoading, isFalse);
    expect(c.read(authProvider).needsSignIn, isTrue);
  });
}

class _Backups extends WalletBackupClient {
  int calls = 0;

  @override
  Future<BackupResult> pull() async {
    calls++;
    return const BackupResult(BackupStatus.empty);
  }

  @override
  Future<BackupStatus> push(WalletSnapshot snapshot) async {
    calls++;
    return BackupStatus.ok;
  }
}
