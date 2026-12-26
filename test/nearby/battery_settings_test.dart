import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:permission_handler/permission_handler.dart';
import 'package:swipewise/nearby/nearby_permission_gate.dart';
import 'package:swipewise/providers/nearby_providers.dart';

/// No REQUEST_IGNORE_BATTERY_OPTIMIZATIONS: the battery state comes from
/// native PowerManager and the switch opens Settings, one page per tap.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const geofence = MethodChannel('com.appsoflife/geofence');
  const permissions = MethodChannel('flutter.baseflow.com/permissions/methods');
  const geolocator = MethodChannel('flutter.baseflow.com/geolocator');

  late List<String> native;
  late List<Object?> requested;
  late bool ignoring;
  late bool alarmsGranted;

  setUp(() {
    native = [];
    requested = [];
    ignoring = false;
    alarmsGranted = true;
    messenger.setMockMethodCallHandler(geofence, (call) async {
      native.add(call.method);
      if (call.method == 'isIgnoringBatteryOptimizations') return ignoring;
      return null;
    });
    messenger.setMockMethodCallHandler(permissions, (call) async {
      if (call.method == 'checkPermissionStatus') {
        if (call.arguments == Permission.scheduleExactAlarm.value) {
          return alarmsGranted ? 1 : 0;
        }
        // permission_handler reports this denied without the manifest entry.
        if (call.arguments == Permission.ignoreBatteryOptimizations.value) {
          return 0;
        }
        return 1;
      }
      if (call.method == 'requestPermissions') {
        final asked = call.arguments as List;
        requested.addAll(asked);
        return {for (final p in asked) p: 0};
      }
      return null;
    });
    messenger.setMockMethodCallHandler(
      geolocator,
      (call) async => switch (call.method) {
        'checkPermission' => 3,
        'getLocationAccuracy' => 1,
        _ => null,
      },
    );
  });

  tearDown(() {
    for (final c in [geofence, permissions, geolocator]) {
      messenger.setMockMethodCallHandler(c, null);
    }
  });

  test(
    'the battery switch reads PowerManager, not permission_handler',
    () async {
      ignoring = true;
      expect((await Perms.read()).battery, isTrue);
      ignoring = false;
      expect((await Perms.read()).battery, isFalse);
    },
  );

  test('the reliability banner reads PowerManager', () async {
    ignoring = true;
    final container = ProviderContainer();
    addTearDown(container.dispose);
    expect(await container.read(reliabilityGrantsProvider.future), isTrue);
  });

  /// Runs [ask] from a button, the way every caller does.
  Future<void> tapAsk(
    WidgetTester tester,
    Future<void> Function(BuildContext) ask,
  ) async {
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => TextButton(
            onPressed: () => ask(context),
            child: const Text('ask'),
          ),
        ),
      ),
    );
    await tester.tap(find.text('ask'));
    await tester.pumpAndSettle();
  }

  testWidgets('askBattery says what to tap, then opens Settings', (
    tester,
  ) async {
    await tapAsk(tester, NearbyPermissionGate.askBattery);
    expect(find.textContaining('“Allow background usage”'), findsOneWidget);
    expect(find.textContaining('Choose “Unrestricted”'), findsOneWidget);
    // Other phones open another page, or name it differently.
    expect(find.textContaining('Open “Battery”'), findsOneWidget);
    expect(find.textContaining('“No restrictions”'), findsOneWidget);
    expect(native, isNot(contains('openBatterySettings')));

    await tester.tap(find.text('Open Settings'));
    await tester.pumpAndSettle();
    expect(native.where((m) => m == 'openBatterySettings'), hasLength(1));
    expect(requested, isEmpty);
  });

  testWidgets('"Not now" opens nothing', (tester) async {
    await tapAsk(tester, NearbyPermissionGate.askBattery);
    await tester.tap(find.text('Not now'));
    await tester.pumpAndSettle();
    expect(native, isNot(contains('openBatterySettings')));
  });

  testWidgets('requestReliability opens one Settings page per tap', (
    tester,
  ) async {
    alarmsGranted = false;
    await tapAsk(tester, NearbyPermissionGate.requestReliability);
    expect(requested, [Permission.scheduleExactAlarm.value]);
    expect(find.text('Open Settings'), findsNothing);
    expect(native, isNot(contains('openBatterySettings')));

    alarmsGranted = true;
    requested.clear();
    await tapAsk(tester, NearbyPermissionGate.requestReliability);
    await tester.tap(find.text('Open Settings'));
    await tester.pumpAndSettle();
    expect(requested, isEmpty);
    expect(native.where((m) => m == 'openBatterySettings'), hasLength(1));

    ignoring = true;
    native.clear();
    await tapAsk(tester, NearbyPermissionGate.requestReliability);
    expect(find.text('Open Settings'), findsNothing);
    expect(native, isNot(contains('openBatterySettings')));
  });

  /// Two taps before the first one's platform calls answer.
  Future<void> tapTwice(
    WidgetTester tester,
    Future<void> Function(BuildContext) ask,
  ) => tapAsk(tester, (context) => Future.wait([ask(context), ask(context)]));

  testWidgets('a double tap on the banner opens one dialog', (tester) async {
    await tapTwice(tester, NearbyPermissionGate.requestReliability);
    expect(find.text('Open Settings'), findsOneWidget);
    await tester.tap(find.text('Not now'));
    await tester.pumpAndSettle();
    expect(find.text('Open Settings'), findsNothing);

    // Closed, so the next tap works.
    await tester.tap(find.text('ask'));
    await tester.pumpAndSettle();
    expect(find.text('Open Settings'), findsOneWidget);
    await tester.tap(find.text('Open Settings'));
    await tester.pumpAndSettle();
    expect(native.where((m) => m == 'openBatterySettings'), hasLength(1));
  });

  testWidgets('a double tap on the banner asks for alarms once', (
    tester,
  ) async {
    alarmsGranted = false;
    await tapTwice(tester, NearbyPermissionGate.requestReliability);
    expect(requested, [Permission.scheduleExactAlarm.value]);
    await tester.tap(find.text('ask'));
    await tester.pumpAndSettle();
    expect(requested, hasLength(2));
  });

  testWidgets('a second dialog is refused while one is open', (tester) async {
    await tapTwice(tester, NearbyPermissionGate.askBattery);
    expect(find.text('Open Settings'), findsOneWidget);
    await tester.tap(find.text('Open Settings'));
    await tester.pumpAndSettle();
    expect(find.text('Open Settings'), findsNothing);
    // The refused one did not count as agreed.
    expect(native.where((m) => m == 'openBatterySettings'), hasLength(1));

    await tester.tap(find.text('ask'));
    await tester.pumpAndSettle();
    expect(find.text('Open Settings'), findsOneWidget);
    await tester.tap(find.text('Not now'));
    await tester.pumpAndSettle();
  });
}
