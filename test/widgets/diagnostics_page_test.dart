import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/settings_repository.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/screens/profile/about_page.dart';
import 'package:swipewise/screens/profile/diagnostics_page.dart';
import 'package:swipewise/theme/app_theme.dart';

void main() {
  const channel = MethodChannel('com.appsoflife/geofence');
  final calls = <MethodCall>[];
  var sharing = false;
  var unavailable = false;
  late _FakeRepo repo;
  Map<String, Object> state() => {
    'sharingPreference': sharing,
    'disclosureRequired': true,
    'effectiveCollection': false,
    'blockedReason': sharing ? 'disclosure' : 'off',
    'pendingReports': 0,
    'deletionReceipts': 1,
    'uploadStatus': 'idle',
    'deletionStatus': 'idle',
  };
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);
  setUp(() {
    calls.clear();
    sharing = false;
    unavailable = false;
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
    expect(
      tester.widget<SwitchListTile>(find.byType(SwitchListTile)).value,
      isFalse,
    );
    expect(find.text('Automatic recording disabled: off.'), findsOneWidget);
  });

  testWidgets(
    'native failures are visible, never shown as enabled or delivered',
    (tester) async {
      unavailable = true;
      await openPage(tester);
      expect(find.textContaining('Diagnostics unavailable.'), findsOneWidget);
      expect(find.byType(SwitchListTile), findsNothing);
      expect(find.text('Automatic recording enabled.'), findsNothing);
    },
  );

  testWidgets('delete sent remains usable while sharing is off', (
    tester,
  ) async {
    await openPage(tester);
    await tester.ensureVisible(find.text('Delete sent diagnostics'));
    await tester.tap(find.text('Delete sent diagnostics'));
    await tester.pumpAndSettle();
    expect(calls.last.method, 'diagnostics.deleteSent');
    expect(sharing, isFalse);
  });

  testWidgets(
    'one-shot report requires explicit submit and leaves sharing off',
    (tester) async {
      await openPage(tester);
      await tester.scrollUntilVisible(find.text('Report issue'), 300);
      await tester.tap(find.text('Report issue'));
      await tester.pumpAndSettle();
      expect(
        calls.where((c) => c.method == 'diagnostics.reportIssue'),
        isEmpty,
      );
      await tester.tap(find.text('Send issue report'));
      await tester.pumpAndSettle();
      expect(calls.last.method, 'diagnostics.reportIssue');
      expect(calls.last.arguments, {
        'label': 'missed',
        'arrivalOffsetBucket': 'unknown',
        'authorizeOneShot': true,
      });
      expect(sharing, isFalse);
    },
  );

  testWidgets('switching sharing on confirms it without a prompt', (
    tester,
  ) async {
    await openPage(tester);
    calls.clear();
    await tester.tap(find.byType(SwitchListTile));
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
    await tester.tap(find.byType(SwitchListTile));
    await tester.pumpAndSettle();
    expect(repo.values['diagnostics_sharing'], 'on');
    await tester.tap(find.byType(SwitchListTile));
    await tester.pumpAndSettle();
    expect(repo.values['diagnostics_sharing'], 'off');
    expect(calls.last.method, 'diagnostics.setSharing');
    expect(calls.last.arguments, {'enabled': false});
  });

  testWidgets("Settings explains what's shared and links the policy", (
    tester,
  ) async {
    await openPage(tester);
    expect(find.text(diagnosticsDescription), findsOneWidget);
    expect(find.textContaining('14 days'), findsNothing);
    expect(find.text('Privacy policy'), findsOneWidget);
    expect(
      AboutPage.privacyPolicy.toString(),
      'https://jacobcelestine.com/swipewise/privacy_policy.html',
    );
    expect(find.text(diagnosticsShared), findsNothing);
    await tester.tap(find.text("What's shared"));
    await tester.pumpAndSettle();
    expect(find.text(diagnosticsShared), findsOneWidget);
    expect(find.text(diagnosticsNeverShared), findsOneWidget);
    expect(find.textContaining('48 hours'), findsOneWidget);
    expect(find.textContaining('90 days'), findsOneWidget);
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
