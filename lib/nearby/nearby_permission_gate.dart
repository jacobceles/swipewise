import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:geolocator/geolocator.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:permission_handler/permission_handler.dart';

import '../util/logger.dart';
import '../widgets/disclosure.dart';
import 'geofence_channel.dart';
import 'location_service.dart';

/// Every OS permission store alerts need, asked one at a time.
///
/// The first-run setup flow (`lib/screens/onboarding/setup_flow.dart`) calls
/// these from its own screens, each of which explains the ask right before
/// Android's dialog; the Stores tab and Profile call the same functions. This
/// is the only file that may ask Android for a permission, and it shows Play's
/// disclosure before every location or physical activity request
/// (`test/nearby/permission_requests_test.dart`). They replaced `ensureAll`, which fired four OS dialogs
/// back to back on the first Home paint with no explanation but one.
///
/// **Location is asked through Geolocator, never `permission_handler`.** The
/// Stores tab requests foreground location through Geolocator too; if the two
/// plugins' requests overlap, the OS silently nulls one of them. The setup flow
/// holds `permissionGateCompleteProvider` while it is on screen, so the Stores
/// tab and geofence registration stay idle until it is done.
enum AskResult { granted, denied, blocked }

/// What Android has granted, read fresh whenever the flow needs to decide.
class Perms {
  const Perms({
    this.notifications = false,
    this.notificationsBlocked = false,
    this.location = false,
    this.locationBlocked = false,
    this.preciseLocation = true,
    this.always = false,
    this.activity = false,
    this.alarms = false,
    this.battery = false,
  });

  final bool notifications;
  final bool notificationsBlocked;
  final bool location;
  final bool locationBlocked;
  final bool preciseLocation;
  final bool always;
  final bool activity;
  final bool alarms;
  final bool battery;

  /// A store alert can reach the user only with notifications, precise
  /// location, and background ("all the time") access.
  bool get alertsOn => notifications && preciseLocation && always;

  static Future<Perms> read() async {
    final n = await Permission.notification.status;
    final loc = await Geolocator.checkPermission();
    final hasLoc =
        loc == LocationPermission.whileInUse ||
        loc == LocationPermission.always;
    var precise = true;
    if (hasLoc) {
      try {
        precise =
            await Geolocator.getLocationAccuracy() !=
            LocationAccuracyStatus.reduced;
      } catch (_) {
        precise = true;
      }
    }
    return Perms(
      notifications: n.isGranted,
      notificationsBlocked: n.isPermanentlyDenied,
      location: hasLoc && precise,
      locationBlocked:
          loc == LocationPermission.deniedForever || (hasLoc && !precise),
      preciseLocation: precise,
      always: (await Permission.locationAlways.status).isGranted && precise,
      activity: (await Permission.activityRecognition.status).isGranted,
      alarms: (await Permission.scheduleExactAlarm.status).isGranted,
      battery: await GeofenceChannel.isIgnoringBatteryOptimizations(),
    );
  }
}

class NearbyPermissionGate {
  static final _requests =
      <Permission, ({Future<PermissionStatus> answer, DateTime at})>{};

  /// How long a second tap counts as a double tap. Not until the answer comes:
  /// when Android cancels its dialog, permission_handler never answers, and the
  /// row would stay dead until a restart.
  @visibleForTesting
  static Duration doubleTap = const Duration(seconds: 2);

  /// Asks Android. A double tap shares the running request: permission_handler
  /// throws on a second one.
  static Future<PermissionStatus> _request(Permission permission) {
    final running = _requests[permission];
    if (running != null && DateTime.now().difference(running.at) < doubleTap) {
      return running.answer;
    }
    final answer = _ask(permission);
    _requests[permission] = (answer: answer, at: DateTime.now());
    return answer.whenComplete(() {
      if (identical(_requests[permission]?.answer, answer)) {
        _requests.remove(permission);
      }
    });
  }

  /// permission_handler also refuses while another permission's request runs
  /// (two rows tapped at once): that tap changes nothing, and the next one asks.
  static Future<PermissionStatus> _ask(Permission permission) async {
    try {
      return await permission.request();
    } on PlatformException catch (e) {
      Log.w('permissions', '$permission not asked', e);
      return permission.status;
    }
  }

  /// Notifications (POST_NOTIFICATIONS, Android 13+). [AskResult.blocked]
  /// when Android won't show its dialog any more: Settings is the only way.
  static Future<AskResult> askNotifications() async {
    final before = await Permission.notification.status;
    if (before.isGranted) return AskResult.granted;
    if (before.isPermanentlyDenied) return AskResult.blocked;
    final after = await _request(Permission.notification);
    Log.i('permissions', 'Notifications: before=$before → after=$after');
    if (after.isGranted) return AskResult.granted;
    return after.isPermanentlyDenied ? AskResult.blocked : AskResult.denied;
  }

  /// What an "Allow" tap outside the setup flow does for notifications.
  /// Android asks again after a first "Don't allow", so so do we; only once it
  /// won't show its dialog any more (permanently denied) is Settings the way.
  static Future<void> allowNotifications() async {
    if ((await Permission.notification.status).isPermanentlyDenied) {
      await openAppSettings();
      return;
    }
    await askNotifications();
  }

  /// The same for location, then precise, then "Allow all the time".
  static Future<void> allowLocation(BuildContext context) async {
    if (!await allowForegroundLocation(context) || !context.mounted) return;
    var precise = true;
    try {
      precise =
          await Geolocator.getLocationAccuracy() !=
          LocationAccuracyStatus.reduced;
    } catch (_) {}
    if (!context.mounted) return;
    if (precise) {
      await askLocationAlways(context);
    } else {
      // Approximate is a grant, but only Settings switches it to precise.
      await _openLocationSettings(context);
    }
  }

  /// An "Allow" tap for "While using the app" only, all the Stores list needs.
  /// True once it is granted.
  static Future<bool> allowForegroundLocation(BuildContext context) async {
    if (await Geolocator.checkPermission() ==
        LocationPermission.deniedForever) {
      if (context.mounted) await _openLocationSettings(context);
      return false;
    }
    if (!context.mounted) return false;
    return await askLocation(context) == AskResult.granted;
  }

  /// Settings is where a blocked location request is granted, so it needs the
  /// disclosure like any other request.
  static Future<void> _openLocationSettings(BuildContext context) async {
    if (await _agreesToLocation(context)) await openAppSettings();
  }

  /// Foreground location ("While using the app"), after the disclosure.
  ///
  /// [disclosedOnScreen]: the setup flow only, whose location screens are the
  /// disclosure and whose "Agree" button is the consent. Every other caller
  /// gets the dialog, so a new one can't skip it.
  static Future<AskResult> askLocation(
    BuildContext context, {
    bool disclosedOnScreen = false,
  }) async {
    final before = await Geolocator.checkPermission();
    if (isAtLeastWhileInUse(before)) return AskResult.granted;
    if (before == LocationPermission.deniedForever) return AskResult.blocked;
    if (!disclosedOnScreen &&
        !(context.mounted && await _agreesToLocation(context))) {
      return AskResult.denied;
    }
    LocationPermission after;
    try {
      after = await Geolocator.requestPermission();
    } on PermissionRequestInProgressException catch (e) {
      // As in [_ask]: this tap changes nothing, and the next one asks.
      Log.w('permissions', 'Location not asked', e);
      after = await Geolocator.checkPermission();
    }
    Log.i(
      'permissions',
      'Location (Geolocator): before=$before → after=$after',
    );
    if (isAtLeastWhileInUse(after)) {
      if (await Geolocator.getLocationAccuracy() ==
          LocationAccuracyStatus.reduced) {
        Log.w(
          'permissions',
          'location granted as Approximate (reduced accuracy); '
              'geofencing needs Precise',
        );
      }
      return AskResult.granted;
    }
    return after == LocationPermission.deniedForever
        ? AskResult.blocked
        : AskResult.denied;
  }

  /// Background location ("Allow all the time"), after the disclosure:
  /// Android 10 shows its dialog, Android 11+ opens the app's location page in
  /// Settings. False without foreground location, which Android needs first.
  /// [disclosedOnScreen] as for [askLocation].
  static Future<bool> askLocationAlways(
    BuildContext context, {
    bool disclosedOnScreen = false,
  }) async {
    final before = await Permission.locationAlways.status;
    if (before.isGranted) return true;
    if (!isAtLeastWhileInUse(await Geolocator.checkPermission())) {
      Log.w('permissions', 'background location needs foreground first');
      return false;
    }
    if (!disclosedOnScreen &&
        !(context.mounted && await _agreesToLocation(context))) {
      return false;
    }
    final after = await _request(Permission.locationAlways);
    Log.i('permissions', 'Background location: before=$before → after=$after');
    return after.isGranted;
  }

  /// Physical activity and steps: tell driving from walking, so a store passed
  /// in the car doesn't alert. Google lists it as health data, which needs its own
  /// prominent disclosure, so it is explained before every request.
  static Future<bool> askActivity(BuildContext context) async {
    final before = await Permission.activityRecognition.status;
    if (before.isGranted) return true;
    if (!context.mounted ||
        !await _agrees(
          context,
          const DisclosureDialog(
            icon: LucideIcons.footprints,
            title: activityTitle,
            lead: activityCollect,
            points: activityPoints,
          ),
        )) {
      return false;
    }
    if (before.isPermanentlyDenied) {
      await openAppSettings();
      final granted = (await Permission.activityRecognition.status).isGranted;
      if (granted) unawaited(GeofenceChannel.startActivityUpdates());
      return granted;
    }
    final after = await _request(Permission.activityRecognition);
    Log.i('permissions', 'Physical activity: before=$before → after=$after');
    if (after.isGranted) unawaited(GeofenceChannel.startActivityUpdates());
    return after.isGranted;
  }

  static Future<bool> askExactAlarms() async {
    final after = await _request(Permission.scheduleExactAlarm);
    Log.i('permissions', 'Exact alarms → $after');
    return after.isGranted;
  }

  /// Opens SwipeWise's battery page in Settings: the app holds no
  /// REQUEST_IGNORE_BATTERY_OPTIMIZATIONS. Android keeps the page with
  /// "Unrestricted" on it private, one tap further, behind a row whose switch
  /// is already on — so say what to tap first. The result is read again when
  /// the user comes back (the screens refresh on resume).
  static Future<bool> askBattery(BuildContext context) async {
    final go = await _agrees(
      context,
      const DisclosureDialog(
        icon: LucideIcons.batteryCharging,
        title: 'Set battery to Unrestricted',
        lead: 'Android only lets you change this in Settings. There:',
        points: [
          (
            LucideIcons.pointer,
            'Turn on “Allow background usage” if it is off, then tap those '
                'words, not the switch',
          ),
          (LucideIcons.circleCheck, 'Choose “Unrestricted”, then come back'),
        ],
        note:
            'Looks different? Open “Battery” if you see it, then choose '
            '“Unrestricted” or “No restrictions”.',
        accept: 'Open Settings',
      ),
    );
    if (go) await GeofenceChannel.openBatterySettings();
    return GeofenceChannel.isIgnoringBatteryOptimizations();
  }

  /// Play's prominent disclosure for location, worded once and shown before
  /// every request: on the setup flow's location screens, and as a dialog
  /// everywhere else.
  ///
  /// Google's User Data and Location Permissions policies set the shape: it has
  /// to name the data ("location"), say it is collected in the background ("even
  /// when the app is closed or not in use"), say what the feature is, sit
  /// outside the privacy policy, come immediately before the request, and need
  /// an affirmative tap. Rejections are common and cost a review cycle each
  /// (2026-12-21: Android's first location prompt came before it), so keep it
  /// close to Google's own phrasing. It must match the hosted privacy policy
  /// and Play's Data safety form (Precise, shared with Google Places); change
  /// them together.
  static const disclosureTitle =
      'SwipeWise uses your location in the background';
  static const disclosureCollect =
      'SwipeWise collects location data in the background to send you store '
      'alerts — even when the app is closed or not in use.';
  static const disclosurePoints = <DisclosurePoint>[
    (
      LucideIcons.store,
      "Used to find stores near you and to tell when you're in one",
    ),
    (
      LucideIcons.send,
      'Sent to Google Places to look up stores, rounded to about 11 metres',
    ),
    (LucideIcons.eyeOff, 'SwipeWise does not keep a location history'),
  ];

  /// The same rules for physical activity and the step counter.
  static const activityTitle =
      'SwipeWise uses your physical activity and steps';
  static const activityCollect =
      'SwipeWise collects physical activity data — whether you are still, '
      'walking or in a vehicle, and your step count — to tell arriving at a '
      'store from driving past, even when the app is closed or not in use.';
  static const activityPoints = <DisclosurePoint>[
    (
      LucideIcons.footprints,
      'Steps are read only while the app checks for store alerts, and step '
          'counts never leave your phone',
    ),
    (
      LucideIcons.smartphone,
      'Your phone keeps only the latest readings, no history',
    ),
    (
      LucideIcons.fileText,
      'If you share alert reports, they say whether you were still, walking '
          'or in a vehicle at each alert check',
    ),
  ];

  /// Requests the first missing background-reliability grant, one Settings
  /// page per tap:
  ///
  ///   1. Exact alarms (SCHEDULE_EXACT_ALARM) — denied by default on
  ///      Android 14+; powers the deterministic app-side dwell timers.
  ///      Routes through the system "Alarms & reminders" settings page.
  ///   2. Unrestricted battery — opens SwipeWise's battery page in Settings
  ///      ([askBattery]). Keeps OEM battery managers from killing the geofence
  ///      receivers, the top real-world cause of silently missed store alerts.
  ///
  /// Triggered by the Stores-view reliability banner, which detects the
  /// missing grants and re-checks after this returns. The banner press is
  /// the opt-in; only battery adds a dialog, to say what to tap.
  ///
  /// A double tap is caught by what it opens: [_request] and the dialog.
  static Future<void> requestReliability(BuildContext context) async {
    final alarmBefore = await Permission.scheduleExactAlarm.status;
    if (!alarmBefore.isGranted) {
      final after = await _request(Permission.scheduleExactAlarm);
      Log.i('permissions', 'Exact alarms: before=$alarmBefore → after=$after');
      return;
    }
    if (!await GeofenceChannel.isIgnoringBatteryOptimizations() &&
        context.mounted) {
      await askBattery(context);
    }
  }

  static Future<bool> _agreesToLocation(BuildContext context) => _agrees(
    context,
    const DisclosureDialog(
      icon: LucideIcons.mapPin,
      title: disclosureTitle,
      lead: disclosureCollect,
      points: disclosurePoints,
      note: "Without this the app still works; you'll just miss the alerts.",
    ),
  );

  static bool _dialogOpen = false;

  /// Only "Agree" is consent: a tap outside does nothing and Back declines.
  /// One dialog at a time: a call while one is open is not agreed.
  static Future<bool> _agrees(
    BuildContext context,
    DisclosureDialog dialog,
  ) async {
    if (_dialogOpen) return false;
    _dialogOpen = true;
    final bool? agreed;
    try {
      agreed = await showDialog<bool>(
        context: context,
        barrierDismissible: false,
        builder: (_) => dialog,
      );
    } finally {
      _dialogOpen = false;
    }
    Log.i(
      'permissions',
      '"${dialog.title}" → ${agreed == true ? 'agreed' : 'declined'}',
    );
    return agreed ?? false;
  }
}
