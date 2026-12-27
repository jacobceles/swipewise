import 'dart:async';
import 'dart:math';

import 'package:firebase_auth/firebase_auth.dart';
import 'package:firebase_core/firebase_core.dart';
import 'package:firebase_crashlytics/firebase_crashlytics.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter/foundation.dart' show visibleForTesting;
import 'package:flutter/services.dart';
import 'package:flutter_local_notifications/flutter_local_notifications.dart';
import 'package:google_sign_in/google_sign_in.dart';
import 'package:sqflite/sqflite.dart';
import '../api/account_api.dart';
import '../api/account_delete_client.dart';
import '../api/database_helper.dart';
import '../util/logger.dart';
import '../nearby/geofence_channel.dart';
import 'backup_provider.dart';
import 'bank_sync_provider.dart';
import 'payment_reminder_provider.dart';
import 'activation_reminder_provider.dart';

class AuthState {
  final bool isLoggedIn;
  final String? userId;
  final String? identifier;

  /// Email of the Google account this wallet belongs to, or null for a wallet
  /// that never had one. Read from the local database, so it says whose wallet
  /// this is, not that the account can be used: that is [hasSession].
  final String? email;

  /// The wallet belongs to a Google account that Firebase has no session for
  /// on this phone: Android put the app's files back on a fresh install, where
  /// Firebase can't read its saved session, or Google ended it. The wallet
  /// keeps working; anything that asks the account service needs a new sign-in.
  final bool needsSignIn;

  /// Signed in with Google and able to prove it. What backup, bank linking and
  /// sync require: the account service trusts only Firebase's token.
  bool get hasSession => email != null && !needsSignIn;

  final int? authTime;
  final bool isLoading;
  final String? error;

  AuthState({
    this.isLoggedIn = false,
    this.userId,
    this.identifier,
    this.email,
    this.needsSignIn = false,
    this.authTime,
    this.isLoading = false,
    this.error,
  });

  AuthState copyWith({
    bool? isLoggedIn,
    String? userId,
    String? identifier,
    String? email,
    bool? needsSignIn,
    int? authTime,
    bool? isLoading,
    String? error,
    bool clearError = false,
  }) {
    return AuthState(
      isLoggedIn: isLoggedIn ?? this.isLoggedIn,
      userId: userId ?? this.userId,
      identifier: identifier ?? this.identifier,
      email: email ?? this.email,
      needsSignIn: needsSignIn ?? this.needsSignIn,
      authTime: authTime ?? this.authTime,
      isLoading: isLoading ?? this.isLoading,
      error: clearError ? null : (error ?? this.error),
    );
  }
}

/// Maps a raw sign-in error (e.g. [FirebaseAuthException]) to a friendly
/// user-facing message so internal error codes never surface on screen.
String friendlyAuthError(Object error) {
  if (error is FirebaseAuthException) {
    return switch (error.code) {
      'network-request-failed' =>
        'No internet connection. Check your connection and try again.',
      'user-disabled' => 'This account has been disabled.',
      'too-many-requests' =>
        'Too many attempts. Please wait a moment and try again.',
      _ => "Sign-in didn't finish. Please try again.",
    };
  }
  return "Sign-in didn't finish. Please try again.";
}

/// What a failed re-authentication before account deletion means for the
/// user. Only Firebase's verdicts on the sign-in itself are "sign in again";
/// everything else is a fault worth retrying.
@visibleForTesting
DeleteFailure reauthFailureFor(Object error) {
  if (error is FirebaseAuthException) {
    return switch (error.code) {
      'user-mismatch' ||
      'requires-recent-login' ||
      'invalid-credential' ||
      'user-token-expired' => DeleteFailure.needsRecentLogin,
      _ => DeleteFailure.failed,
    };
  }
  return DeleteFailure.failed;
}

/// Prefix on a device-local identity, so a glance at `users.id` (or a log
/// line, or the re-key path in [AuthNotifier.signInWithGoogle]) tells you
/// whether you are looking at a local UUID or a Firebase UID.
const String kLocalUserIdPrefix = 'local:';

/// Identity for the two tiers.
///
/// **Pro** signs in with Firebase + Google: `users.id` = Firebase UID (stable
/// across reinstalls for the same Google account). The aggregator Customer is
/// resolved server-side from the verified token; the app never holds its id.
///
/// **Free** has no accounts at all. There is no server to authenticate
/// against — the catalog it reads is public — so identity is a UUID minted on
/// the device at first launch and never sent anywhere. It exists only to key
/// the local tables: `card_links` and nine others declare
/// `FOREIGN KEY (user_id) REFERENCES users(id)`, so a wallet cannot exist
/// without a `users` row.
///
/// Deliberately *not* an anonymous Firebase account. Those are subject to
/// Google's auto-cleanup of anonymous users, and a swept account comes back
/// as a new UID — which would silently orphan the user's entire wallet, the
/// exact failure this design exists to avoid. Nobody can revoke a local UUID.
class AuthNotifier extends Notifier<AuthState> {
  final _dbHelper = DatabaseHelper();
  Future<void>? _pendingStatusCheck;

  /// `google_sign_in` 7 requires exactly one `initialize()` before any other
  /// call on the singleton. Done lazily rather than from `main()` because
  /// signing in is optional — someone who skips it never pays for this.
  ///
  /// Passing no identifiers is correct on Android: `google-services.json`
  /// carries the web OAuth client (`client_type: 3`) the platform needs in
  /// order to hand back an ID token.
  Future<void>? _googleReady;

  Future<void> _ensureGoogleInitialized() async {
    final pending = _googleReady ??= GoogleSignIn.instance.initialize();
    try {
      await pending;
    } catch (_) {
      // Don't cache a failed init — Play Services can be transiently
      // unavailable, and a cached failure would disable the sign-in button
      // for the rest of the session.
      _googleReady = null;
      rethrow;
    }
  }

  /// Null only where Firebase was never started, i.e. in tests; `main` awaits
  /// it before the first widget.
  FirebaseAuth? get _firebase =>
      Firebase.apps.isEmpty ? null : FirebaseAuth.instance;

  /// Whether the account [userId] has no Firebase session on this phone.
  bool _sessionMissing(String? userId) {
    final firebase = _firebase;
    return firebase != null && firebase.currentUser?.uid != userId;
  }

  @override
  AuthState build() {
    // Firebase drops the session by itself when Google rejects it: the account
    // was deleted on another phone, disabled, or its access was revoked.
    // Never skipped while something else runs: Firebase says it only once.
    final sub = _firebase?.authStateChanges().listen((_) {
      if (state.email == null) return;
      final missing = _sessionMissing(state.userId);
      if (missing != state.needsSignIn) {
        state = state.copyWith(needsSignIn: missing);
      }
    });
    ref.onDispose(() => sub?.cancel());
    Future.microtask(() => checkStatus());
    return AuthState();
  }

  Future<void> checkStatus() {
    return _pendingStatusCheck ??= _checkStatus().whenComplete(() {
      _pendingStatusCheck = null;
    });
  }

  Future<void> _checkStatus() async {
    state = state.copyWith(isLoading: true);
    final db = await _dbHelper.database;
    var rows = await db.query('users', limit: 1);
    // Unconditional. This used to skip minting a local identity for Pro,
    // because Pro forced a login and would always have a Firebase row — but
    // signing in is optional in both tiers now, so a Pro user who skips needs
    // a local identity exactly like anyone else.
    //
    // Reading entitlement here also created a cycle once entitlement started
    // depending on identity: auth -> entitlement -> auth. Riverpod caught it
    // as a CircularDependencyError.
    if (rows.isEmpty) {
      await _createLocalIdentity(db);
      rows = await db.query('users', limit: 1);
    }
    // App start, sign-in and the guest after sign-out. Not awaited: native
    // queues it behind any in-flight registration or sign-out cleanup.
    if (rows.isNotEmpty) unawaited(_syncNativeUser(rows.first['id'] as String));
    // `build` kicks this off in an unawaited microtask, so the provider can
    // be gone by the time the database answers. Riverpod throws on a write to
    // a disposed Ref; the identity itself is already committed either way.
    if (!ref.mounted) return;

    if (rows.isNotEmpty) {
      final user = rows.first;
      state = state.copyWith(
        isLoggedIn: true,
        userId: user['id'] as String,
        identifier: user['identifier'] as String,
        email: user['email'] as String?,
        needsSignIn:
            user['email'] != null && _sessionMissing(user['id'] as String),
        authTime: (user['auth_time'] as num?)?.toInt(),
        isLoading: false,
      );
    } else {
      state = state.copyWith(isLoggedIn: false, isLoading: false);
    }
  }

  /// Mirrors the signed-in user natively, for the store-alert owner check.
  Future<void> _syncNativeUser(String userId) async {
    try {
      await GeofenceChannel.syncUser(userId);
    } on MissingPluginException {
      // Platforms without the Android walk-in plugin have no native state.
    } on PlatformException catch (e) {
      Log.w('auth', 'Native user sync failed: ${e.code}');
    }
  }

  /// Mints the free tier's device-local identity. Called once, on the first
  /// launch that finds an empty `users` table; after that [checkStatus] finds
  /// the row and this never runs again.
  Future<void> _createLocalIdentity(Database db) async {
    await db.transaction((txn) async {
      // Re-checked inside the write transaction. The background isolate —
      // the geofence re-register entrypoint — only ever *reads* `users`, so
      // nothing races us to create one today. This keeps that a fact rather
      // than an assumption if it ever gains a write.
      final existing = await txn.query('users', limit: 1);
      if (existing.isNotEmpty) return;
      await txn.insert('users', {
        'id': '$kLocalUserIdPrefix${_uuidV4()}',
        'identifier': 'You',
        'auth_time': DateTime.now().millisecondsSinceEpoch ~/ 1000,
      });
    });
  }

  /// The sign-out or account deletion clearing this phone, if one is running.
  Future<void>? _leaving;

  Future<void> _leave(Future<void> Function() clear) =>
      _leaving ??= clear().whenComplete(() => _leaving = null);

  Future<void> signInWithGoogle() async {
    // An account that arrives while the last one is cleared would go with it.
    await _leaving?.catchError((_) {});
    state = state.copyWith(isLoading: true, clearError: true);
    try {
      await _ensureGoogleInitialized();
      final GoogleSignInAccount googleUser;
      try {
        googleUser = await GoogleSignIn.instance.authenticate();
      } on GoogleSignInException catch (e) {
        // v7 throws where v6 returned null for a dismissed account picker.
        if (e.code == GoogleSignInExceptionCode.canceled) {
          state = state.copyWith(isLoading: false);
          return;
        }
        rethrow;
      }
      // v7 separates authentication from authorization: `authentication`
      // carries the ID token and nothing else. Firebase only ever needed the
      // ID token for a Google credential — the access token this used to pass
      // was redundant, and no longer obtainable without a scope request.
      final credential = GoogleAuthProvider.credential(
        idToken: googleUser.authentication.idToken,
      );
      final userCredential = await FirebaseAuth.instance.signInWithCredential(
        credential,
      );
      final firebaseUser = userCredential.user!;
      final email = firebaseUser.email!;
      final db = await _dbHelper.database;
      final now = DateTime.now().millisecondsSinceEpoch ~/ 1000;

      // A device-local identity may already own a wallet the user built
      // before signing in. Carry it onto the Firebase UID instead of leaving
      // a second `users` row behind — [checkStatus] reads `users` with
      // `limit: 1` and would then choose between the two arbitrarily, making
      // the losing side's wallet unreachable.
      //
      // A wallet that already has an account ([AuthState.needsSignIn]) only
      // goes back to that account. The same email under a new id is still its
      // owner: they deleted the account on another phone and made it again.
      // Anyone else would absorb the owner's cards, so they are refused.
      final existing = await db.query('users', limit: 1);
      final priorId = existing.firstOrNull?['id'] as String?;
      if (priorId != null && priorId != firebaseUser.uid) {
        final priorEmail = existing.first['email'] as String?;
        if (!priorId.startsWith(kLocalUserIdPrefix) &&
            priorEmail?.toLowerCase() != email.toLowerCase()) {
          await _endGoogleSession();
          state = state.copyWith(
            isLoading: false,
            needsSignIn: true,
            error:
                'The cards on this phone belong to $priorEmail. Sign in with '
                'that account, or sign out first to use another one.',
          );
          return;
        }
        await _dbHelper.reassignUserId(from: priorId, to: firebaseUser.uid);
      }

      final values = {
        'identifier': firebaseUser.displayName ?? email,
        'email': email,
        'auth_time': now,
      };
      // Update-then-insert rather than `ConflictAlgorithm.replace`: with
      // `PRAGMA foreign_keys = ON`, a REPLACE on an existing row is a DELETE
      // followed by an INSERT, and every user-scoped table cascades on
      // delete. Re-signing in would wipe the wallet it was meant to preserve.
      final updated = await db.update(
        'users',
        values,
        where: 'id = ?',
        whereArgs: [firebaseUser.uid],
      );
      if (updated == 0) {
        await db.insert('users', {'id': firebaseUser.uid, ...values});
      }
      await checkStatus();
    } on GoogleSignInException catch (e, st) {
      // 2026-10-20, first sign-in after a data wipe: "unknownError, [28404]
      // Failed to retrieve an ID token" after an account was picked, and the
      // same account worked from Profile minutes later. Google's raw text
      // means nothing to a user; keep it for us.
      Log.w('auth', 'Google sign-in failed: ${e.code.name} ${e.description}');
      // ignore: unawaited_futures
      FirebaseCrashlytics.instance.recordError(
        e,
        st,
        reason: 'google_sign_in_failed',
        fatal: false,
      );
      state = state.copyWith(
        isLoading: false,
        error: "Google sign-in didn't finish. Please try again.",
      );
    } on FirebaseAuthException catch (e, st) {
      Log.w('auth', 'Firebase sign-in failed: ${e.code} ${e.message}');
      // ignore: unawaited_futures
      FirebaseCrashlytics.instance.recordError(
        e,
        st,
        reason: 'firebase_sign_in_failed',
        fatal: false,
      );
      state = state.copyWith(isLoading: false, error: friendlyAuthError(e));
    } catch (e, st) {
      Log.w('auth', 'Sign-in failed: $e');
      // ignore: unawaited_futures
      FirebaseCrashlytics.instance.recordError(
        e,
        st,
        reason: 'sign_in_failed',
        fatal: false,
      );
      state = state.copyWith(isLoading: false, error: friendlyAuthError(e));
    }
  }

  /// Deletes the account and everything belonging to it, everywhere.
  ///
  /// ⚠️ **The order is the whole design, and it cannot be rearranged.**
  ///
  /// 0. **Re-authenticate first**, before anything is destroyed. Firebase
  ///    refuses `delete()` on a stale session (`requires-recent-login`), and
  ///    that refusal used to land at step 2 — *after* the server wipe had
  ///    already succeeded. The account survived, its data did not, and because
  ///    the session stayed valid the next authenticated request re-created the
  ///    `users` row via `rememberUser`. Observed 2026-08-16: entitlement gone,
  ///    Firebase account alive, user row back. Proving freshness up front costs
  ///    one tap and makes step 2 unable to fail that way.
  /// 1. **Server first.** Removing the wallet backup, entitlement, aggregator
  ///    Customer mapping and linked banks needs a valid Firebase ID token —
  ///    which stops existing the instant the Firebase account does. Delete
  ///    Firebase first and those rows become unreachable orphans: the user is
  ///    gone, their data is not, and nothing can ever find it again.
  /// 2. **Then Firebase**, which is still reported back rather than swallowed —
  ///    step 0 makes recency failures unreachable, not every failure.
  /// 3. **Then local**, which is the only step that cannot fail and the only
  ///    one the user can redo by uninstalling.
  ///
  /// Like logout's device-only wipe, deleting `users` intentionally cascades
  /// through the user-scoped tables. Sign-in must never do this.
  Future<DeleteFailure?> deleteAccount() async {
    state = state.copyWith(isLoading: true, clearError: true);
    final client = AccountDeleteClient();

    final reauthFailure = await _reauthenticate();
    if (reauthFailure != null) {
      // Nothing has been destroyed yet, which is the point of doing this first.
      state = state.copyWith(isLoading: false);
      return reauthFailure;
    }

    // As on sign-out: let in-flight backup, bank sync and reminder work finish
    // first, so none of it writes after the account is gone.
    await _drainAccountWork();

    final serverFailure = await client.deleteServerSide();
    if (serverFailure != null) {
      state = state.copyWith(isLoading: false);
      return serverFailure;
    }

    final authFailure = await client.deleteFirebaseUser();
    if (authFailure != null) {
      // Server data is already gone; stopping here leaves a Firebase account
      // with nothing behind it, which the user can retry after re-signing in.
      state = state.copyWith(isLoading: false);
      return authFailure;
    }

    try {
      await _ensureGoogleInitialized();
      await GoogleSignIn.instance.signOut();
    } catch (_) {
      // Cosmetic — only decides whether the next sign-in shows the picker.
    }

    // Same device cleanup as sign-out: the wallet, native fences/visit state,
    // diagnostics consent and pending content, and scheduled notifications.
    await _leave(() async {
      await _endSession();
      await _clearDeviceAccount();
    });
    return null;
  }

  /// Proves the session is fresh, before [deleteAccount] destroys anything.
  ///
  /// Cancelling or failing here is free: no data has been touched yet. That is
  /// the entire reason it runs first — the same refusal arriving at the Firebase
  /// step instead leaves the server wiped and the account alive.
  ///
  /// A dismissed picker and the sign-in problems in [reauthFailureFor] map to
  /// [DeleteFailure.needsRecentLogin], whose message — "sign in again and then
  /// retry deleting" — is the right next step for them. Anything else (no
  /// network, a Google or Firebase fault) is [DeleteFailure.failed] — "try
  /// again" — and is reported rather than passed off as a stale sign-in.
  Future<DeleteFailure?> _reauthenticate() async {
    final user = FirebaseAuth.instance.currentUser;
    if (user == null) return DeleteFailure.unavailable;
    try {
      await _ensureGoogleInitialized();
      final GoogleSignInAccount googleUser;
      try {
        googleUser = await GoogleSignIn.instance.authenticate();
      } on GoogleSignInException catch (e) {
        if (e.code == GoogleSignInExceptionCode.canceled) {
          return DeleteFailure.needsRecentLogin;
        }
        rethrow;
      }
      await user.reauthenticateWithCredential(
        GoogleAuthProvider.credential(
          idToken: googleUser.authentication.idToken,
        ),
      );
      return null;
    } catch (e, st) {
      final failure = reauthFailureFor(e);
      if (failure == DeleteFailure.failed) {
        AccountApi.reportFailure('account_reauth_failed', e, st);
      } else {
        Log.w('auth', 're-authentication refused', e);
      }
      return failure;
    }
  }

  /// Clears this device's wallet/account and creates a new empty guest.
  /// The remote account and its existing backup are not deleted.
  Future<void> logout() => _leave(_logout);

  Future<void> _logout() async {
    // Existing backup requests finish under the old Firebase identity, never
    // the next account's credentials.
    await _endSession();
    await _endGoogleSession();
    await _clearDeviceAccount();
  }

  /// Nobody is signed in from here on, so no new account work starts; what
  /// already runs is waited for. A running status check goes first: its late
  /// answer would bring the account back.
  Future<void> _endSession() async {
    await _pendingStatusCheck;
    state = AuthState(isLoading: true);
    await _drainAccountWork();
  }

  Future<void> _endGoogleSession() async {
    await FirebaseAuth.instance.signOut();
    try {
      await _ensureGoogleInitialized();
      await GoogleSignIn.instance.signOut();
    } catch (_) {
      // Clearing the cached Google account is a convenience — it decides
      // whether the next sign-in shows the account picker. Firebase is
      // already signed out above, so failing here must not strand the user
      // in a half-signed-out state they can't leave.
    }
  }

  /// Waits for in-flight account work (backup uploads, bank sync, reminder
  /// scheduling) so none of it runs against an owner that is about to go.
  /// Existing backup requests finish under the current Firebase identity.
  Future<void> _drainAccountWork() async {
    await ref.read(walletBackupControllerProvider).waitUntilIdle();
    // BankSyncEngine runs only through this notifier. Drain it before deleting
    // its owner, including same-account re-login (a Firebase UID is reusable).
    await ref.read(bankSyncProvider.notifier).clearForLogout();
    await ref.read(paymentReminderControllerProvider).waitUntilIdle();
    await ref.read(activationReminderControllerProvider).waitUntilIdle();
  }

  /// Clears this device's wallet/account state and creates a new empty guest.
  /// Shared by sign-out and account deletion, after [_endSession]. The order
  /// matters:
  ///
  /// 1. Native: store alerts, diagnostics and notifications. Its account epoch
  ///    moves on first, so a registration still running is refused there.
  /// 2. The database. If the app dies before this, the account is still on
  ///    the phone and signing out again repeats every step; the other way round
  ///    a new guest would keep the old account's alerts.
  /// 3. The new guest.
  ///
  /// Work that still finishes later writes nothing: native checks the epoch and
  /// user, the database the owner (foreign keys, [DatabaseHelper.writeAs]).
  Future<void> _clearDeviceAccount() async {
    try {
      await GeofenceChannel.clearAccountState();
    } on MissingPluginException {
      // Platforms without the Android walk-in plugin have no native state.
    } on PlatformException catch (e) {
      // The local metadata was cleared before OS removal. Don't strand the
      // signed-out user if Play services cannot remove its now-inert fences.
      Log.w('auth', 'Native account cleanup failed: ${e.code}');
    }
    try {
      await FlutterLocalNotificationsPlugin().cancelAll();
    } on MissingPluginException {
      // No notification plugin on this platform.
    } on PlatformException catch (e) {
      Log.w('auth', 'Scheduled notification cleanup failed: ${e.code}');
    }
    final db = await _dbHelper.database;
    await db.transaction((txn) async {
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
    // Reset before re-reading. `copyWith` reads null as "unchanged", so
    // `checkStatus` on its own would carry the signed-out email straight back
    // into the state it just cleared.
    state = AuthState();
    await checkStatus();
  }
}

final authProvider = NotifierProvider<AuthNotifier, AuthState>(() {
  return AuthNotifier();
});

/// RFC 4122 version-4 UUID from [Random.secure].
///
/// Hand-rolled rather than pulling in the `uuid` package: this is the only
/// place the app needs one, and the value never leaves the device — it is a
/// primary key in a local SQLite file, not an identifier anyone else sees.
String _uuidV4() {
  final rnd = Random.secure();
  final bytes = List<int>.generate(16, (_) => rnd.nextInt(256));
  bytes[6] = (bytes[6] & 0x0f) | 0x40; // version 4
  bytes[8] = (bytes[8] & 0x3f) | 0x80; // variant 1 (RFC 4122)
  final hex = bytes.map((b) => b.toRadixString(16).padLeft(2, '0')).join();
  return '${hex.substring(0, 8)}-${hex.substring(8, 12)}-'
      '${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}';
}

// ─────────────────────────── Session (F4) ───────────────────────────
//
// Audit §F4 flagged the invalidation cascade: every screen-level provider
// watched the full `authProvider`, so any AuthState mutation — including
// `isLoading` flips during `checkStatus` and `signIn` — invalidated all
// of them at once. ~20 SQL reads queued behind one transient state
// change.
//
// `sessionProvider` is the stable identity downstream code should
// depend on. It surfaces only the identity-bearing fields of
// `AuthState`; transient `isLoading` / `error` flips don't reach it.
// Selecting `userId` directly is also fine — but `Session` keeps the
// "logged in / logged out" shape typed so screens don't sprinkle
// `auth.userId != null` checks everywhere.

class Session {
  const Session.signedOut()
    : isLoggedIn = false,
      userId = null,
      identifier = null,
      authTime = null;

  Session.from(AuthState s)
    : isLoggedIn = s.isLoggedIn,
      userId = s.userId,
      identifier = s.identifier,
      authTime = s.authTime;

  final bool isLoggedIn;
  final String? userId;
  final String? identifier;
  final int? authTime;

  @override
  bool operator ==(Object other) {
    if (identical(this, other)) return true;
    if (other is! Session) return false;
    return isLoggedIn == other.isLoggedIn &&
        userId == other.userId &&
        identifier == other.identifier &&
        authTime == other.authTime;
  }

  @override
  int get hashCode => Object.hash(isLoggedIn, userId, identifier, authTime);
}

/// Stable session identity. Downstream code should prefer this over
/// `authProvider` when it only cares about "who is signed in" — flips
/// of `isLoading` / `error` won't ripple through and trigger N parallel
/// DB reads.
final sessionProvider = Provider<Session>((ref) {
  return ref.watch(authProvider.select((s) => Session.from(s)));
});
