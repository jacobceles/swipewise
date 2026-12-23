import 'dart:async';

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

/// The `users` row says whose wallet this is; only Firebase knows whether that
/// account is still signed in here. The two part ways when Android puts the
/// app's files back on a fresh install (Firebase can't read its session there)
/// and when Google ends the session. The app must then ask for a new sign-in
/// and keep the wallet.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  final firebase = _Firebase();
  final google = _Google();
  late Database db;

  setUpAll(() async {
    setupFirebaseCoreMocks();
    await Firebase.initializeApp();
    FirebaseAuthPlatform.instance = firebase;
    GoogleSignInPlatform.instance = google;
  });

  setUp(() async {
    firebase.user = null;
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
      overrides: [backupSupportedProvider.overrideWithValue(true)],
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
    firebase.user = _user('uid-ada', 'ada@example.com');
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
    firebase.user = _user('uid-bob', 'bob@example.com');
    expect((await launch()).read(authProvider).needsSignIn, isTrue);
  });

  test('someone who never signed in is not asked to', () async {
    final c = await launch();
    expect(c.read(authProvider).needsSignIn, isFalse);
  });

  test('a session Google ends while the app is open is noticed', () async {
    await savedAccount();
    firebase.user = _user('uid-ada', 'ada@example.com');
    final c = await launch();
    firebase.set(null);
    await pumpEventQueue();
    expect(c.read(authProvider).needsSignIn, isTrue);
  });

  test('signing in again keeps the wallet', () async {
    await savedAccount();
    final c = await launch();
    google.pick = _user('uid-ada', 'ada@example.com');
    await c.read(authProvider.notifier).signInWithGoogle();
    await pumpEventQueue();
    expect(c.read(authProvider).needsSignIn, isFalse);
    expect(c.read(backupAvailableProvider), isTrue);
    expect(await cardOwners(), ['uid-ada']);
  });

  test('a different account is refused, and gets none of the wallet', () async {
    await savedAccount();
    final c = await launch();
    google.pick = _user('uid-bob', 'bob@example.com');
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
      google.pick = _user('uid-ada-2', 'Ada@example.com');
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
    google.pick = _user('uid-ada', 'ada@example.com');
    await c.read(authProvider.notifier).signInWithGoogle();
    await pumpEventQueue();
    expect(c.read(authProvider).hasSession, isTrue);
    expect(await cardOwners(), ['uid-ada']);
  });
}

_FakeUser _user(String uid, String email) => _FakeUser(uid, email);

/// Firebase with a session the test sets. Signing in takes the account
/// [_Google.pick] chose.
class _Firebase extends FirebaseAuthPlatform {
  _FakeUser? user;
  final _changes = StreamController<UserPlatform?>.broadcast();

  void set(_FakeUser? next) {
    user = next;
    _changes.add(next);
  }

  @override
  FirebaseAuthPlatform delegateFor({
    required FirebaseApp app,
    Persistence? persistence,
  }) => this;

  @override
  FirebaseAuthPlatform setInitialValues({
    InternalUserDetails? currentUser,
    String? languageCode,
  }) => this;

  @override
  UserPlatform? get currentUser => user;

  @override
  Stream<UserPlatform?> authStateChanges() async* {
    yield user;
    yield* _changes.stream;
  }

  @override
  Future<UserCredentialPlatform> signInWithCredential(
    AuthCredential credential,
  ) async {
    set((GoogleSignInPlatform.instance as _Google).pick);
    return _Credential(this, user);
  }

  @override
  Future<void> signOut() async => set(null);
}

class _Credential extends UserCredentialPlatform {
  _Credential(FirebaseAuthPlatform auth, UserPlatform? user)
    : super(auth: auth, user: user);
}

class _FakeUser extends UserPlatform {
  _FakeUser(String uid, String email)
    : super(
        FirebaseAuthPlatform.instance,
        _NoMultiFactor(FirebaseAuthPlatform.instance),
        InternalUserDetails(
          userInfo: InternalUserInfo(
            uid: uid,
            email: email,
            displayName: email,
            isAnonymous: false,
            isEmailVerified: true,
          ),
          providerData: [],
        ),
      );
}

class _NoMultiFactor extends MultiFactorPlatform {
  _NoMultiFactor(super.auth);
}

class _Google extends GoogleSignInPlatform {
  _FakeUser? pick;

  @override
  Future<void> init(InitParameters params) async {}

  @override
  bool supportsAuthenticate() => true;

  @override
  Future<AuthenticationResults> authenticate(
    AuthenticateParameters params,
  ) async => AuthenticationResults(
    user: GoogleSignInUserData(email: pick!.email!, id: pick!.uid),
    authenticationTokens: const AuthenticationTokenData(idToken: 'token'),
  );

  @override
  Future<void> signOut(SignOutParams params) async {}

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
