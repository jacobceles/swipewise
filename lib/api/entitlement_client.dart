import 'dart:convert';

import 'package:http/http.dart' as http;

import 'account_api.dart';

/// Asks the account service whether this user is Pro.
///
/// Returns null for "could not find out" — no network, not signed in, no
/// service configured — which is deliberately different from `false`. The
/// caller keeps its cached answer on null and only downgrades on an explicit
/// `false`, so a flat battery on a plane does not demote a subscriber.
class EntitlementClient {
  EntitlementClient({http.Client? client}) : _client = client ?? http.Client();

  final http.Client _client;

  static const _timeout = Duration(seconds: 10);

  Future<bool?> isPro() async {
    if (!AccountApi.isConfigured) return null;
    try {
      final headers = await AccountApi.authHeaders();
      if (headers == null) return null;

      final resp = await _client
          .get(Uri.parse('${AccountApi.baseUrl}/entitlement'), headers: headers)
          .timeout(_timeout);
      if (resp.statusCode < 200 || resp.statusCode >= 300) return null;
      final decoded = jsonDecode(resp.body);
      if (decoded is! Map<String, dynamic>) return null;
      return decoded['pro'] == true;
    } catch (e, st) {
      AccountApi.reportFailure('entitlement_check_failed', e, st);
      return null;
    }
  }
}
