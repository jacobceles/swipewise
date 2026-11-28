import 'dart:async';
import 'dart:io';

import 'package:firebase_auth/firebase_auth.dart';
import 'package:firebase_core/firebase_core.dart';
// ignore: depend_on_referenced_packages
import 'package:firebase_core_platform_interface/test.dart';
// ignore: depend_on_referenced_packages
import 'package:firebase_crashlytics_platform_interface/test.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:swipewise/api/account_api.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final crashlytics = _CrashlyticsHost();
  setUpAll(() async {
    TestFirebaseCoreHostApi.setUp(_CoreHost());
    TestFirebaseCrashlyticsHostApi.setUp(crashlytics);
    await Firebase.initializeApp();
  });
  setUp(crashlytics.errors.clear);

  test('being offline is logged, not filed with Crashlytics', () async {
    for (final error in [
      const SocketException('Failed host lookup'),
      TimeoutException('no answer'),
      http.ClientException('Connection closed before full header'),
      FirebaseAuthException(code: 'network-request-failed'),
    ]) {
      AccountApi.reportFailure('test_reason', error, StackTrace.empty);
    }
    await pumpEventQueue();
    expect(crashlytics.errors, isEmpty);
  });

  test('other Firebase auth failures are still filed', () async {
    AccountApi.reportFailure(
      'test_reason',
      FirebaseAuthException(code: 'internal-error'),
      StackTrace.empty,
    );
    await pumpEventQueue();
    expect(crashlytics.errors, hasLength(1));
  });

  test('anything else is filed as a non-fatal with its reason', () async {
    AccountApi.reportFailure(
      'test_reason',
      const FormatException('bad body'),
      StackTrace.empty,
    );
    await pumpEventQueue();
    expect(crashlytics.errors, hasLength(1));
    expect(crashlytics.errors.single.reason, 'test_reason');
    expect(crashlytics.errors.single.fatal, isFalse);
  });
}

class _CoreHost extends MockFirebaseApp {
  @override
  Future<List<CoreInitializeResponse>> initializeCore() async {
    final apps = await super.initializeCore();
    apps.single.pluginConstants['plugins.flutter.io/firebase_crashlytics'] = {
      'isCrashlyticsCollectionEnabled': false,
    };
    return apps;
  }
}

class _CrashlyticsHost implements TestFirebaseCrashlyticsHostApi {
  final errors = <RecordErrorRequest>[];
  @override
  Future<void> recordError(RecordErrorRequest request) async =>
      errors.add(request);
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
