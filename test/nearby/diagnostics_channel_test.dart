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
    'lastUpload': {
      'state': 'failed',
      'finishedAt': 1790000000000,
      'failureReason': 'offline',
    },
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
      expect(result.lastUploadState, 'failed');
      expect(
        result.lastUploadAt,
        DateTime.fromMillisecondsSinceEpoch(1790000000000),
      );
      expect(result.lastUploadFailure, 'offline');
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

  test('health observer sends registration facts only as buckets', () async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          calls.add(call);
          return null;
        });
    await GeofenceChannel.diagnosticsObserveHealth(
      discovery: DiagnosticsDiscovery.available,
      registration: DiagnosticsRegistration.registered,
      cache: DiagnosticsCache.miss,
      incomplete: false,
      trigger: 'boundary',
      outcome: DiagnosticsRegistrationOutcome.okSearch,
      coverage: DiagnosticsCoverage.m150_300,
      fix: DiagnosticsRegistrationFix.lastKnownUnder60s,
      refinement: DiagnosticsRefinement.r4,
      limiter: DiagnosticsCoverageLimiter.placesCap,
      fences: DiagnosticsFenceCount.c11_30,
    );
    // An unknown trigger name is left out, never forwarded.
    await GeofenceChannel.diagnosticsObserveHealth(
      discovery: DiagnosticsDiscovery.available,
      registration: DiagnosticsRegistration.registered,
      cache: DiagnosticsCache.miss,
      incomplete: false,
      trigger: 'background',
    );
    expect(calls.map((c) => c.arguments), [
      {
        'discovery': 'available',
        'registration': 'registered',
        'cache': 'miss',
        'incomplete': false,
        'registrationTrigger': 'boundary',
        'registrationOutcome': 'ok_search',
        'coverageBucket': 'm150_300',
        'registrationFix': 'last_known_under_60s',
        'refinementUsed': 'r4',
        'coverageLimiter': 'places_cap',
        'fenceCountBucket': 'c11_30',
      },
      {
        'discovery': 'available',
        'registration': 'registered',
        'cache': 'miss',
        'incomplete': false,
      },
    ]);
  });

  test('policy 4 registration buckets follow their boundaries', () {
    expect([0, 2, 4, 6, 8].map(DiagnosticsRefinement.of), [
      DiagnosticsRefinement.none,
      DiagnosticsRefinement.r2,
      DiagnosticsRefinement.r4,
      DiagnosticsRefinement.r6Exhausted,
      DiagnosticsRefinement.r6Exhausted,
    ]);
    expect(DiagnosticsRefinement.values.map((r) => r.wireValue), [
      'none',
      'r2',
      'r4',
      'r6_exhausted',
    ]);
    expect([0, 1, 10, 11, 30, 31, 49, 50].map(DiagnosticsFenceCount.of), [
      DiagnosticsFenceCount.zero,
      DiagnosticsFenceCount.c1_10,
      DiagnosticsFenceCount.c1_10,
      DiagnosticsFenceCount.c11_30,
      DiagnosticsFenceCount.c11_30,
      DiagnosticsFenceCount.c31_49,
      DiagnosticsFenceCount.c31_49,
      DiagnosticsFenceCount.c50Capped,
    ]);
    expect(DiagnosticsFenceCount.values.map((f) => f.wireValue), [
      'zero',
      'c1_10',
      'c11_30',
      'c31_49',
      'c50_capped',
    ]);
    // Precedence: partial_error > merchant_cap > places_cap > none.
    DiagnosticsCoverageLimiter limiter(
      bool partial,
      bool merchant,
      bool places,
    ) => DiagnosticsCoverageLimiter.of(
      partial: partial,
      merchantCapped: merchant,
      placesCapped: places,
    );
    expect(limiter(true, true, true), DiagnosticsCoverageLimiter.partialError);
    expect(limiter(false, true, true), DiagnosticsCoverageLimiter.merchantCap);
    expect(limiter(false, false, true), DiagnosticsCoverageLimiter.placesCap);
    expect(limiter(false, false, false), DiagnosticsCoverageLimiter.none);
    expect(DiagnosticsCoverageLimiter.values.map((l) => l.wireValue), [
      'partial_error',
      'merchant_cap',
      'places_cap',
      'none',
    ]);
  });

  test('coverage buckets follow their boundaries', () {
    expect(
      [
        0.0,
        75.0,
        75.01,
        150.0,
        150.01,
        300.0,
        300.01,
      ].map(DiagnosticsCoverage.of),
      [
        DiagnosticsCoverage.m0_75,
        DiagnosticsCoverage.m0_75,
        DiagnosticsCoverage.m75_150,
        DiagnosticsCoverage.m75_150,
        DiagnosticsCoverage.m150_300,
        DiagnosticsCoverage.m150_300,
        DiagnosticsCoverage.over300,
      ],
    );
    expect(DiagnosticsRegistrationOutcome.values.map((o) => o.wireValue), [
      'ok_cache',
      'ok_search',
      'partial',
      'failed_location',
      'failed_places',
      'failed_gms',
      'failed_other',
    ]);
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
      {'reconfirmRequired': false}, // the removed update prompt's key
      {'budgetRemaining': 8}, // the removed daily budget is not accepted
      {
        'lastUpload': {
          'state': 'failed',
          'finishedAt': 1,
          'failureReason': 'limit',
        },
      },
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
