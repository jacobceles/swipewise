import 'package:flutter/foundation.dart';
import 'package:flutter_local_notifications/flutter_local_notifications.dart';
import 'package:timezone/timezone.dart' as tz;

import '../nearby/nearby_permission_gate.dart';
import '../notifications/payment_reminder_service.dart';
import '../util/logger.dart';
import 'offer_models.dart';

/// The two notifications about bank offers.
class OfferNotifications {
  OfferNotifications._();
  static final OfferNotifications instance = OfferNotifications._();

  /// Tags the weekly reminder: other reminder services leave it alone, and
  /// that it is scheduled is the whole setting.
  static const payload = 'offers';

  /// With the login's id behind it.
  static const pausedPayload = 'offers_paused:';

  /// The payload of the notification that was tapped last, until Home took it.
  final opened = ValueNotifier<String?>(null);
  bool _readLaunch = false;

  /// Calls [onOpened] for a tap from now on and for one that came before: it
  /// may have started the app, or reached it while Home wasn't there yet.
  Future<void> listen(void Function() onOpened) async {
    opened.addListener(onOpened);
    if (opened.value == null) {
      await _readLaunchTap();
    } else {
      _readLaunch = true;
      onOpened();
    }
  }

  Future<void> _readLaunchTap() => _quietly(() async {
    if (_readLaunch) return;
    _readLaunch = true;
    final launch = await _plugin.getNotificationAppLaunchDetails();
    if (launch?.didNotificationLaunchApp ?? false) {
      opened.value = launch!.notificationResponse?.payload;
    }
  });

  static const _pausedId = 41001;
  static const _weeklyId = 41002;

  static const _details = NotificationDetails(
    android: AndroidNotificationDetails(
      'swipewise_offers',
      'Bank offers',
      channelDescription:
          'When adding offers is paused, and the weekly reminder to sync.',
    ),
  );

  final _plugin = FlutterLocalNotificationsPlugin();

  /// Posted when the app leaves the screen while adding, so that it is also
  /// there when the app is swiped away: nothing of the app runs then.
  Future<void> showPaused(
    OfferLogin login, {
    required int added,
    required int total,
  }) => _quietly(() async {
    await PaymentReminderService.instance.ensureInit();
    await _plugin.show(
      id: _pausedId,
      title: 'Adding offers is paused',
      body: 'Tap to continue. $added of $total added.',
      payload: '$pausedPayload${login.id}',
      notificationDetails: _details,
    );
  });

  Future<void> clearPaused() => _quietly(() => _plugin.cancel(id: _pausedId));

  Future<bool> hasWeekly() async {
    try {
      final pending = await _plugin.pendingNotificationRequests();
      return pending.any((p) => p.payload == payload);
    } catch (_) {
      return false;
    }
  }

  /// A week from now, at the hour the other reminders use, and every week.
  /// False when it was to be on and Android doesn't allow it.
  Future<bool> setWeekly(bool on, {DateTime? now}) async {
    if (on &&
        await NearbyPermissionGate.askNotifications() != AskResult.granted) {
      return false;
    }
    await _quietly(() => _scheduleWeekly(on, now ?? DateTime.now()));
    return await hasWeekly() == on;
  }

  Future<void> _scheduleWeekly(bool on, DateTime at) async {
    await _plugin.cancel(id: _weeklyId);
    if (!on) return;
    await PaymentReminderService.instance.ensureInit();
    await _plugin.zonedSchedule(
      id: _weeklyId,
      title: 'Time to sync your offers',
      body: "See what's new at your banks.",
      payload: payload,
      scheduledDate: tz.TZDateTime.from(
        DateTime(
          at.year,
          at.month,
          at.day + 7,
          PaymentReminderService.reminderHour,
        ),
        tz.local,
      ),
      matchDateTimeComponents: DateTimeComponents.dayOfWeekAndTime,
      notificationDetails: _details,
      androidScheduleMode: AndroidScheduleMode.inexactAllowWhileIdle,
    );
  }

  /// A notification that can't be posted never stops a sync.
  Future<void> _quietly(Future<void> Function() run) async {
    try {
      await run();
    } catch (e) {
      Log.w('offers', 'notification failed', e);
    }
  }
}
