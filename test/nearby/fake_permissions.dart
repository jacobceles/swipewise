import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
// ignore: depend_on_referenced_packages
import 'package:permission_handler_platform_interface/permission_handler_platform_interface.dart';

/// Android's permission plugins, faked. Installs both and puts the real ones
/// back when the test ends.
({FakePermissions perms, FakeLocation location}) fakePermissions() {
  final perms = PermissionHandlerPlatform.instance;
  final location = GeolocatorPlatform.instance;
  addTearDown(() {
    PermissionHandlerPlatform.instance = perms;
    GeolocatorPlatform.instance = location;
  });
  final fakes = (perms: FakePermissions(), location: FakeLocation());
  PermissionHandlerPlatform.instance = fakes.perms;
  GeolocatorPlatform.instance = fakes.location;
  return fakes;
}

class FakePermissions extends PermissionHandlerPlatform {
  PermissionStatus status = PermissionStatus.denied;
  PermissionStatus afterRequest = PermissionStatus.granted;
  int requests = 0;
  int settingsOpened = 0;

  /// Holds a request open until completed, as the user does. Null: at once.
  Completer<void>? answer;

  /// Refuses a request while one is running, as Android's plugin does.
  bool refuses = false;

  @override
  Future<PermissionStatus> checkPermissionStatus(Permission permission) async =>
      status;

  @override
  Future<Map<Permission, PermissionStatus>> requestPermissions(
    List<Permission> permissions,
  ) async {
    if (refuses) {
      throw PlatformException(code: 'PermissionHandler.PermissionManager');
    }
    requests++;
    await answer?.future;
    status = afterRequest;
    return {for (final p in permissions) p: afterRequest};
  }

  @override
  Future<bool> openAppSettings() async {
    settingsOpened++;
    return true;
  }
}

class FakeLocation extends GeolocatorPlatform {
  LocationPermission permission = LocationPermission.denied;
  LocationPermission afterRequest = LocationPermission.whileInUse;
  LocationAccuracyStatus accuracy = LocationAccuracyStatus.precise;
  int requests = 0;

  /// Refuses a request, as Geolocator does while one is running.
  bool refuses = false;

  @override
  Future<LocationPermission> checkPermission() async => permission;

  @override
  Future<LocationPermission> requestPermission() async {
    if (refuses) throw const PermissionRequestInProgressException(null);
    requests++;
    return permission = afterRequest;
  }

  @override
  Future<LocationAccuracyStatus> getLocationAccuracy() async => accuracy;
}
