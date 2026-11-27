import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/settings_repository.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/screens/profile/diagnostics_page.dart';
import 'package:swipewise/theme/app_theme.dart';

void main() {
  const channel = MethodChannel('com.appsoflife/geofence');
  final calls = <MethodCall>[];
  var sharing = false;
  var unavailable = false;
  var effective = false;
  var pending = 0;
  String? reason;
  late _FakeRepo repo;
  Map<String, Object> state() => {
    'sharingPreference': sharing,
    'disclosureRequired': true,
    'effectiveCollection': effective,
    'blockedReason': effective
        ? 'none'
        : reason ?? (sharing ? 'disclosure' : 'off'),
    'pendingReports': pending,
    'deletionReceipts': 1,
    'uploadStatus': 'idle',
    'deletionStatus': 'idle',
  };
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);
  setUp(() {
    calls.clear();
    sharing = false;
    unavailable = false;
    effective = false;
    pending = 0;
    reason = null;
    repo = _FakeRepo();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          calls.add(call);
          if (unavailable) throw PlatformException(code: 'unavailable');
          if (call.method == 'diagnostics.setSharing') {
            sharing = call.arguments['enabled'] as bool;
          }
          return state();
        });
  });
  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
  });

  Future<void> openPage(WidgetTester tester) async {
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_User.new),
          dataRepositoryProvider.overrideWithValue(repo),
        ],
        child: MaterialApp(theme: darkTheme(), home: const DiagnosticsPage()),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('opening Settings does not override off or affirm disclosure', (
    tester,
  ) async {
    await openPage(tester);
    expect(calls.single.method, 'diagnostics.configure');
    expect(calls.single.arguments['disclosureAction'], 'none');
    expect(calls.single.arguments.containsKey('sharingPreference'), isFalse);
    expect(tester.widget<Switch>(find.byType(Switch)).value, isFalse);
    expect(find.text('Off · nothing is recorded'), findsOneWidget);
    // Off: no status line, and never a raw native reason.
    expect(find.textContaining('off.'), findsNothing);
    expect(find.text('Paused for now'), findsNothing);
  });

  testWidgets(
    'native failures are visible, never shown as enabled or delivered',
    (tester) async {
      unavailable = true;
      await openPage(tester);
      expect(find.textContaining('Alert reports unavailable.'), findsOneWidget);
      expect(find.byType(Switch), findsNothing);
      expect(find.text('On · sent automatically'), findsNothing);
      expect(find.text('Nothing waiting to send'), findsNothing);
    },
  );

  testWidgets('delete sent asks first and stays usable while sharing is off', (
    tester,
  ) async {
    await openPage(tester);
    calls.clear();
    await tester.tap(find.text('Delete sent reports'));
    await tester.pumpAndSettle();
    expect(find.text('Delete sent reports?'), findsOneWidget);
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    await tester.tap(find.text('Delete sent reports'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Delete'));
    await tester.pumpAndSettle();
    expect(calls.single.method, 'diagnostics.deleteSent');
    expect(sharing, isFalse);
  });

  Future<void> openReportSheet(WidgetTester tester) async {
    await tester.tap(find.text('Report a problem'));
    await tester.pumpAndSettle();
    expect(find.text('Tell us what went wrong with a store alert.'), findsOne);
    for (final label in [
      'Missed an alert',
      'Arrived late',
      'Wrong place',
      'Duplicate',
      'Worked well',
      'Something else',
      'Under 1 min',
      '1–5 min',
      '5–15 min',
      'Over 15 min',
      'Not sure',
    ]) {
      expect(find.widgetWithText(ChoiceChip, label), findsOneWidget);
    }
  }

  testWidgets('a report sends the defaults one-shot and leaves sharing off', (
    tester,
  ) async {
    await openPage(tester);
    await openReportSheet(tester);
    expect(calls.where((c) => c.method == 'diagnostics.reportIssue'), isEmpty);
    await tester.tap(find.text('Send report'));
    await tester.pumpAndSettle();
    expect(find.text('Send report'), findsNothing);
    expect(calls.last.method, 'diagnostics.reportIssue');
    expect(calls.last.arguments, {
      'label': 'missed',
      'arrivalOffsetBucket': 'unknown',
      'authorizeOneShot': true,
    });
    expect(find.text('Report sent'), findsOneWidget);
    expect(sharing, isFalse);
  });

  testWidgets('a report sends the chosen feedback and arrival time', (
    tester,
  ) async {
    await openPage(tester);
    await openReportSheet(tester);
    await tester.tap(find.text('Wrong place'));
    await tester.tap(find.text('5–15 min'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Send report'));
    await tester.pumpAndSettle();
    expect(calls.last.arguments, {
      'label': 'unwanted_wrong_place',
      'arrivalOffsetBucket': 'm5_15',
      'authorizeOneShot': true,
    });
  });

  testWidgets('a failed report says so', (tester) async {
    await openPage(tester);
    await openReportSheet(tester);
    unavailable = true;
    await tester.tap(find.text('Send report'));
    await tester.pumpAndSettle();
    expect(find.text('Report sent'), findsNothing);
    expect(find.textContaining('Alert reports unavailable.'), findsWidgets);
  });

  testWidgets('send reports now is hidden while sharing is off', (
    tester,
  ) async {
    await openPage(tester);
    expect(find.text('Send reports now'), findsNothing);
  });

  testWidgets('send reports now sends at once, without a label or prompt', (
    tester,
  ) async {
    sharing = true;
    effective = true;
    await openPage(tester);
    calls.clear();
    await tester.tap(find.text('Send reports now'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    expect(calls.single.method, 'diagnostics.sendNow');
    expect(
      find.text("Sending reports. They go out once you're online."),
      findsOneWidget,
    );
  });

  testWidgets('a failed send now says so', (tester) async {
    sharing = true;
    effective = true;
    await openPage(tester);
    unavailable = true;
    await tester.tap(find.text('Send reports now'));
    await tester.pumpAndSettle();
    expect(find.textContaining('Sending reports.'), findsNothing);
    expect(find.textContaining('Alert reports unavailable.'), findsWidgets);
  });

  testWidgets('switching sharing on confirms it without a prompt', (
    tester,
  ) async {
    await openPage(tester);
    calls.clear();
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    expect(calls.map((c) => c.method), [
      'diagnostics.setSharing',
      'diagnostics.configure',
    ]);
    expect(calls.last.arguments['disclosureAction'], 'continue_with');
    expect(find.byType(AlertDialog), findsNothing);
  });

  testWidgets('an on preference is confirmed automatically when opened', (
    tester,
  ) async {
    sharing = true;
    await openPage(tester);
    expect(calls.map((c) => c.arguments['disclosureAction']), [
      'none',
      'continue_with',
    ]);
  });

  testWidgets(
    'a new install still owed the setup question is not switched on',
    (tester) async {
      sharing = true;
      repo.values['setup_pending'] = 'true';
      await openPage(tester);
      expect(calls.single.arguments['disclosureAction'], 'none');
    },
  );

  testWidgets('the switch records the explicit choice for the backup', (
    tester,
  ) async {
    await openPage(tester);
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    expect(repo.values['diagnostics_sharing'], 'on');
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    expect(repo.values['diagnostics_sharing'], 'off');
    expect(calls.last.method, 'diagnostics.setSharing');
    expect(calls.last.arguments, {'enabled': false});
  });

  testWidgets("What's in a report lists what is and isn't shared", (
    tester,
  ) async {
    await openPage(tester);
    expect(find.textContaining('a short report helps us'), findsOneWidget);
    expect(find.text('Privacy policy'), findsNothing);
    expect(find.textContaining('48 hours'), findsOneWidget);
    expect(find.textContaining('14 days'), findsNothing);
    expect(find.text('Your cards or rewards'), findsNothing);
    await tester.tap(find.text("What's in a report"));
    await tester.pumpAndSettle();
    expect(
      find.text('Used only to fix store alerts. Not linked to you.'),
      findsOneWidget,
    );
    expect(
      find.text('App version, phone maker and Android version'),
      findsOneWidget,
    );
    expect(find.text('Never included'), findsOneWidget);
    expect(
      find.text('Your location, routes or the stores you visit'),
      findsOneWidget,
    );
    expect(find.text('Account, device or advertising IDs'), findsOneWidget);
    expect(find.text('Your cards or rewards'), findsOneWidget);
    // Behind the sheet too, so twice.
    expect(find.textContaining('90 days'), findsNWidgets(2));
  });

  group('status line when on', () {
    testWidgets('pending reports', (tester) async {
      sharing = true;
      effective = true;
      pending = 2;
      await openPage(tester);
      expect(find.text('On · sent automatically'), findsOneWidget);
      expect(
        find.text('2 reports waiting · they send on their own'),
        findsOneWidget,
      );
    });

    testWidgets('nothing pending', (tester) async {
      sharing = true;
      effective = true;
      await openPage(tester);
      expect(find.text('Nothing waiting to send'), findsOneWidget);
    });

    testWidgets('blocked shows a plain reason, never the raw value', (
      tester,
    ) async {
      sharing = true;
      reason = 'signed_out';
      await openPage(tester);
      expect(find.text('Paused while signed out'), findsOneWidget);
      expect(find.textContaining('signed_out'), findsNothing);
    });
  });

  testWidgets('the Profile row shows On or Off and follows the switch', (
    tester,
  ) async {
    sharing = true;
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_User.new),
          dataRepositoryProvider.overrideWithValue(repo),
        ],
        child: MaterialApp(
          theme: darkTheme(),
          home: const Scaffold(body: ImproveStoreAlertsRow()),
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('On'), findsOneWidget);
    await tester.tap(find.text('Improve store alerts'));
    await tester.pumpAndSettle();
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    await tester.tap(find.bySemanticsLabel('Back'));
    await tester.pumpAndSettle();
    expect(find.text('Off'), findsOneWidget);
    expect(find.text('On'), findsNothing);
  });

  testWidgets('the Profile row shows no value when unavailable', (
    tester,
  ) async {
    unavailable = true;
    await tester.pumpWidget(
      ProviderScope(
        child: MaterialApp(
          theme: darkTheme(),
          home: const Scaffold(body: ImproveStoreAlertsRow()),
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('Improve store alerts'), findsOneWidget);
    expect(find.text('On'), findsNothing);
    expect(find.text('Off'), findsNothing);
  });

  group('the setup question', () {
    SettingsRepository settings() => SettingsRepository(repo);
    test('Share diagnostics switches on, confirms, and records it', () async {
      await chooseDiagnostics(settings(), 'u1', true);
      expect(calls.map((c) => c.method), [
        'diagnostics.setSharing',
        'diagnostics.configure',
      ]);
      expect(calls.first.arguments, {'enabled': true});
      expect(calls.last.arguments['disclosureAction'], 'continue_with');
      expect(await settings().getDiagnosticsSharing('u1'), isTrue);
    });

    test('Not now is an explicit off, recorded', () async {
      await chooseDiagnostics(settings(), 'u1', false);
      expect(calls.single.method, 'diagnostics.setSharing');
      expect(calls.single.arguments, {'enabled': false});
      expect(await settings().getDiagnosticsSharing('u1'), isFalse);
    });

    test('is owed only to a new install that has not answered', () async {
      final s = SettingsRepository(_FakeRepo());
      expect(await diagnosticsChoicePending(s, 'u1'), isFalse);
      await s.setSetupPending('u1', true);
      expect(await diagnosticsChoicePending(s, 'u1'), isTrue);
      await s.setDiagnosticsSharing('u1', false);
      expect(await diagnosticsChoicePending(s, 'u1'), isFalse);
    });
  });
}

class _User extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}

class _FakeRepo implements DataRepository {
  final values = <String, String>{};
  @override
  Future<String?> getSetting(String userId, String key) async => values[key];
  @override
  Future<void> setSetting(String userId, String key, String value) async =>
      values[key] = value;
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
