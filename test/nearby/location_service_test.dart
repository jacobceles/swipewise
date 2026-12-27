import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
import 'package:swipewise/nearby/diagnostics_state.dart';
import 'package:swipewise/nearby/location_service.dart';

/// Programmable [GeolocatorPlatform] stand-in. The platform methods have
/// throwing defaults on the base class, so we only override the handful
/// [LocationService.getOneShot] touches. Because it `extends` (not
/// `implements`) [GeolocatorPlatform], it inherits the base class's private
/// token and so passes `GeolocatorPlatform.instance`'s verification without
/// any mock mixin.
class _FakeGeolocator extends GeolocatorPlatform {
  _FakeGeolocator({
    required this.onGetCurrent,
    this.lastKnown,
    this.permission = LocationPermission.always,
    this.servicesEnabled = true,
  });

  final LocationPermission permission;
  final bool servicesEnabled;
  int requestCalls = 0;

  /// Called for every getCurrentPosition; branch on `accuracy` to distinguish
  /// the first medium attempt from the high-accuracy retry.
  final Future<Position> Function(LocationAccuracy accuracy) onGetCurrent;
  Position? lastKnown;

  /// Android never answers [getLastKnownPosition].
  bool lastKnownHangs = false;

  int currentCalls = 0;
  final List<LocationAccuracy> requestedAccuracies = [];
  final List<Duration?> requestedTimeLimits = [];

  @override
  Future<bool> isLocationServiceEnabled() async => servicesEnabled;

  @override
  Future<LocationPermission> checkPermission() async => permission;

  @override
  Future<LocationPermission> requestPermission() async {
    requestCalls++;
    return LocationPermission.always;
  }

  @override
  Future<Position?> getLastKnownPosition({
    bool forceLocationManager = false,
  }) async => lastKnownHangs ? await Completer<Never>().future : lastKnown;

  @override
  Future<Position> getCurrentPosition({LocationSettings? locationSettings}) {
    currentCalls++;
    final accuracy = locationSettings?.accuracy ?? LocationAccuracy.best;
    requestedAccuracies.add(accuracy);
    requestedTimeLimits.add(locationSettings?.timeLimit);
    return onGetCurrent(accuracy);
  }
}

Position _pos({
  double lat = 10,
  double lng = 20,
  double accuracy = 5,
  required DateTime timestamp,
}) => Position(
  latitude: lat,
  longitude: lng,
  timestamp: timestamp,
  accuracy: accuracy,
  altitude: 0,
  altitudeAccuracy: 0,
  heading: 0,
  headingAccuracy: 0,
  speed: 0,
  speedAccuracy: 0,
);

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  late GeolocatorPlatform original;

  setUp(() => original = GeolocatorPlatform.instance);
  tearDown(() => GeolocatorPlatform.instance = original);

  test('a last-known position that never comes is none', () async {
    final now = DateTime.now();
    final fake = _FakeGeolocator(
      lastKnown: _pos(timestamp: now),
      onGetCurrent: (accuracy) async => accuracy == LocationAccuracy.medium
          ? throw TimeoutException('synthetic')
          : _pos(lat: 3, timestamp: now),
    )..lastKnownHangs = true;
    GeolocatorPlatform.instance = fake;
    final service = LocationService();
    final results = await Future.wait([
      service.getOneShot().then((fix) => fix.lat),
      service.recent(const Duration(minutes: 5)),
      service.lastKnown(),
    ]).timeout(const Duration(seconds: 4));
    expect(results, [3, null, null]);
    expect(service.lastFix, DiagnosticsRegistrationFix.retry);
  });

  test('services off refuses before requesting permission or GPS', () async {
    final fake = _FakeGeolocator(
      servicesEnabled: false,
      onGetCurrent: (_) async => _pos(timestamp: DateTime.now()),
    );
    GeolocatorPlatform.instance = fake;
    await expectLater(
      LocationService().getOneShot(),
      throwsA(isA<LocationServiceDisabled>()),
    );
    expect(fake.requestCalls, 0);
    expect(fake.currentCalls, 0);
  });

  for (final permanent in [true, false]) {
    test(
      permanent
          ? 'deniedForever never asks again'
          : 'user denial does not start GPS',
      () async {
        final fake = _FakeGeolocator(
          permission: permanent
              ? LocationPermission.deniedForever
              : LocationPermission.denied,
          onGetCurrent: (_) async => _pos(timestamp: DateTime.now()),
        );
        GeolocatorPlatform.instance = fake;
        await expectLater(
          LocationService().getOneShot(),
          throwsA(
            isA<LocationDenied>().having(
              (e) => e.permanent,
              'permanent',
              permanent,
            ),
          ),
        );
        expect(fake.requestCalls, 0);
        expect(fake.currentCalls, 0);
      },
    );
  }

  test('happy path returns the live fix, no fallback', () async {
    final live = _pos(lat: 1, lng: 2, timestamp: DateTime.now());
    final fake = _FakeGeolocator(onGetCurrent: (_) async => live);
    GeolocatorPlatform.instance = fake;

    final fix = await LocationService().getOneShot();

    expect(fix.lat, 1);
    expect(fix.lng, 2);
    expect(fake.currentCalls, 1); // no retry
  });

  test('timeout + FRESH last-known → uses last-known, no retry', () async {
    final fresh = _pos(
      lat: 5,
      lng: 6,
      timestamp: DateTime.now().subtract(const Duration(seconds: 30)),
    );
    final fake = _FakeGeolocator(
      lastKnown: fresh,
      onGetCurrent: (_) => throw TimeoutException('cold gps'),
    );
    GeolocatorPlatform.instance = fake;

    final fix = await LocationService().getOneShot();

    expect(fix.lat, 5);
    expect(fix.lng, 6);
    // Only the initial attempt ran; a fresh fallback must NOT trigger a retry.
    expect(fake.currentCalls, 1);
  });

  test('last-known older than 60 s is not used for registration', () async {
    final minuteOld = _pos(
      lat: 5,
      lng: 6,
      timestamp: DateTime.now().subtract(const Duration(seconds: 90)),
    );
    final retryFix = _pos(lat: 7, lng: 8, timestamp: DateTime.now());
    final fake = _FakeGeolocator(
      lastKnown: minuteOld,
      onGetCurrent: (accuracy) async {
        if (accuracy == LocationAccuracy.high) return retryFix;
        throw TimeoutException('cold gps');
      },
    );
    GeolocatorPlatform.instance = fake;

    final fix = await LocationService().getOneShot();

    expect(fix.lat, 7);
    expect(fake.currentCalls, 2);
  });

  test(
    'a last-known fix stamped in the future has no known age: not used',
    () async {
      final fake = _FakeGeolocator(
        onGetCurrent: (accuracy) => accuracy == LocationAccuracy.high
            ? Future.value(_pos(lat: 1, timestamp: DateTime.now()))
            : Future.error(TimeoutException('cold')),
        lastKnown: _pos(
          lat: 2,
          timestamp: DateTime.now().add(const Duration(hours: 1)),
        ),
      );
      GeolocatorPlatform.instance = fake;
      expect((await LocationService().getOneShot()).lat, 1);
      expect(
        await LocationService().recent(const Duration(minutes: 5)),
        isNull,
      );
    },
  );

  test('timeout + STALE last-known → retries once at high accuracy', () async {
    final stale = _pos(
      lat: 39.696,
      lng: -119.441,
      timestamp: DateTime.now().subtract(const Duration(minutes: 20)),
    );
    final retryFix = _pos(lat: 7, lng: 8, timestamp: DateTime.now());
    final fake = _FakeGeolocator(
      lastKnown: stale,
      onGetCurrent: (accuracy) async {
        if (accuracy == LocationAccuracy.high) return retryFix;
        throw TimeoutException('cold gps');
      },
    );
    GeolocatorPlatform.instance = fake;

    final fix = await LocationService().getOneShot();

    // The stale Nevada point is NOT returned — the retry fix is.
    expect(fix.lat, 7);
    expect(fix.lng, 8);
    expect(fake.currentCalls, 2);
    expect(fake.requestedAccuracies.last, LocationAccuracy.high);
  });

  // 2026-12-23: the area search trusted any location, however rough.
  group('a sharp fix is asked for', () {
    Future<(({double lat, double lng, double accuracyM}), _FakeGeolocator)>
    locate({
      double? first,
      double? lastKnown,
      double? retry,
      bool sharp = true,
    }) async {
      final now = DateTime.now();
      final fake = _FakeGeolocator(
        lastKnown: lastKnown == null
            ? null
            : _pos(lat: 2, accuracy: lastKnown, timestamp: now),
        onGetCurrent: (a) async {
          final (lat, accuracy) = a == LocationAccuracy.high
              ? (3.0, retry)
              : (1.0, first);
          if (accuracy == null) throw TimeoutException('cold gps');
          return _pos(lat: lat, accuracy: accuracy, timestamp: now);
        },
      );
      GeolocatorPlatform.instance = fake;
      return (await LocationService().getOneShot(sharp: sharp), fake);
    }

    test('100 m is sharp enough, with no retry', () async {
      final (fix, fake) = await locate(first: 100);
      expect((fix.lat, fix.accuracyM, fake.currentCalls), (1, 100, 1));
    });

    test('a rough one is retried once, and the sharper is kept', () async {
      final (better, fake) = await locate(first: 101, retry: 12);
      expect((better.lat, better.accuracyM), (3, 12));
      expect(fake.requestedAccuracies, [
        LocationAccuracy.medium,
        LocationAccuracy.high,
      ]);
      final (same, _) = await locate(first: 400, retry: 900);
      expect((same.lat, same.accuracyM), (1, 400));
    });

    test('a rough one is returned as such when the retry finds none', () async {
      expect((await locate(first: 400)).$1.accuracyM, 400);
      expect((await locate(lastKnown: 400)).$1.accuracyM, 400);
    });

    test('a rough last-known one is retried too', () async {
      expect((await locate(lastKnown: 400, retry: 20)).$1.lat, 3);
      expect((await locate(lastKnown: 40, retry: 20)).$1.lat, 2);
    });

    test('a fix without an accuracy counts as rough', () async {
      expect((await locate(first: 0, retry: 20)).$1.lat, 3);
      expect((await locate(first: 0)).$1.accuracyM, double.infinity);
    });

    // The Stores page shows a list now rather than a better one 30 s later.
    test('otherwise any fix is returned at once', () async {
      final (fix, fake) = await locate(first: 900, retry: 5, sharp: false);
      expect((fix.accuracyM, fake.currentCalls), (900, 1));
    });
  });

  // Location is asked for by NearbyPermissionGate, after its disclosure, never
  // by a side effect (2026-10-20: adding the first card popped Android's
  // dialog over Add-a-Card).
  test('a missing grant throws, and never shows the dialog', () async {
    final fake = _FakeGeolocator(
      permission: LocationPermission.denied,
      onGetCurrent: (_) async => _pos(timestamp: DateTime.now()),
    );
    GeolocatorPlatform.instance = fake;

    await expectLater(
      LocationService().getOneShot(),
      throwsA(isA<LocationDenied>()),
    );
    expect(fake.requestCalls, 0);
  });

  test('timeout + STALE last-known + retry also fails → throws', () async {
    final stale = _pos(
      timestamp: DateTime.now().subtract(const Duration(minutes: 20)),
    );
    final fake = _FakeGeolocator(
      lastKnown: stale,
      onGetCurrent: (_) => throw TimeoutException('cold gps'),
    );
    GeolocatorPlatform.instance = fake;

    await expectLater(
      LocationService().getOneShot(),
      throwsA(isA<TimeoutException>()),
    );
    expect(fake.currentCalls, 2); // attempted the retry before giving up
  });

  test('timeout + NO last-known → retries once', () async {
    final retryFix = _pos(lat: 3, lng: 4, timestamp: DateTime.now());
    final fake = _FakeGeolocator(
      lastKnown: null,
      onGetCurrent: (accuracy) async {
        if (accuracy == LocationAccuracy.high) return retryFix;
        throw TimeoutException('cold gps');
      },
    );
    GeolocatorPlatform.instance = fake;

    final fix = await LocationService().getOneShot();

    expect(fix.lat, 3);
    expect(fake.currentCalls, 2);
  });

  test('no last-known and exhausted retry never return coordinates', () async {
    final fake = _FakeGeolocator(
      onGetCurrent: (_) async => throw TimeoutException('no fix'),
    );
    GeolocatorPlatform.instance = fake;

    await expectLater(
      LocationService().getOneShot(),
      throwsA(isA<TimeoutException>()),
    );
    expect(fake.currentCalls, 2);
    expect(fake.requestedAccuracies, [
      LocationAccuracy.medium,
      LocationAccuracy.high,
    ]);
    expect(fake.requestedTimeLimits, [
      const Duration(seconds: 10),
      const Duration(seconds: 30),
    ]);
    expect(fake.requestCalls, 0);
  });

  // Diagnostics: how the registration got its location (v2 README,
  // `registrationFix`), never the fix or its age.
  test('reports how each fix was obtained', () async {
    final now = DateTime.now();
    Future<DiagnosticsRegistrationFix?> sourceOf({
      Position? lastKnown,
      required Future<Position> Function(LocationAccuracy) onGetCurrent,
    }) async {
      GeolocatorPlatform.instance = _FakeGeolocator(
        lastKnown: lastKnown,
        onGetCurrent: onGetCurrent,
      );
      final service = LocationService();
      expect(service.lastFix, isNull);
      try {
        await service.getOneShot();
      } catch (_) {}
      return service.lastFix;
    }

    Future<Position> timeout(LocationAccuracy _) =>
        throw TimeoutException('cold gps');
    Future<Position> retryOk(LocationAccuracy a) async =>
        a == LocationAccuracy.high ? _pos(timestamp: now) : timeout(a);
    expect(
      await sourceOf(onGetCurrent: (_) async => _pos(timestamp: now)),
      DiagnosticsRegistrationFix.fresh,
    );
    expect(
      await sourceOf(
        lastKnown: _pos(timestamp: now.subtract(const Duration(seconds: 30))),
        onGetCurrent: timeout,
      ),
      DiagnosticsRegistrationFix.lastKnownUnder60s,
    );
    expect(
      await sourceOf(
        lastKnown: _pos(timestamp: now.subtract(const Duration(seconds: 90))),
        onGetCurrent: retryOk,
      ),
      DiagnosticsRegistrationFix.retry,
    );
    expect(
      await sourceOf(onGetCurrent: timeout),
      DiagnosticsRegistrationFix.failed,
    );
    expect(
      await sourceOf(onGetCurrent: (_) => throw StateError('gms')),
      DiagnosticsRegistrationFix.failed,
    );
    expect(DiagnosticsRegistrationFix.values.map((f) => f.wireValue), [
      'fresh',
      'last_known_under_60s',
      'retry',
      'failed',
    ]);
  });

  // A run that never reached the GPS must not report the previous run's fix.
  test('a call that stops before the GPS clears the last fix', () async {
    final service = LocationService();
    GeolocatorPlatform.instance = _FakeGeolocator(
      onGetCurrent: (_) async => _pos(timestamp: DateTime.now()),
    );
    await service.getOneShot();
    expect(service.lastFix, DiagnosticsRegistrationFix.fresh);
    GeolocatorPlatform.instance = _FakeGeolocator(
      onGetCurrent: (_) async => _pos(timestamp: DateTime.now()),
      servicesEnabled: false,
    );
    await expectLater(
      service.getOneShot(),
      throwsA(isA<LocationServiceDisabled>()),
    );
    expect(service.lastFix, isNull);
    GeolocatorPlatform.instance = _FakeGeolocator(
      onGetCurrent: (_) async => _pos(timestamp: DateTime.now()),
    );
    await service.getOneShot();
    GeolocatorPlatform.instance = _FakeGeolocator(
      onGetCurrent: (_) async => _pos(timestamp: DateTime.now()),
      permission: LocationPermission.deniedForever,
    );
    await expectLater(service.getOneShot(), throwsA(isA<LocationDenied>()));
    expect(service.lastFix, isNull);
    // After a fresh fix, a GPS failure on the same service reports failed.
    GeolocatorPlatform.instance = _FakeGeolocator(
      onGetCurrent: (_) async => _pos(timestamp: DateTime.now()),
    );
    await service.getOneShot();
    expect(service.lastFix, DiagnosticsRegistrationFix.fresh);
    GeolocatorPlatform.instance = _FakeGeolocator(
      onGetCurrent: (_) => throw StateError('gms'),
    );
    await expectLater(service.getOneShot(), throwsA(isA<StateError>()));
    expect(service.lastFix, DiagnosticsRegistrationFix.failed);
  });
}
