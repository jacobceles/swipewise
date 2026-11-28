import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/nearby/diagnostics_state.dart';
import 'package:swipewise/nearby/geofence_channel.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('com.appsoflife/geofence');
  const state = <String, Object?>{
    'sharingPreference': false,
    'disclosureRequired': true,
    'effectiveCollection': false,
    'blockedReason': 'off',
    'pendingAttempts': 3,
    'pendingReports': 0,
    'deletionReceipts': 2,
    'deletionStatus': 'queued',
    'budgetRemaining': 0,
    'nextAvailableAt': 1800000000000,
    'lastUpload': {
      'state': 'failed',
      'finishedAt': 1790000000000,
      'failureReason': 'limit',
    },
    'reconfirmRequired': false,
  };
  final calls = <MethodCall>[];
  setUp(() {
    calls.clear();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          calls.add(call);
          return state;
        });
  });
  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
  });

  test(
    'native state is authoritative, including explicit off and receipts',
    () async {
      final result = await GeofenceChannel.diagnosticsGetState();
      expect(result.sharingPreference, isFalse);
      expect(result.effectiveCollection, isFalse);
      expect(result.deletionReceipts, 2);
      expect(result.pendingAttempts, 3);
      expect(result.budgetRemaining, 0);
      expect(
        result.nextAvailableAt,
        DateTime.fromMillisecondsSinceEpoch(1800000000000),
      );
      expect(result.lastUploadState, 'failed');
      expect(
        result.lastUploadAt,
        DateTime.fromMillisecondsSinceEpoch(1790000000000),
      );
      expect(result.lastUploadFailure, 'limit');
      expect(calls.single.method, 'diagnostics.getState');
      expect(calls.single.arguments, isNull);
    },
  );

  test(
    'ordinary configuration never supplies a preference or affirmation',
    () async {
      await GeofenceChannel.diagnosticsConfigure(
        disclosureVersion: 1,
        trustedR2Origin: 'https://example.test',
      );
      expect(calls.single.arguments, {
        'disclosureVersion': 1,
        'trustedR2Origin': 'https://example.test',
        'disclosureAction': 'none',
      });
    },
  );

  test('disclosure and switch use distinct explicit native actions', () async {
    await GeofenceChannel.diagnosticsConfigure(
      disclosureVersion: 1,
      trustedR2Origin: 'https://example.test',
      disclosureAction: DiagnosticsDisclosureAction.continueWithout,
    );
    expect(calls.single.arguments['disclosureAction'], 'continue_without');
    await GeofenceChannel.diagnosticsSetSharing(true);
    expect(calls.last.method, 'diagnostics.setSharing');
    expect(calls.last.arguments, {'enabled': true});
  });

  test('one-shot feedback has only closed categorical fields', () async {
    await GeofenceChannel.diagnosticsReportIssue(
      label: DiagnosticsFeedback.missed,
      arrivalOffsetBucket: DiagnosticsArrivalOffset.m1_5,
      authorizeOneShot: true,
    );
    expect(calls.single.arguments, {
      'label': 'missed',
      'arrivalOffsetBucket': 'm1_5',
      'authorizeOneShot': true,
    });
  });

  test('a problem report may reference one local attempt', () async {
    await GeofenceChannel.diagnosticsReportIssue(
      label: DiagnosticsFeedback.late,
      authorizeOneShot: false,
      attemptRef: 42,
    );
    expect(calls.single.arguments, {
      'label': 'late',
      'authorizeOneShot': false,
      'attemptRef': 42,
    });
  });

  test('health observer cannot send native counters or raw data', () async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          calls.add(call);
          return null;
        });
    await GeofenceChannel.diagnosticsObserveHealth(
      discovery: DiagnosticsDiscovery.cacheOnly,
      registration: DiagnosticsRegistration.registered,
      cache: DiagnosticsCache.hit,
      incomplete: false,
    );
    expect(calls.single.method, 'diagnostics.observeHealth');
    expect(calls.single.arguments, {
      'discovery': 'cache_only',
      'registration': 'registered',
      'cache': 'hit',
      'incomplete': false,
    });
  });

  test(
    'deletion remains callable while off and never sends capabilities to Dart',
    () async {
      await GeofenceChannel.diagnosticsDeleteSent();
      expect(calls.single.method, 'diagnostics.deleteSent');
      expect(calls.single.arguments, isNull);
    },
  );

  test('missing native plugin or state cannot fabricate success', () async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (_) async => null);
    await expectLater(
      GeofenceChannel.diagnosticsGetState(),
      throwsFormatException,
    );
  });

  test('invalid counts, unknown statuses and privacy fields fail closed', () {
    for (final patch in <Map<String, Object?>>[
      {'pendingReports': -1},
      {'pendingAttempts': 65536},
      {'deletionReceipts': 65536},
      {'blockedReason': 'anything'},
      // States native never sends.
      {'blockedReason': 'storage'},
      {'deletionStatus': 'sending'},
      {'deletionStatus': 'unavailable'},
      {'effectiveCollection': 'true'},
      {'reportId': 'never-cross-the-channel'},
      {'budgetRemaining': 9},
      {'reconfirmRequired': 'yes'},
      {'budgetRemaining': 1}, // a next time only when the budget is spent
      {'nextAvailableAt': null},
      {'lastUpload': null},
      {
        'lastUpload': {
          'state': 'failed',
          'finishedAt': 1,
          'failureReason': null,
        },
      },
      {
        'lastUpload': {
          'state': 'sent',
          'finishedAt': 1,
          'failureReason': 'server',
        },
      },
      {
        'lastUpload': {
          'state': 'queued',
          'finishedAt': 1,
          'failureReason': null,
        },
      },
      {
        'lastUpload': {
          'state': 'sent',
          'finishedAt': 1,
          'failureReason': null,
          'reportId': 'x',
        },
      },
    ]) {
      expect(
        () => DiagnosticsState.fromMap({...state, ...patch}),
        throwsFormatException,
      );
    }
  });
}
