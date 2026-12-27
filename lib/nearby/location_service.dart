import 'dart:async';

import 'package:geolocator/geolocator.dart';

import '../util/logger.dart';
import 'diagnostics_state.dart';

bool isAlwaysAllowed(LocationPermission p) => p == LocationPermission.always;

bool isAtLeastWhileInUse(LocationPermission p) =>
    p == LocationPermission.whileInUse || p == LocationPermission.always;

class LocationDenied implements Exception {
  final bool permanent;
  LocationDenied({required this.permanent});
  @override
  String toString() => permanent
      ? 'Location permission permanently denied. Enable in system settings.'
      : 'Location permission denied.';
}

class LocationServiceDisabled implements Exception {
  @override
  String toString() => 'Location services are turned off on this device.';
}

/// Where the phone was, how far off that may be in meters (infinity when Android
/// doesn't say), and when.
typedef PhonePosition = ({
  double lat,
  double lng,
  double accuracyM,
  DateTime at,
});

class LocationService {
  LocationService({this.onFix});

  /// Told of every position [getOneShot] gets, with when it was measured.
  final void Function(PhonePosition)? onFix;

  /// A last-known fix older than this is too stale to register area-level
  /// geofences around: a dense boundary is only 150 m, which a minute of
  /// driving crosses. RC1 froze a Nevada fix (39.696,-119.441) across five
  /// cross-state re-registrations because the fallback had no age bound;
  /// this is that bound.
  static const Duration maxLastKnownAge = Duration(seconds: 60);

  /// How far ahead of the phone's clock a fix may be stamped: GPS keeps its own
  /// time, and the two are rarely equal to the second.
  static const Duration clockTolerance = Duration(seconds: 5);

  /// How long ago a position was measured: the one place that decides whether
  /// its time can be trusted. Null when it can't, because it lies in the
  /// future (the phone's clock is behind, or was set back): read as newest, it
  /// would win over every real fix until the clock catches up.
  static Duration? fixAge(DateTime measuredAt, [DateTime? now]) {
    final age = (now ?? DateTime.now()).difference(measuredAt);
    if (!age.isNegative) return age;
    return -age <= clockTolerance ? Duration.zero : null;
  }

  /// Whether [a] was measured after [b]. One without a trusted time ([fixAge])
  /// is newer than nothing, and gives way to any that has one.
  static bool newer(PhonePosition a, PhonePosition b) {
    final now = DateTime.now();
    return fixAge(a.at, now) != null &&
        (fixAge(b.at, now) == null || a.at.isAfter(b.at));
  }

  /// [p] as the app keeps it: the one place that reads what Android left open.
  /// An unknown accuracy (0) is as rough as can be. A time that can't be trusted
  /// ([fixAge]) is now if [p] was [justMeasured], else the position is no use:
  /// null.
  static PhonePosition? _read(Position p, {bool justMeasured = false}) {
    final trusted = fixAge(p.timestamp) != null;
    if (!trusted && !justMeasured) return null;
    return (
      lat: p.latitude,
      lng: p.longitude,
      accuracyM: p.accuracy > 0 ? p.accuracy : double.infinity,
      at: trusted ? p.timestamp : DateTime.now(),
    );
  }

  /// How the last [getOneShot] got its fix, for the registration
  /// diagnostics only; null when that call never reached the GPS.
  DiagnosticsRegistrationFix? lastFix;

  /// Current location grant. `always` is the only state where background
  /// geofences fire; `whileInUse` silently doesn't — the signal the beacon
  /// reports.
  Future<LocationPermission> currentPermission() =>
      Geolocator.checkPermission();

  /// The roughest fix an area search may move the store alerts to. Rougher, it
  /// can name a place the phone never was (2026-12-23).
  static const double maxSearchAccuracyM = 100;

  /// Never shows Android's dialog: a missing grant throws [LocationDenied].
  /// Only `NearbyPermissionGate` asks, after its disclosure.
  ///
  /// With [sharp], a fix rougher than [maxSearchAccuracyM] is retried once at
  /// high accuracy; the sharper one is returned, so check its `accuracyM`.
  Future<({double lat, double lng, double accuracyM})> getOneShot({
    bool sharp = false,
  }) async {
    lastFix = null;
    if (!await Geolocator.isLocationServiceEnabled()) {
      throw LocationServiceDisabled();
    }
    final perm = await Geolocator.checkPermission();
    if (perm == LocationPermission.deniedForever) {
      throw LocationDenied(permanent: true);
    }
    if (perm == LocationPermission.denied) {
      throw LocationDenied(permanent: false);
    }
    lastFix = DiagnosticsRegistrationFix.failed;
    ({double lat, double lng, double accuracyM})? rough;
    try {
      final fix = _fix(
        await Geolocator.getCurrentPosition(
          locationSettings: const LocationSettings(
            accuracy: LocationAccuracy.medium,
            timeLimit: Duration(seconds: 10),
          ),
        ),
      );
      lastFix = DiagnosticsRegistrationFix.fresh;
      if (!sharp || fix.accuracyM <= maxSearchAccuracyM) return fix;
      rough = fix;
    } on TimeoutException {
      // Cold-GPS fixes routinely exceed 10 s in a Doze-throttled background
      // isolate. A *recent* last-known position is good enough to register
      // area-level geofences, so fall back to it — but only if it is recent.
      final last = await lastKnown();
      final age = last == null ? null : fixAge(last.at);
      final fresh = last != null && age != null && age <= maxLastKnownAge;
      _reportFallback(fresh: fresh, age: age);
      if (fresh) {
        final fix = _tell(last);
        lastFix = DiagnosticsRegistrationFix.lastKnownUnder60s;
        if (!sharp || fix.accuracyM <= maxSearchAccuracyM) return fix;
        rough = fix;
      }
      // Stale or absent last-known fix: do NOT register around a point the
      // user may have driven far past.
    }
    // Retry once for a real fix — high accuracy + a longer budget gives cold
    // GPS a genuine chance — and if that also fails with nothing in hand, let it
    // throw so the worker retries rather than freezing the fence set on the
    // wrong town.
    try {
      final retry = _fix(
        await Geolocator.getCurrentPosition(
          locationSettings: const LocationSettings(
            accuracy: LocationAccuracy.high,
            timeLimit: Duration(seconds: 30),
          ),
        ),
      );
      if (rough != null && rough.accuracyM < retry.accuracyM) return rough;
      lastFix = DiagnosticsRegistrationFix.retry;
      return retry;
    } catch (_) {
      if (rough == null) rethrow;
      return rough;
    }
  }

  ({double lat, double lng, double accuracyM}) _fix(Position p) =>
      _tell(_read(p, justMeasured: true)!);

  ({double lat, double lng, double accuracyM}) _tell(PhonePosition fix) {
    onFix?.call(fix);
    return (lat: fix.lat, lng: fix.lng, accuracyM: fix.accuracyM);
  }

  /// Where the phone was up to [maxAge] ago, without waiting. Null when that
  /// is unknown, or when location is off or not allowed ([getOneShot] says
  /// which).
  Future<PhonePosition?> recent(Duration maxAge) async {
    try {
      if (!await Geolocator.isLocationServiceEnabled()) return null;
      if (!isAtLeastWhileInUse(await currentPermission())) return null;
      final last = await lastKnown();
      final age = last == null ? null : fixAge(last.at);
      return age == null || age > maxAge ? null : last;
    } catch (_) {
      return null;
    }
  }

  /// Raw OS last-known fix — no age bound, no fallback/retry logic. Null when
  /// the OS has none, or none of a known age ([fixAge]), or doesn't answer: it
  /// has it at hand, so waiting longer brings nothing.
  Future<PhonePosition?> lastKnown() async {
    final p = await Geolocator.getLastKnownPosition().timeout(
      const Duration(seconds: 2),
      onTimeout: () => null,
    );
    return p == null ? null : _read(p);
  }

  /// Logs whether the last-known fallback (RC1) was fresh or stale, so a
  /// frozen fix reappearing across re-registrations shows in the logs.
  void _reportFallback({required bool fresh, Duration? age}) {
    final ageMin = age == null
        ? 'none'
        : (age.inSeconds / 60).toStringAsFixed(1);
    final label = age == null
        ? 'no last-known fix of a known age'
        : fresh
        ? 'fix fresh age=${ageMin}m'
        : 'fix stale age=${ageMin}m';
    Log.w('location', 'getOneShot timeout; $label');
  }
}
