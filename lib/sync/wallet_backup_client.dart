import 'dart:convert';

import 'package:flutter/foundation.dart' show visibleForTesting;
import 'package:http/http.dart' as http;

import '../api/account_api.dart';
import 'wallet_snapshot.dart';

/// Outcome of a backup call, so callers can tell "nothing there" apart from
/// "it went wrong" — the two need opposite handling and a bool cannot say
/// which happened.
enum BackupStatus {
  ok,

  /// The service has no backup for this user yet. Expected, not an error.
  empty,

  /// No signed-in user, or no service configured in this build.
  unavailable,

  /// Reached the service and it refused or failed.
  failed,

  /// The stored backup was written by a newer build; replacing it would
  /// downgrade its format, so nothing was uploaded.
  needsAppUpdate,
}

class BackupResult {
  const BackupResult(this.status, [this.snapshot]);
  final BackupStatus status;
  final WalletSnapshot? snapshot;
}

/// Talks to the wallet sync service, on the account service ([AccountApi]).
///
/// The service URL is a `--dart-define`. When it is unset the client reports
/// [BackupStatus.unavailable] rather than throwing, so a build without a sync
/// service configured simply has no backup feature instead of a broken one.
class WalletBackupClient {
  WalletBackupClient({
    http.Client? client,
    @visibleForTesting Future<Map<String, String>?> Function()? authHeaders,
  }) : _client = client ?? http.Client(),
       _authHeaders = authHeaders ?? _accountHeaders;

  final http.Client _client;

  static const _timeout = Duration(seconds: 20);

  /// Null without a session. A failure to get the token (offline, say) is
  /// thrown, so it reads as "try again" and not as "sign in".
  final Future<Map<String, String>?> Function() _authHeaders;

  static Future<Map<String, String>?> _accountHeaders() async {
    if (!AccountApi.isConfigured) return null;
    final headers = await AccountApi.authHeaders();
    return headers == null
        ? null
        : {...headers, 'Content-Type': 'application/json'};
  }

  /// Uploads [snapshot], replacing whatever the service holds for this user.
  Future<BackupStatus> push(WalletSnapshot snapshot) async {
    try {
      final headers = await _authHeaders();
      if (headers == null) return BackupStatus.unavailable;
      final resp = await _client
          .put(
            Uri.parse('${AccountApi.baseUrl}/wallet'),
            headers: headers,
            body: jsonEncode(snapshot.toJson()),
          )
          .timeout(_timeout);
      return resp.statusCode >= 200 && resp.statusCode < 300
          ? BackupStatus.ok
          : BackupStatus.failed;
    } catch (e, st) {
      AccountApi.reportFailure('wallet_backup_push_failed', e, st);
      return BackupStatus.failed;
    }
  }

  /// Fetches this user's backup, if the service holds one.
  Future<BackupResult> pull() async {
    try {
      final headers = await _authHeaders();
      if (headers == null) return const BackupResult(BackupStatus.unavailable);
      final resp = await _client
          .get(Uri.parse('${AccountApi.baseUrl}/wallet'), headers: headers)
          .timeout(_timeout);
      if (resp.statusCode == 404) return const BackupResult(BackupStatus.empty);
      if (resp.statusCode < 200 || resp.statusCode >= 300) {
        return const BackupResult(BackupStatus.failed);
      }
      final decoded = jsonDecode(resp.body);
      if (decoded is! Map<String, dynamic>) {
        return const BackupResult(BackupStatus.failed);
      }
      final snapshot = WalletSnapshot.fromJson(decoded);
      // An empty payload is "nothing to restore", not something to apply over
      // a wallet.
      if (snapshot.isEmpty) return const BackupResult(BackupStatus.empty);
      return BackupResult(BackupStatus.ok, snapshot);
    } catch (e, st) {
      AccountApi.reportFailure('wallet_backup_pull_failed', e, st);
      return const BackupResult(BackupStatus.failed);
    }
  }
}
