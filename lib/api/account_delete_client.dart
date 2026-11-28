import 'package:firebase_auth/firebase_auth.dart';
import 'package:http/http.dart' as http;

import 'account_api.dart';

/// Why a delete can't finish, when it can't.
enum DeleteFailure {
  /// No signed-in user, or no account service configured.
  unavailable,

  /// Firebase refused because the sign-in is too old. The user has to sign in
  /// again before the account can be removed — Google's rule, not ours.
  needsRecentLogin,

  /// The service could not be reached, or refused.
  failed,
}

/// Deletes everything held server-side for the signed-in user.
///
/// ⚠️ **Order is load-bearing.** This must run *before* the Firebase account is
/// deleted, because it authenticates with an ID token that stops existing the
/// moment the account does. Delete Firebase first and the server rows become
/// unreachable orphans — the user is gone, their data is not, and nothing can
/// ever find it again.
class AccountDeleteClient {
  AccountDeleteClient({http.Client? client})
    : _client = client ?? http.Client();

  final http.Client _client;

  static const _timeout = Duration(seconds: 30);

  /// Returns null on success, or why it failed.
  Future<DeleteFailure?> deleteServerSide() async {
    if (!AccountApi.isConfigured) return DeleteFailure.unavailable;
    try {
      final headers = await AccountApi.authHeaders();
      if (headers == null) return DeleteFailure.unavailable;

      final resp = await _client
          .delete(Uri.parse('${AccountApi.baseUrl}/account'), headers: headers)
          .timeout(_timeout);
      final ok = resp.statusCode >= 200 && resp.statusCode < 300;
      return ok ? null : DeleteFailure.failed;
    } catch (e, st) {
      AccountApi.reportFailure('account_delete_server_failed', e, st);
      return DeleteFailure.failed;
    }
  }

  /// Deletes the Firebase account itself. Call only after [deleteServerSide].
  Future<DeleteFailure?> deleteFirebaseUser() async {
    final user = FirebaseAuth.instance.currentUser;
    if (user == null) return null; // already gone; nothing to do
    try {
      await user.delete();
      return null;
    } on FirebaseAuthException catch (e, st) {
      // Firebase requires a fresh sign-in before destructive account changes.
      // Surfaced rather than swallowed: the user has to act, and "it didn't
      // work" with no reason is the worst possible answer here.
      if (e.code == 'requires-recent-login') {
        return DeleteFailure.needsRecentLogin;
      }
      AccountApi.reportFailure('account_delete_firebase_failed', e, st);
      return DeleteFailure.failed;
    } catch (e, st) {
      AccountApi.reportFailure('account_delete_firebase_failed', e, st);
      return DeleteFailure.failed;
    }
  }
}
