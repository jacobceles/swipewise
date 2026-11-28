import 'package:firebase_auth/firebase_auth.dart';

import 'app_check_service.dart';

/// The account service: wallet backup, entitlement, account deletion and the
/// aggregator proxy all live behind this one base URL, and every call proves
/// who is asking the same way.
class AccountApi {
  AccountApi._();

  static const String _rawBaseUrl = String.fromEnvironment('ACCOUNT_API_URL');

  /// Trailing slashes stripped, because leaving one on is a silent failure.
  /// Routes are appended as `$baseUrl/wallet`, so a configured value ending
  /// in `/` produces `//wallet` — and the Worker matches `pathname` exactly,
  /// so that 404s. On `GET /wallet` a 404 reads as "no backup yet", meaning a
  /// misconfigured URL would report an empty backup rather than an error.
  static final String baseUrl = _rawBaseUrl.replaceAll(RegExp(r'/+$'), '');

  /// Whether this build has an account service at all.
  static bool get isConfigured => baseUrl.isNotEmpty;

  /// Two proofs on every call: a Firebase ID token says *which user*, an App
  /// Check token says *a genuine install*. Neither substitutes for the other.
  ///
  /// Null when nobody is signed in or Firebase hands back no token. Throws
  /// what `getIdToken` throws (e.g. no network); callers decide what that
  /// means for them. A missing App Check token is left out and left to the
  /// service to reject, as `AppCheckService` documents.
  static Future<Map<String, String>?> authHeaders() async {
    final user = FirebaseAuth.instance.currentUser;
    if (user == null) return null;
    final idToken = await user.getIdToken();
    if (idToken == null || idToken.isEmpty) return null;
    final headers = {'Authorization': 'Bearer $idToken'};
    final appCheck = await AppCheckService.token();
    if (appCheck != null) headers['X-Firebase-AppCheck'] = appCheck;
    return headers;
  }
}
