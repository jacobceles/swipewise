import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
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

  test('askBattery opens Settings and requests nothing', () async {
    await NearbyPermissionGate.askBattery();
    expect(native, contains('openBatterySettings'));
    expect(requested, isEmpty);
  });

  test('requestReliability opens one Settings page per tap', () async {
    alarmsGranted = false;
    await NearbyPermissionGate.requestReliability();
    expect(requested, [Permission.scheduleExactAlarm.value]);
    expect(native, isNot(contains('openBatterySettings')));

    alarmsGranted = true;
    requested.clear();
    await NearbyPermissionGate.requestReliability();
    expect(requested, isEmpty);
    expect(native.where((m) => m == 'openBatterySettings'), hasLength(1));

    ignoring = true;
    native.clear();
    await NearbyPermissionGate.requestReliability();
    expect(native, isNot(contains('openBatterySettings')));
  });
}
