import 'dart:async';

// ignore: depend_on_referenced_packages
import 'package:firebase_auth_platform_interface/firebase_auth_platform_interface.dart';
import 'package:firebase_core/firebase_core.dart';
import 'package:flutter_test/flutter_test.dart';
// ignore: depend_on_referenced_packages
import 'package:google_sign_in_platform_interface/google_sign_in_platform_interface.dart';

FakeUser fakeUser(String uid, String email) => FakeUser(uid, email);

/// Firebase with a session the test sets. Signing in takes the account
/// [FakeGoogle.pick] chose.
class FakeFirebase extends FirebaseAuthPlatform {
  FakeUser? user;

  /// Runs once Firebase has the account, before the app has checked it.
  Future<void> Function()? onSignedIn;
  final _changes = StreamController<UserPlatform?>.broadcast();

  void set(FakeUser? next) {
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
    set((GoogleSignInPlatform.instance as FakeGoogle).pick);
    await onSignedIn?.call();
    return _Credential(this, user);
  }

  @override
  Future<void> signOut() async => set(null);
}

class _Credential extends UserCredentialPlatform {
  _Credential(FirebaseAuthPlatform auth, UserPlatform? user)
    : super(auth: auth, user: user);
}

class FakeUser extends UserPlatform {
  FakeUser(String uid, String email)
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

class FakeGoogle extends GoogleSignInPlatform {
  FakeUser? pick;

  @override
  Future<void> init(InitParameters params) async {}

  @override
  bool supportsAuthenticate() => true;

  /// Runs while the account picker is open.
  void Function()? whileOpen;

  @override
  Future<AuthenticationResults> authenticate(
    AuthenticateParameters params,
  ) async {
    whileOpen?.call();
    await pumpEventQueue();
    final user = pick;
    if (user == null) {
      throw const GoogleSignInException(
        code: GoogleSignInExceptionCode.canceled,
      );
    }
    return AuthenticationResults(
      user: GoogleSignInUserData(email: user.email!, id: user.uid),
      authenticationTokens: const AuthenticationTokenData(idToken: 'token'),
    );
  }

  @override
  Future<void> signOut(SignOutParams params) async {}

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
