import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
import 'package:material_ui/material_ui.dart';
// ignore: depend_on_referenced_packages
import 'package:permission_handler_platform_interface/permission_handler_platform_interface.dart';
import 'package:swipewise/nearby/nearby_permission_gate.dart';

import '../real_font.dart';
import 'fake_permissions.dart';

/// The rule every "Allow" / "Fix" tap follows on Android: a first
/// "Don't allow" is asked again; only a permanent denial, where Android
/// won't show its dialog, goes to Settings. For location and physical activity
/// our own explanation and an "Agree" come before either.
void main() {
  late FakePermissions perms;
  late FakeLocation location;

  setUp(() {
    final fakes = fakePermissions();
    perms = fakes.perms;
    location = fakes.location;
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

  // permission_handler throws on a request while one is running.
  group('a request already running is shared', () {
    for (final (name, ask) in [
      ('exact alarms', NearbyPermissionGate.askExactAlarms),
      ('notifications', NearbyPermissionGate.askNotifications),
    ]) {
      test('$name: a double tap asks once, a later tap again', () async {
        perms.afterRequest = PermissionStatus.denied;
        perms.answer = Completer();
        final taps = Future.wait<Object>([ask(), ask()]);
        await pumpEventQueue();
        expect(perms.requests, 1);
        perms.answer!.complete();
        await taps;
        await ask();
        expect(perms.requests, 2);
      });

      test('$name: a failed request does not block the next', () async {
        perms.answer = Completer();
        final failed = expectLater(ask(), throwsStateError);
        await pumpEventQueue();
        perms.answer!.completeError(StateError('synthetic'));
        await failed;
        perms.answer = null;
        await ask();
        expect(perms.requests, 2);
      });

      test('$name: an unanswered request does not block later taps', () async {
        final before = NearbyPermissionGate.doubleTap;
        addTearDown(() => NearbyPermissionGate.doubleTap = before);
        final unanswered = perms.answer = Completer();
        unawaited(ask());
        await pumpEventQueue();
        NearbyPermissionGate.doubleTap = Duration.zero;
        perms.answer = Completer();
        final later = ask();
        await pumpEventQueue();
        expect(perms.requests, 2);
        // The old one ending late leaves the running one shared.
        NearbyPermissionGate.doubleTap = before;
        unanswered.complete();
        perms.status = PermissionStatus.denied;
        await pumpEventQueue();
        perms.status = PermissionStatus.denied;
        final shared = ask();
        await pumpEventQueue();
        expect(perms.requests, 2);
        perms.answer!.complete();
        await Future.wait<Object>([later, shared]);
      });
    }

    testWidgets('exact alarms: also with the Stores banner', (tester) async {
      perms.answer = Completer();
      final row = NearbyPermissionGate.askExactAlarms();
      final banner = await tester.tapping(
        NearbyPermissionGate.requestReliability,
      );
      expect(perms.requests, 1);
      perms.answer!.complete();
      await banner();
      expect(await row, isTrue);
    });
  });

  // permission_handler refuses a request while any other is running.
  group('a tap while another row is asking', () {
    late Future<bool> alarms;
    late Completer<void> dialog;

    setUp(() async {
      dialog = perms.answer = Completer();
      alarms = NearbyPermissionGate.askExactAlarms();
      await pumpEventQueue();
      perms.refuses = true;
    });

    // Or the next test shares this request.
    tearDown(() async {
      if (!dialog.isCompleted) dialog.complete();
      await alarms;
    });

    // Android answers the first row, or cancels it and never does.
    for (final answered in [true, false]) {
      test('changes nothing, and works after (answered: $answered)', () async {
        expect(await NearbyPermissionGate.askNotifications(), AskResult.denied);
        expect(perms.requests, 1);

        if (answered) {
          dialog.complete();
          expect(await alarms, isTrue);
        }
        perms.refuses = false;
        perms.answer = null;
        perms.status = PermissionStatus.denied;
        expect(
          await NearbyPermissionGate.askNotifications(),
          AskResult.granted,
        );
        expect(perms.requests, 2);
      });
    }

    testWidgets('physical activity too', (tester) async {
      tester.view.physicalSize = const Size(360, 740);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final done = await tester.tapping(NearbyPermissionGate.askActivity);
      await tester.answer('Agree');
      await done();
      expect(perms.requests, 1);
    });

    testWidgets('and "all the time"', (tester) async {
      tester.view.physicalSize = const Size(360, 740);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      location.permission = LocationPermission.whileInUse;
      final done = await tester.tapping(NearbyPermissionGate.askLocationAlways);
      await tester.answer('Agree');
      await done();
      expect(perms.requests, 1);
    });
  });

  testWidgets('the Stores banner works again after an unanswered request', (
    tester,
  ) async {
    final before = NearbyPermissionGate.doubleTap;
    addTearDown(() => NearbyPermissionGate.doubleTap = before);
    NearbyPermissionGate.doubleTap = Duration.zero;
    perms.answer = Completer();
    await tester.tapping(NearbyPermissionGate.requestReliability);
    expect(perms.requests, 1);
    perms.answer = null;
    final again = await tester.tapping(NearbyPermissionGate.requestReliability);
    await again();
    expect(perms.requests, 2);
  });

  group('location', () {
    testWidgets('the disclosure comes first; Not now asks nothing', (
      tester,
    ) async {
      final done = await tester.tapping(NearbyPermissionGate.allowLocation);
      expectDisclosure();
      expect(location.requests, 0);
      await tester.answer('Not now');
      await done();
      expect(location.requests, 0);
      expect(perms.requests, 0);
      expect(perms.settingsOpened, 0);
    });

    testWidgets('back or a tap outside is not consent', (tester) async {
      await tester.tapping(NearbyPermissionGate.allowLocation);
      await tester.tapAt(const Offset(5, 5));
      await tester.pumpAndSettle();
      expectDisclosure();
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(find.byType(AlertDialog), findsNothing);
      expect(location.requests, 0);
      expect(perms.settingsOpened, 0);
    });

    testWidgets('it comes again before "all the time"', (tester) async {
      final done = await tester.tapping(NearbyPermissionGate.allowLocation);
      await tester.answer('Agree');
      expect(location.requests, 1);
      expect(perms.requests, 0);
      expectDisclosure();
      await tester.answer('Agree');
      await done();
      expect(perms.requests, 1);
    });

    testWidgets('first denial: asks again, no Settings', (tester) async {
      location.afterRequest = LocationPermission.denied;
      final done = await tester.tapping(NearbyPermissionGate.allowLocation);
      await tester.answer('Agree');
      await done();
      expect(location.requests, 1);
      expect(perms.settingsOpened, 0);
    });

    testWidgets('a "Don\'t allow" that just made it permanent: no Settings', (
      tester,
    ) async {
      location.afterRequest = LocationPermission.deniedForever;
      final done = await tester.tapping(NearbyPermissionGate.allowLocation);
      await tester.answer('Agree');
      await done();
      expect(location.requests, 1);
      expect(perms.settingsOpened, 0);
    });

    for (final (name, permission, accuracy) in [
      (
        'denied forever',
        LocationPermission.deniedForever,
        LocationAccuracyStatus.precise,
      ),
      (
        'approximate only',
        LocationPermission.whileInUse,
        LocationAccuracyStatus.reduced,
      ),
    ]) {
      testWidgets('$name: Settings, after the disclosure', (tester) async {
        location.permission = permission;
        location.accuracy = accuracy;
        final done = await tester.tapping(NearbyPermissionGate.allowLocation);
        expectDisclosure();
        expect(perms.settingsOpened, 0);
        await tester.answer('Agree');
        await done();
        expect(location.requests, 0);
        expect(perms.settingsOpened, 1);
      });

      testWidgets('$name: Not now opens nothing', (tester) async {
        location.permission = permission;
        location.accuracy = accuracy;
        final done = await tester.tapping(NearbyPermissionGate.allowLocation);
        await tester.answer('Not now');
        await done();
        expect(perms.settingsOpened, 0);
      });
    }

    testWidgets('a request refused while one runs changes nothing', (
      tester,
    ) async {
      tester.view.physicalSize = const Size(360, 740);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      Future<AskResult> ask() async {
        AskResult? result;
        final done = await tester.tapping(
          (context) async =>
              result = await NearbyPermissionGate.askLocation(context),
        );
        await tester.answer('Agree');
        await done();
        return result!;
      }

      location.refuses = true;
      expect(await ask(), AskResult.denied);
      expect(location.requests, 0);
      location.refuses = false;
      expect(await ask(), AskResult.granted);
      expect(location.requests, 1);
    });

    testWidgets('the Stores list asks for "while using" only', (tester) async {
      final done = await tester.tapping(
        NearbyPermissionGate.allowForegroundLocation,
      );
      expectDisclosure();
      await tester.answer('Agree');
      await done();
      expect(location.requests, 1);
      expect(perms.requests, 0);
      expect(find.byType(AlertDialog), findsNothing);
    });

    testWidgets('already granted: nothing is shown or asked', (tester) async {
      location.permission = LocationPermission.always;
      perms.status = PermissionStatus.granted;
      final done = await tester.tapping(NearbyPermissionGate.allowLocation);
      await done();
      expect(find.byType(AlertDialog), findsNothing);
      expect(location.requests + perms.requests, 0);
    });
  });

  group('physical activity', () {
    void expectExplanation() {
      expect(find.text(NearbyPermissionGate.activityTitle), findsOneWidget);
      // What is collected and that it happens in the background, in one sentence.
      expect(
        find.textContaining(
          RegExp(
            'collects.*still, walking or in a vehicle.*step count'
            '.*even when the app is closed or not in use',
          ),
        ),
        findsOneWidget,
      );
      for (final (_, text) in NearbyPermissionGate.activityPoints) {
        expect(find.text(text), findsOneWidget);
      }
    }

    testWidgets('explained first; Not now asks nothing', (tester) async {
      final done = await tester.tapping(NearbyPermissionGate.askActivity);
      expectExplanation();
      expect(perms.requests, 0);
      await tester.answer('Not now');
      await done();
      expect(perms.requests + perms.settingsOpened, 0);
    });

    testWidgets('Agree asks Android', (tester) async {
      final done = await tester.tapping(NearbyPermissionGate.askActivity);
      await tester.answer('Agree');
      await done();
      expect(perms.requests, 1);
    });

    testWidgets('permanently denied: explained, then Settings', (tester) async {
      perms.status = PermissionStatus.permanentlyDenied;
      final done = await tester.tapping(NearbyPermissionGate.askActivity);
      expectExplanation();
      expect(perms.settingsOpened, 0);
      await tester.answer('Agree');
      await done();
      expect(perms.requests, 0);
      expect(perms.settingsOpened, 1);
    });
  });

  // Google's reviewer must see all of it, and both answers, on a short phone.
  setUpAll(loadRealFont);
  for (final (name, ask, last) in [
    (
      'location',
      NearbyPermissionGate.askLocation,
      "Without this the app still works; you'll just miss the alerts.",
    ),
    (
      'physical activity',
      NearbyPermissionGate.askActivity,
      NearbyPermissionGate.activityPoints.last.$2,
    ),
  ]) {
    for (final scale in [1.0, 2.0]) {
      testWidgets('$name dialog fits a short phone at ${scale}x text', (
        tester,
      ) async {
        tester.view.physicalSize = const Size(360, 640);
        tester.view.devicePixelRatio = 1;
        tester.platformDispatcher.textScaleFactorTestValue = scale;
        addTearDown(tester.view.reset);
        addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
        final done = await tester.tapping(ask);
        if (scale == 1) expect(find.text(last).hitTestable(), findsOneWidget);
        expect(find.text('Agree').hitTestable(), findsOneWidget);
        await tester.tap(find.text('Not now').hitTestable());
        await done();
      });
    }
  }
}

void expectDisclosure() {
  expect(find.text(NearbyPermissionGate.disclosureTitle), findsOneWidget);
  expect(
    find.textContaining(NearbyPermissionGate.disclosureCollect),
    findsOneWidget,
  );
  for (final (_, text) in NearbyPermissionGate.disclosurePoints) {
    expect(find.text(text), findsOneWidget);
  }
}

extension on WidgetTester {
  /// Starts [ask] from a screen, as a button would, up to its first dialog.
  /// The result waits for it to end.
  Future<Future<void> Function()> tapping(
    Future<Object?> Function(BuildContext) ask,
  ) async {
    await pumpWidget(const MaterialApp(home: Scaffold()));
    final running = ask(element(find.byType(Scaffold)));
    await pumpAndSettle();
    return () async {
      await pumpAndSettle();
      await running;
    };
  }

  Future<void> answer(String button) async {
    await tap(find.text(button));
    await pumpAndSettle();
  }
}
