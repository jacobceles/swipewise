import 'dart:async';
import 'dart:io';

import 'package:firebase_auth/firebase_auth.dart';
import 'package:firebase_crashlytics/firebase_crashlytics.dart';
import 'package:flutter/foundation.dart' show visibleForTesting;
import 'package:http/http.dart' as http;

import '../util/logger.dart';
import 'app_check_service.dart';

/// The session a piece of work began in has ended ([AccountApi.endedSessions]).
/// Not a failure of anything: whoever catches errors lets this one through, and
/// the work stops where it is.
class SessionEnded implements Exception {}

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

  /// How many sessions ended here, by sign-out or deletion. Work that makes one
  /// request after another stops once this has changed: the next request would
  /// go out for an account that is leaving, or for the one after it.
  static int endedSessions = 0;

  /// Throws [SessionEnded] unless [session] ([endedSessions] as the work began)
  /// still runs.
  static void checkSession(int session) {
    if (session != endedSessions) throw SessionEnded();
  }

  @visibleForTesting
  static Duration tokenLimit = const Duration(seconds: 15);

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
    final idToken = await user.getIdToken().timeout(tokenLimit);
    if (idToken == null || idToken.isEmpty) return null;
    final headers = {'Authorization': 'Bearer $idToken'};
    final appCheck = await AppCheckService.token();
    if (appCheck != null) headers['X-Firebase-AppCheck'] = appCheck;
    return headers;
  }

  /// Records a failed account-service call that its caller absorbs (keeps a
  /// cached answer, reports "couldn't back up"), so the failure is still
  /// visible: logged, and sent to Crashlytics as non-fatal under [reason].
  /// Only the error goes out — never headers or tokens.
  ///
  /// Being offline is expected, not a fault, so those errors are logged only:
  /// otherwise every launch on a plane files a report.
  static void reportFailure(String reason, Object error, StackTrace stack) {
    Log.w('account-api', reason, error);
    if (isOffline(error)) return;
    // ignore: unawaited_futures
    FirebaseCrashlytics.instance.recordError(
      error,
      stack,
      reason: reason,
      fatal: false,
    );
  }

  /// No connection, or no answer in time. An `http.ClientException` is only
  /// thrown when no response arrived at all — a reply with an error status
  /// is a response, not an exception. Firebase reports its own lost
  /// connection (e.g. during re-auth) as `network-request-failed`.
  static bool isOffline(Object error) =>
      error is SocketException ||
      error is TimeoutException ||
      error is http.ClientException ||
      (error is FirebaseException && error.code == 'network-request-failed');
}
