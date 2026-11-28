import 'package:firebase_auth/firebase_auth.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/account_delete_client.dart';
import 'package:swipewise/providers/auth_provider.dart';

void main() {
  test('a refused sign-in asks the user to sign in again', () {
    for (final code in [
      'user-mismatch',
      'requires-recent-login',
      'invalid-credential',
      'user-token-expired',
    ]) {
      expect(
        reauthFailureFor(FirebaseAuthException(code: code)),
        DeleteFailure.needsRecentLogin,
        reason: code,
      );
    }
  });

  test('a fault is a retryable failure, not a stale sign-in', () {
    expect(
      reauthFailureFor(FirebaseAuthException(code: 'network-request-failed')),
      DeleteFailure.failed,
    );
    expect(reauthFailureFor(StateError('no token')), DeleteFailure.failed);
  });
}
