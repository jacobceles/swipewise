import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
import 'package:material_ui/material_ui.dart';
// ignore: depend_on_referenced_packages
import 'package:permission_handler_platform_interface/permission_handler_platform_interface.dart';
import 'package:swipewise/nearby/nearby_permission_gate.dart';

/// The rule every "Allow" / "Fix" tap follows on Android: a first
/// "Don't allow" is asked again; only a permanent denial, where Android
/// won't show its dialog, goes to Settings.
void main() {
  late _Perms perms;
  late _Location location;
  late PermissionHandlerPlatform originalPerms;
  late GeolocatorPlatform originalLocation;

  setUp(() {
    originalPerms = PermissionHandlerPlatform.instance;
    originalLocation = GeolocatorPlatform.instance;
    perms = _Perms();
    location = _Location();
    PermissionHandlerPlatform.instance = perms;
    GeolocatorPlatform.instance = location;
  });

  tearDown(() {
    PermissionHandlerPlatform.instance = originalPerms;
    GeolocatorPlatform.instance = originalLocation;
  });

  group('notifications', () {
    test('first denial: asks again, no Settings', () async {
      perms.status = PermissionStatus.denied;
      perms.afterRequest = PermissionStatus.denied;
      await NearbyPermissionGate.allowNotifications();
      expect(perms.requests, 1);
      expect(perms.settingsOpened, 0);
    });

    test('a "Don\'t allow" that just made it permanent: no Settings', () async {
      perms.status = PermissionStatus.denied;
      perms.afterRequest = PermissionStatus.permanentlyDenied;
      await NearbyPermissionGate.allowNotifications();
      expect(perms.requests, 1);
      expect(perms.settingsOpened, 0);
    });

    test('permanently denied: Settings, no dialog', () async {
      perms.status = PermissionStatus.permanentlyDenied;
      await NearbyPermissionGate.allowNotifications();
      expect(perms.requests, 0);
      expect(perms.settingsOpened, 1);
    });
  });

  group('location', () {
    Future<BuildContext> contextOf(WidgetTester tester) async {
      await tester.pumpWidget(const MaterialApp(home: SizedBox()));
      return tester.element(find.byType(SizedBox));
    }

    testWidgets('first denial: asks again, no Settings', (tester) async {
      final context = await contextOf(tester);
      location.permission = LocationPermission.denied;
      location.afterRequest = LocationPermission.denied;
      await NearbyPermissionGate.allowLocation(context);
      expect(location.requests, 1);
      expect(perms.settingsOpened, 0);
    });

    testWidgets('denied forever: Settings, no dialog', (tester) async {
      final context = await contextOf(tester);
      location.permission = LocationPermission.deniedForever;
      await NearbyPermissionGate.allowLocation(context);
      expect(location.requests, 0);
      expect(perms.settingsOpened, 1);
    });

    testWidgets('approximate only: Settings, where precise is switched on', (
      tester,
    ) async {
      final context = await contextOf(tester);
      location.permission = LocationPermission.whileInUse;
      location.accuracy = LocationAccuracyStatus.reduced;
      await NearbyPermissionGate.allowLocation(context);
      expect(location.requests, 0);
      expect(perms.settingsOpened, 1);
    });
  });
}

class _Perms extends PermissionHandlerPlatform {
  PermissionStatus status = PermissionStatus.denied;
  PermissionStatus afterRequest = PermissionStatus.granted;
  int requests = 0;
  int settingsOpened = 0;

  @override
  Future<PermissionStatus> checkPermissionStatus(Permission permission) async =>
      status;

  @override
  Future<Map<Permission, PermissionStatus>> requestPermissions(
    List<Permission> permissions,
  ) async {
    requests++;
    status = afterRequest;
    return {for (final p in permissions) p: afterRequest};
  }

  @override
  Future<bool> openAppSettings() async {
    settingsOpened++;
    return true;
  }
}

class _Location extends GeolocatorPlatform {
  LocationPermission permission = LocationPermission.denied;
  LocationPermission afterRequest = LocationPermission.whileInUse;
  LocationAccuracyStatus accuracy = LocationAccuracyStatus.precise;
  int requests = 0;

  @override
  Future<LocationPermission> checkPermission() async => permission;

  @override
  Future<LocationPermission> requestPermission() async {
    requests++;
    return permission = afterRequest;
  }

  @override
  Future<LocationAccuracyStatus> getLocationAccuracy() async => accuracy;
}
