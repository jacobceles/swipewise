import 'dart:async';

import 'package:firebase_core/firebase_core.dart';
// ignore: depend_on_referenced_packages
import 'package:firebase_auth_platform_interface/firebase_auth_platform_interface.dart';
// ignore: depend_on_referenced_packages
import 'package:firebase_core_platform_interface/test.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_local_notifications/flutter_local_notifications.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
// ignore: depend_on_referenced_packages
import 'package:google_sign_in_platform_interface/google_sign_in_platform_interface.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/account_api.dart';
import 'package:swipewise/api/account_delete_client.dart';
import 'package:swipewise/api/bank_client.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/backup_provider.dart';
import 'package:swipewise/sync/wallet_backup_client.dart';

import '../support/auth_fakes.dart';

/// Sign-out and account deletion, with each step failing and each never
/// answering. Whatever happens, the phone has the whole account or none of it,
/// and nobody waits forever.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  final firebase = FakeFirebase();
  setUpAll(() async {
    AndroidFlutterLocalNotificationsPlugin.registerWith();
    setupFirebaseCoreMocks();
    await Firebase.initializeApp();
    final original = FirebaseAuthPlatform.instance;
    FirebaseAuthPlatform.instance = firebase;
    addTearDown(() => FirebaseAuthPlatform.instance = original);
  });

  const native = MethodChannel('com.appsoflife/geofence');
  const reminders = MethodChannel('dexterous.com/flutter/local_notifications');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  late FakeGoogle google;
  late _Server server;
  late _Backup backup;
  late Database db;
  late FakeUser user;

  /// What reached native, with whose wallet was here then.
  late List<String> nativeCalls;

  /// Instead of an answer from native or the reminders.
  Future<Object?> Function()? onNativeClear, onReminders;

  setUp(() async {
    debugDefaultTargetPlatformOverride = TargetPlatform.android;
    const short = Duration(milliseconds: 300);
    AuthNotifier.workLimit = AuthNotifier.deletionWorkLimit = short;
    AuthNotifier.clearLimit = AccountDeleteClient.limit = short;
    AccountApi.tokenLimit = short;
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
    db = await DatabaseHelper().database;
    await db.insert('users', {
      'id': 'uid',
      'identifier': 'Account',
      'email': 'a@example.com',
    });
    await db.insert('cards', {
      'id': 'c',
      'user_id': 'uid',
      'name': 'Card',
      'source': 'manual',
    });
    await db.insert('settings', {
      'user_id': 'uid',
      'key': 'backup_enabled',
      'value': 'true',
    });
    user = fakeUser('uid', 'a@example.com');
    firebase
      ..onSignOut = null
      ..user = user;
    google = FakeGoogle()..pick = user;
    final original = GoogleSignInPlatform.instance;
    GoogleSignInPlatform.instance = google;
    addTearDown(() => GoogleSignInPlatform.instance = original);
    server = _Server();
    backup = _Backup();
    nativeCalls = [];
    onNativeClear = onReminders = null;
    messenger.setMockMethodCallHandler(native, (call) async {
      if (call.method != 'clearAccountState' && call.method != 'syncUser') {
        return null;
      }
      final ids = (await db.query('users')).map((u) => u['id']);
      nativeCalls.add('${call.method} $ids');
      return call.method == 'clearAccountState' ? onNativeClear?.call() : null;
    });
    messenger.setMockMethodCallHandler(reminders, (call) async {
      return call.method == 'cancelAll' && onReminders != null
          ? onReminders!()
          : true;
    });
  });

  tearDown(() async {
    debugDefaultTargetPlatformOverride = null;
    messenger.setMockMethodCallHandler(native, null);
    messenger.setMockMethodCallHandler(reminders, null);
    await db.close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  late ProviderContainer container;
  AuthState auth() => container.read(authProvider);

  /// The app starts.
  Future<AuthNotifier> open([AuthNotifier Function()? as]) async {
    container = ProviderContainer(
      overrides: [
        if (as != null) authProvider.overrideWith(as),
        accountDeleteClientProvider.overrideWithValue(server),
        walletBackupClientProvider.overrideWithValue(backup),
      ],
    );
    addTearDown(container.dispose);
    server.onAsked = () => auth().userId;
    final notifier = container.read(authProvider.notifier);
    await notifier.checkStatus();
    await pumpEventQueue();
    return notifier;
  }

  /// A new guest on an empty phone, not loading.
  Future<void> expectGone() async {
    expect(auth().userId, startsWith(kLocalUserIdPrefix));
    expect((auth().email, auth().isLoading), (null, false));
    expect(await db.query('cards'), isEmpty);
    expect((await db.query('users')).single['id'], auth().userId);
    await pumpEventQueue();
    // Cleared while nobody was here, then the new guest.
    expect(nativeCalls.takeLast(2), [
      'clearAccountState ()',
      'syncUser (${auth().userId})',
    ]);
  }

  /// The whole account, usable, not loading.
  Future<void> expectHere() async {
    expect((auth().userId, auth().hasSession), ('uid', true));
    expect(auth().isLoading, isFalse);
    expect(await db.query('cards'), hasLength(1));
    expect(nativeCalls, everyElement(startsWith('syncUser')));
  }

  Future<void> breakWipe() => db.execute(
    'CREATE TRIGGER no_wipe BEFORE DELETE ON users '
    "BEGIN SELECT RAISE(ABORT, 'synthetic'); END",
  );

  Future<Never> never() => Completer<Never>().future;
  Future<Never> fails() async => throw PlatformException(code: 'X');

  for (final (how, answer) in [('fails', fails), ('never answers', never)]) {
    for (final (what, set) in <(String, void Function())>[
      ('native', () => onNativeClear = answer),
      ('the reminders', () => onReminders = answer),
      ('Firebase', () => firebase.onSignOut = answer),
      ('Google', () => google.onSignOut = answer),
    ]) {
      test('sign-out clears the phone though $what $how', () async {
        final notifier = await open();
        set();
        expect(await notifier.logout(), isTrue);
        await expectGone();
        // The next account signs in as ever.
        firebase.onSignOut = null;
        google.pick = fakeUser('next', 'n@example.com');
        await notifier.signInWithGoogle();
        expect((auth().userId, auth().hasSession), ('next', true));
      });
    }
  }

  test('sign-out clears the phone though a backup never ends', () async {
    final notifier = await open();
    backup.reply = Completer();
    final running = container.read(walletBackupControllerProvider).restoreNow();
    await pumpEventQueue();
    expect(backup.pulls, 1);
    expect(await notifier.logout(), isTrue);
    await expectGone();
    // Its late answer reaches nobody.
    backup.reply!.complete(const BackupResult(BackupStatus.empty));
    expect(await running, RestoreOutcome.unavailable);
  });

  test('a sign-out whose wipe fails leaves the account as it was', () async {
    final notifier = await open();
    nativeCalls.clear();
    await breakWipe();
    expect(await notifier.logout(), isFalse);
    await expectHere();
    await db.execute('DROP TRIGGER no_wipe');
    expect(await notifier.logout(), isTrue);
    await expectGone();
  });

  group('when nobody can say who is here', () {
    Future<void> noGuest() => db.execute(
      'CREATE TRIGGER no_guest BEFORE INSERT ON users '
      "BEGIN SELECT RAISE(ABORT, 'synthetic'); END",
    );
    Future<void> hideUsers() => db.execute('ALTER TABLE users RENAME TO x');
    Future<void> showUsers() => db.execute('ALTER TABLE x RENAME TO users');
    Future<void> expectNobody() async {
      expect(await db.query('users'), isEmpty);
      expect((auth().userId, auth().email), (null, null));
      expect((auth().isLoggedIn, auth().isLoading), (false, false));
    }

    test('a finished sign-out stays finished', () async {
      final notifier = await open();
      await noGuest();
      expect(await notifier.logout(), isTrue);
      await expectNobody();
      await db.execute('DROP TRIGGER no_guest');
      await notifier.checkStatus();
      await expectGone();
    });

    test('a finished deletion stays finished', () async {
      final notifier = await open();
      await noGuest();
      expect(await notifier.deleteAccount(), isNull);
      await expectNobody();
      await db.execute('DROP TRIGGER no_guest');
      await notifier.checkStatus();
      await expectGone();
    });

    test('a failed sign-out says so, and the account is still here', () async {
      final notifier = await open();
      nativeCalls.clear();
      await hideUsers();
      expect(await notifier.logout(), isFalse);
      expect((auth().userId, auth().hasSession), ('uid', true));
      expect(auth().isLoading, isFalse);
      await showUsers();
      await notifier.checkStatus();
      await expectHere();
      expect(await notifier.logout(), isTrue);
      await expectGone();
    });

    test('the app starts with nobody, not loading, and recovers', () async {
      await hideUsers();
      final reported = <Object>[];
      container = ProviderContainer();
      addTearDown(container.dispose);
      runZonedGuarded(auth, (e, _) => reported.add(e));
      while (reported.isEmpty) {
        await pumpEventQueue();
      }
      expect(reported, [isA<DatabaseException>()]);
      expect((auth().userId, auth().isLoading), (null, false));
      await showUsers();
      await container.read(authProvider.notifier).checkStatus();
      await pumpEventQueue();
      await expectHere();
    });

    test('a finished sign-in is a sign-in', () async {
      await db.delete('users');
      final unsure = _Unsure();
      final notifier = await open(() => unsure);
      google.pick = fakeUser('next', 'n@example.com');
      unsure.fails = true;
      await notifier.signInWithGoogle();
      expect((auth().userId, auth().hasSession), ('next', true));
      expect((auth().error, auth().isLoading), (null, false));
      await pumpEventQueue();
      expect(nativeCalls.last, 'syncUser (next)');
    });
  });

  test('signing out twice is one sign-out', () async {
    final notifier = await open();
    expect(await Future.wait([notifier.logout(), notifier.logout()]), [
      true,
      true,
    ]);
    await expectGone();
    expect(
      nativeCalls.where((c) => c.startsWith('clearAccountState')),
      hasLength(1),
    );
  });

  test('a sign-in during a sign-out gets its turn after it', () async {
    final notifier = await open();
    onNativeClear = never;
    google.pick = fakeUser('next', 'n@example.com');
    final leaving = notifier.logout();
    await notifier.signInWithGoogle();
    expect(await leaving, isTrue);
    expect((auth().userId, auth().hasSession), ('next', true));
    expect(await db.query('cards'), isEmpty);
  });

  group('killed during a sign-out', () {
    test('before the wipe, the account is still here', () async {
      await open();
      await expectHere();
    });

    test('after it, the next start finishes', () async {
      await db.delete('users');
      await open();
      await expectGone();
      expect(firebase.user, isNull, reason: 'the session ends too');
    });
  });

  group('deletion', () {
    Future<bool> backupOn() async =>
        (await db.query(
          'settings',
          where: "key = 'backup_enabled'",
        )).single['value'] ==
        'true';

    test('deletes online first, then the account, then this phone', () async {
      final notifier = await open();
      expect(await notifier.deleteAccount(), isNull);
      // Nobody is signed in meanwhile, so nothing new starts; all is still here.
      expect(server.seen, ['null 1']);
      expect(firebase.user, isNull);
      await expectGone();
    });

    for (final (how, refuse, failure)
        in <(String, Future<Never> Function(), DeleteFailure)>[
          (
            'is refused',
            () async => throw FirebaseAuthException(code: 'user-mismatch'),
            DeleteFailure.needsRecentLogin,
          ),
          ('never answers', never, DeleteFailure.failed),
        ]) {
      test('changes nothing when the fresh sign-in $how', () async {
        final notifier = await open();
        user.onReauthenticate = refuse;
        expect(await notifier.deleteAccount(), failure);
        expect(server.seen, isEmpty);
        await expectHere();
      });
    }

    test('that the server refuses leaves the phone alone', () async {
      final notifier = await open();
      server.failure = DeleteFailure.failed;
      expect(await notifier.deleteAccount(), DeleteFailure.failed);
      expect(firebase.user, user);
      await expectHere();
      expect(await backupOn(), isTrue);
      // The retry goes the whole way.
      server.failure = null;
      expect(await notifier.deleteAccount(), isNull);
      await expectGone();
    });

    Future<Never> offline() async =>
        throw FirebaseAuthException(code: 'network-request-failed');
    for (final (how, answer) in [
      ('fails', offline),
      ('never answers', never),
    ]) {
      test('that Firebase $how keeps the wallet, but backs it up no more, '
          'and a retry finishes', () async {
        final notifier = await open();
        user.onDelete = answer;
        expect(await notifier.deleteAccount(), DeleteFailure.accountLeft);
        await expectHere();
        expect(await backupOn(), isFalse);
        user.onDelete = null;
        expect(await notifier.deleteAccount(), isNull);
        await expectGone();
      });
    }

    test('counts as done when Firebase deleted but never said so', () async {
      final notifier = await open();
      user.onDelete = () {
        firebase.set(null);
        return never();
      };
      expect(await notifier.deleteAccount(), isNull);
      await expectGone();
    });

    test('that Firebase does after the time limit leaves no session: signing '
        'out clears the phone', () async {
      final notifier = await open();
      user.onDelete = never;
      expect(await notifier.deleteAccount(), DeleteFailure.accountLeft);
      expect(auth().needsSignIn, isFalse);
      firebase.set(null);
      await pumpEventQueue();
      expect(auth().needsSignIn, isTrue);
      expect(await notifier.deleteAccount(), DeleteFailure.unavailable);
      expect(await db.query('cards'), hasLength(1));
      expect(await notifier.logout(), isTrue);
      await expectGone();
    });

    test('whose wipe fails says so, and signing out finishes', () async {
      final notifier = await open();
      await breakWipe();
      expect(await notifier.deleteAccount(), DeleteFailure.phoneNotCleared);
      expect((auth().userId, auth().needsSignIn), ('uid', true));
      expect(auth().isLoading, isFalse);
      await db.execute('DROP TRIGGER no_wipe');
      expect(await notifier.logout(), isTrue);
      await expectGone();
    });

    test('does not start while a backup still writes', () async {
      final notifier = await open();
      backup.reply = Completer();
      container.read(walletBackupControllerProvider).restoreNow().ignore();
      await pumpEventQueue();
      expect(await notifier.deleteAccount(), DeleteFailure.failed);
      expect(server.seen, isEmpty);
      await expectHere();
      backup.reply!.complete(const BackupResult(BackupStatus.empty));
    });

    test('that runs answers a sign-out too', () async {
      final notifier = await open();
      final held = server.hold = Completer();
      final deleting = notifier.deleteAccount();
      while (server.seen.isEmpty) {
        await pumpEventQueue();
      }
      server.failure = DeleteFailure.failed;
      final leaving = notifier.logout();
      held.complete();
      expect(await deleting, DeleteFailure.failed);
      expect(await leaving, isFalse, reason: 'the account is still here');
      await expectHere();
    });

    test('has nobody to delete after a sign-out during its sign-in', () async {
      final notifier = await open();
      late Future<bool> leaving;
      user.onReauthenticate = () async {
        leaving = notifier.logout();
        await leaving;
      };
      expect(await notifier.deleteAccount(), DeleteFailure.unavailable);
      expect(server.seen, isEmpty);
      await expectGone();
    });
  });

  test('a bank sync makes no request after its session ended', () async {
    var requests = 0;
    final client = BankClient(
      session: AccountApi.endedSessions,
      httpClient: MockClient((_) async {
        requests++;
        return http.Response('[]', 200);
      }),
    );
    Future<Object?> ask() async {
      try {
        await client.getMembersV2('c');
      } catch (e) {
        return e;
      }
      return null;
    }

    expect(await ask(), isNull);
    final before = requests;
    expect(before, greaterThan(0));
    final notifier = await open();
    await notifier.logout();
    // Someone else is signed in by now.
    firebase.user = fakeUser('next', 'n@example.com');
    expect(await ask(), isA<SessionEnded>());
    expect(requests, before);
  });

  test('a token that never comes is a lost connection', () async {
    user.token = never;
    await expectLater(
      AccountApi.authHeaders(),
      throwsA(predicate(AccountApi.isOffline)),
    );
  });
}

extension<T> on List<T> {
  List<T> takeLast(int n) => skip(length - n).toList();
}

class _Server extends AccountDeleteClient {
  /// Who was signed in, and how many cards were here, at each deletion.
  final seen = <String>[];
  DeleteFailure? failure;
  Completer<void>? hold;

  @override
  Future<DeleteFailure?> deleteServerSide() async {
    final cards = await (await DatabaseHelper().database).query('cards');
    seen.add('${onAsked()} ${cards.length}');
    await hold?.future;
    return failure;
  }

  String? Function() onAsked = () => null;
}

class _Backup extends WalletBackupClient {
  int pulls = 0;
  Completer<BackupResult>? reply;

  @override
  Future<BackupResult> pull() async {
    pulls++;
    return reply?.future ?? const BackupResult(BackupStatus.failed);
  }
}

/// [checkStatus] fails while [fails].
class _Unsure extends AuthNotifier {
  bool fails = false;

  @override
  Future<void> checkStatus() =>
      fails ? Future.error(Exception('synthetic')) : super.checkStatus();
}
