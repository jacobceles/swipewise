import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/nearby/nearby_permission_gate.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/screens/onboarding/intro_screen.dart';
import 'package:swipewise/screens/onboarding/onboarding_ui.dart';
import 'package:swipewise/screens/onboarding/setup_flow.dart';
import 'package:swipewise/screens/welcome_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../nearby/fake_permissions.dart';

import '../real_font.dart';

/// The first-run setup (wireframe section "Setup"): which step comes
/// next, what the tracker shows, and that every screen lays out on a phone
/// and at large text without overflowing.
void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  group('nextAlertStep', () {
    test('asks in order: notifications, location, all the time', () {
      expect(nextAlertStep(const Perms()), FlowStep.notifications);
      expect(
        nextAlertStep(const Perms(notifications: true)),
        FlowStep.location,
      );
      expect(
        nextAlertStep(const Perms(notifications: true, location: true)),
        FlowStep.always,
      );
      expect(
        nextAlertStep(
          const Perms(notifications: true, location: true, always: true),
        ),
        FlowStep.done,
      );
    });

    test("a step Android won't ask for again goes to Settings", () {
      expect(
        nextAlertStep(const Perms(notificationsBlocked: true)),
        FlowStep.notificationsBlocked,
      );
      expect(
        nextAlertStep(const Perms(notifications: true, locationBlocked: true)),
        FlowStep.locationBlocked,
      );
    });
  });

  group('trackerFor', () {
    test('alerts off marks the first missing step red, later ones grey', () {
      final t = trackerFor(
        FlowStep.alertsOff,
        const Perms(notifications: true),
        true,
      );
      expect(t[SetupStep.cards], TrackState.done);
      expect(t[SetupStep.notifications], TrackState.done);
      expect(t[SetupStep.location], TrackState.off);
      expect(t[SetupStep.always], TrackState.todo);
    });

    test('the current step is ringed; done steps stay done', () {
      final t = trackerFor(
        FlowStep.always,
        const Perms(notifications: true, location: true),
        true,
      );
      expect(t[SetupStep.location], TrackState.done);
      expect(t[SetupStep.always], TrackState.now);
    });

    test('no cards: nothing asked, all four grey', () {
      final t = trackerFor(FlowStep.noCards, const Perms(), false);
      expect(t.values.toSet(), {TrackState.todo});
    });
  });

  group('stepFor (tapping the tracker)', () {
    test('each step opens its screen; a blocked one its Settings screen', () {
      const p = Perms(notifications: true, location: true);
      expect(stepFor(SetupStep.cards, p, true), FlowStep.cardsAdded);
      expect(stepFor(SetupStep.notifications, p, true), FlowStep.notifications);
      expect(stepFor(SetupStep.always, p, true), FlowStep.always);
      expect(
        stepFor(SetupStep.location, const Perms(locationBlocked: true), true),
        FlowStep.locationBlocked,
      );
    });

    test('all the time without location goes to location first', () {
      expect(
        stepFor(SetupStep.always, const Perms(notifications: true), true),
        FlowStep.location,
      );
    });

    test('no cards: every step leads to cards, nothing is asked', () {
      for (final s in SetupStep.values) {
        expect(stepFor(s, const Perms(), false), FlowStep.cards);
      }
    });
  });

  test('card names as the design shows them', () {
    expect(shortCardName('Chase Freedom Flex® Credit Card'), 'Freedom Flex');
    expect(
      shortCardName('Chase Sapphire Preferred® Card'),
      'Sapphire Preferred',
    );
    expect(shortCardName('Card'), 'Card');
    expect(formatPickRate(3, 'USD'), '3%');
    expect(formatPickRate(1.5, 'USD'), '1.5%');
    expect(formatPickRate(2, 'POINTS'), '2x');
  });

  final cards = [
    CardSummary(
      cardId: 'a',
      source: 'manual',
      name: 'Chase Freedom Flex® Credit Card',
      lastFour: '5764',
      network: 'Mastercard',
      txCount: 0,
      balance: 0,
    ),
    CardSummary(
      cardId: 'b',
      source: 'manual',
      name: 'Chase Sapphire Preferred® Credit Card',
      network: 'Visa',
      txCount: 0,
      balance: 0,
    ),
  ];
  final tiles = [
    CategoryTileData(
      category: RewardCategory.drugStores,
      bestRate: 3,
      bestCardName: 'Chase Freedom Flex® Credit Card',
      isBonus: true,
      brandBonusCount: 0,
    ),
    CategoryTileData(
      category: RewardCategory.dining,
      bestRate: 3,
      bestCardName: 'Chase Freedom Flex® Credit Card',
      isBonus: true,
      brandBonusCount: 0,
    ),
    CategoryTileData(
      category: RewardCategory.travel,
      bestRate: 2,
      bestCardName: 'Chase Sapphire Preferred® Credit Card',
      isBonus: true,
      brandBonusCount: 0,
      currency: 'POINTS',
    ),
  ];

  Future<void> pump(
    WidgetTester tester,
    FlowStep start, {
    Perms perms = const Perms(),
    List<CardSummary>? wallet,
    List<CategoryTileData>? wins,
    double textScale = 1,
    Size size = const Size(360, 740),
    Future<void> Function(bool share)? chooseDiagnostics,
    bool launched = false,
  }) async {
    final navigator = GlobalKey<NavigatorState>();
    tester.view.physicalSize = size;
    tester.view.devicePixelRatio = 1;
    tester.platformDispatcher.textScaleFactorTestValue = textScale;
    addTearDown(tester.view.reset);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          cardsProvider.overrideWith((ref) async => wallet ?? cards),
          categoryTilesProvider.overrideWith((ref) async => wins ?? tiles),
        ],
        child: MaterialApp(
          theme: darkTheme(),
          navigatorKey: navigator,
          home: launched
              ? const Text('Home')
              : SetupFlow(
                  start: start,
                  readPerms: () async => perms,
                  chooseDiagnostics: chooseDiagnostics,
                ),
        ),
      ),
    );
    // Not pumpAndSettle: the map's pulse repeats for as long as it shows.
    await tester.pump(const Duration(seconds: 1));
    if (launched) {
      navigator.currentState!.push(
        MaterialPageRoute<bool>(
          builder: (_) => SetupFlow(
            start: start,
            readPerms: () async => perms,
            chooseDiagnostics: chooseDiagnostics,
          ),
        ),
      );
      await tester.pump(const Duration(seconds: 1));
      await tester.pump(const Duration(seconds: 1));
    }
  }

  const headings = {
    FlowStep.cards: 'Add your cards',
    FlowStep.cardsAdded: '2 cards added',
    FlowStep.notifications: 'Turn on notifications',
    FlowStep.notificationsBlocked: 'Turn on notifications in Settings',
    FlowStep.location: 'Allow location',
    FlowStep.locationBlocked: 'Turn on location in Settings',
    FlowStep.always: 'Allow location all the time',
    FlowStep.diagnostics: 'Help make store alerts more reliable',
    FlowStep.done: "You're set up",
    FlowStep.alertsOff: 'Store alerts are off',
    FlowStep.noCards: 'Add a card to get started',
  };

  for (final MapEntry(key: step, value: heading) in headings.entries) {
    testWidgets('${step.name} lays out on a small phone', (tester) async {
      await pump(tester, step, wallet: step == FlowStep.noCards ? [] : null);
      expect(find.text(heading), findsWidgets);
    });
  }

  testWidgets('cards added: their own cards and where each wins', (
    tester,
  ) async {
    await pump(tester, FlowStep.cardsAdded, size: const Size(412, 915));
    expect(find.text('Freedom Flex'), findsWidgets);
    expect(find.text('•••• 5764'), findsOneWidget);
    expect(find.text('+2'), findsOneWidget);
    expect(find.text('Drug Stores'), findsOneWidget);
    expect(find.text('Sapphire Preferred'), findsWidgets);
    expect(find.text('2x'), findsOneWidget);
  });

  for (final (count, wins, body) in [
    (2, true, 'SwipeWise is already ranking them:'),
    (1, true, 'SwipeWise already knows where it wins:'),
    (2, false, 'SwipeWise tells you which one to use wherever you shop.'),
    (1, false, "SwipeWise shows what it's worth wherever you shop."),
  ]) {
    testWidgets('cards added: the sentence fits $count '
        '${wins ? 'with' : 'without'} a win', (tester) async {
      await pump(
        tester,
        FlowStep.cardsAdded,
        wallet: cards.take(count).toList(),
        wins: wins ? null : [],
      );
      expect(find.text(body), findsOneWidget);
      // A colon promises a list, and only then is there one.
      expect(
        find.textContaining(RegExp(r'^WHERE .* WINS$')),
        wins ? findsOneWidget : findsNothing,
      );
    });
  }

  testWidgets('the alert names their own best card for the store', (
    tester,
  ) async {
    await pump(tester, FlowStep.notifications);
    expect(find.text("You're at Walgreens"), findsOneWidget);
    expect(find.text('Use Freedom Flex for'), findsOneWidget);
    expect(find.text('3%'), findsOneWidget);
  });

  for (final (name, rate, cost) in [
    ('costs more than it earns', 3.0, 0.5),
    ('is named for its missing fee', null, 0.0),
    ('has no known value', null, null),
  ]) {
    testWidgets('a card that $name wins nowhere', (tester) async {
      final losing = [
        for (final t in tiles)
          CategoryTileData(
            category: t.category,
            bestRate: rate,
            bestCardName: t.bestCardName,
            isBonus: true,
            brandBonusCount: 0,
            bestCost: cost,
          ),
      ];
      await pump(tester, FlowStep.cardsAdded, wins: losing);
      expect(find.text('2 cards added'), findsOneWidget);
      expect(find.text('WHERE EACH CARD WINS'), findsNothing);
      await tester.pumpWidget(const SizedBox.shrink());
      await pump(tester, FlowStep.notifications, wins: losing);
      expect(find.text("You're at Walgreens"), findsOneWidget);
      expect(find.textContaining('Use Freedom Flex'), findsNothing);
      expect(find.text('3%'), findsNothing);
    });
  }

  group('Play disclosure', () {
    const granted = Perms(notifications: true, location: true);

    setUpAll(loadRealFont);

    // Google's reviewer must see all of it, and both answers, without
    // scrolling, on every setup screen that leads to a location request.
    for (final (name, step, perms, agree) in const [
      ('location', FlowStep.location, Perms(notifications: true), 'Agree'),
      ('all the time', FlowStep.always, granted, 'Agree'),
      (
        'blocked',
        FlowStep.locationBlocked,
        Perms(notifications: true, locationBlocked: true),
        'Agree and open settings',
      ),
      (
        'approximate only',
        FlowStep.locationBlocked,
        Perms(
          notifications: true,
          locationBlocked: true,
          preciseLocation: false,
        ),
        'Agree and open settings',
      ),
    ]) {
      for (final height in [740.0, 839.0, 840.0]) {
        testWidgets('$name shows all of it at $height', (tester) async {
          tester.view.padding = const FakeViewPadding(top: 24, bottom: 24);
          await pump(tester, step, perms: perms, size: Size(360, height));
          for (final text in [
            NearbyPermissionGate.disclosureTitle,
            NearbyPermissionGate.disclosureCollect,
            for (final (_, text) in NearbyPermissionGate.disclosurePoints) text,
          ]) {
            expect(find.text(text), findsOneWidget);
          }
          final scroll = find.byType(SingleChildScrollView);
          // Two lines spare: the app's own font runs wider.
          expect(
            tester.getRect(find.byType(DisclosureBox)).bottom,
            lessThan(tester.getRect(scroll).bottom - 40),
          );
          expect(find.text(agree).hitTestable(), findsOneWidget);
          expect(find.text('Not now').hitTestable(), findsOneWidget);
        });
      }
    }

    testWidgets('location: Not now asks Android nothing', (tester) async {
      final fakes = fakePermissions();
      await pump(
        tester,
        FlowStep.location,
        perms: const Perms(notifications: true),
      );
      await tester.tap(find.text('Not now'));
      await tester.pump(const Duration(seconds: 1));
      expect(find.text('Store alerts are off'), findsOneWidget);
      expect(fakes.location.requests + fakes.perms.requests, 0);
    });

    testWidgets('Agree goes straight to Android, with no second dialog', (
      tester,
    ) async {
      final fakes = fakePermissions();
      await pump(
        tester,
        FlowStep.location,
        perms: const Perms(notifications: true),
      );
      await tester.tap(find.text('Agree'));
      await tester.pump();
      expect(fakes.location.requests, 1);
      expect(find.byType(AlertDialog), findsNothing);

      await tester.pumpWidget(const SizedBox());
      await pump(tester, FlowStep.always, perms: granted);
      await tester.tap(find.text('Agree'));
      await tester.pump();
      expect(fakes.perms.requests, 1);
      expect(find.byType(AlertDialog), findsNothing);
    });
  });

  testWidgets('at 2x text the picture goes and nothing overflows', (
    tester,
  ) async {
    await pump(
      tester,
      FlowStep.always,
      perms: const Perms(notifications: true, location: true),
      textScale: 2,
      size: const Size(412, 915),
    );
    expect(find.text('CLOSED'), findsNothing);
    expect(find.text('Allow location all the time'), findsOneWidget);
  });

  testWidgets('a restored wallet moves "Add your cards" on by itself', (
    tester,
  ) async {
    // The backup restore can land after setup opened at "Add your cards":
    // someone who signed in must not be asked for cards they already have.
    await pump(tester, FlowStep.cards);
    await tester.pump(const Duration(seconds: 1));
    expect(find.text('2 cards added'), findsOneWidget);
  });

  testWidgets('tapping a step on the tracker goes back to it', (tester) async {
    await pump(
      tester,
      FlowStep.done,
      perms: const Perms(notifications: true, location: true, always: true),
    );
    expect(find.text("You're set up"), findsOneWidget);
    await tester.tap(find.text('Location'));
    await tester.pump(const Duration(seconds: 1));
    expect(find.text('Allow location'), findsWidgets);
  });

  testWidgets('Not now on cards asks nothing and says so', (tester) async {
    await pump(tester, FlowStep.cards, wallet: []);
    await tester.tap(find.text('Not now'));
    await tester.pump(const Duration(seconds: 1));
    expect(find.text('Add a card to get started'), findsOneWidget);
    expect(find.textContaining('nothing has been asked'), findsOneWidget);
  });

  testWidgets('Not now on notifications: alerts off, naming what is missing', (
    tester,
  ) async {
    await pump(tester, FlowStep.notifications);
    await tester.tap(find.text('Not now'));
    await tester.pump(const Duration(seconds: 1));
    expect(find.text('Store alerts are off'), findsOneWidget);
    expect(find.textContaining('They need notifications'), findsOneWidget);
    expect(find.text('PAUSED'), findsOneWidget);
  });

  group('diagnostics question (new users)', () {
    const question = 'Help make store alerts more reliable';

    // A screen or route swap finishes a frame after its animation does.
    Future<void> settle(WidgetTester tester) async {
      await tester.pump(const Duration(seconds: 1));
      await tester.pump(const Duration(seconds: 1));
    }

    for (final (button, share) in [
      ('Share alert reports', true),
      ('Not now', false),
    ]) {
      testWidgets('$button answers ${share ? 'on' : 'off'} and moves on', (
        tester,
      ) async {
        final answers = <bool>[];
        await pump(
          tester,
          FlowStep.notifications,
          chooseDiagnostics: (on) async => answers.add(on),
        );
        await tester.tap(find.text('Not now'));
        await settle(tester);
        expect(find.text(question), findsOneWidget);
        expect(find.textContaining('Never included:'), findsOneWidget);
        expect(find.text('Share alert reports'), findsOneWidget);
        expect(
          find.textContaining('Profile → Improve store alerts.'),
          findsOneWidget,
        );
        expect(answers, isEmpty);
        await tester.tap(find.text(button));
        await settle(tester);
        expect(answers, [share]);
        expect(find.text('Store alerts are off'), findsOneWidget);
        // Asked once: back to the summary without asking again.
        await tester.tap(find.text('Turn on store alerts'));
        await settle(tester);
        await tester.tap(find.text('Not now'));
        await settle(tester);
        expect(find.text(question), findsNothing);
        expect(answers, [share]);
      });
    }

    testWidgets('a failing native call never blocks setup', (tester) async {
      await pump(
        tester,
        FlowStep.notifications,
        chooseDiagnostics: (_) async => throw Exception('no recorder'),
      );
      await tester.tap(find.text('Not now'));
      await settle(tester);
      await tester.tap(find.text('Share alert reports'));
      await settle(tester);
      expect(find.text('Store alerts are off'), findsOneWidget);
    });

    testWidgets('leaving setup without alerts still asks first', (
      tester,
    ) async {
      final answers = <bool>[];
      await pump(
        tester,
        FlowStep.noCards,
        wallet: [],
        launched: true,
        chooseDiagnostics: (on) async => answers.add(on),
      );
      await tester.tap(find.text('Look around first'));
      await settle(tester);
      expect(find.text(question), findsOneWidget);
      await tester.tap(find.text('Not now'));
      await settle(tester);
      expect(answers, [false]);
      expect(find.byType(SetupFlow), findsNothing);
    });

    testWidgets('an existing user is never asked', (tester) async {
      await pump(tester, FlowStep.notifications);
      await tester.tap(find.text('Not now'));
      await settle(tester);
      expect(find.text(question), findsNothing);
      expect(find.text('Store alerts are off'), findsOneWidget);
    });

    testWidgets('an existing user leaves setup without being asked', (
      tester,
    ) async {
      await pump(
        tester,
        FlowStep.done,
        perms: const Perms(notifications: true, location: true, always: true),
        launched: true,
      );
      await tester.tap(find.text('Go to SwipeWise'));
      await settle(tester);
      expect(find.text(question), findsNothing);
      expect(find.byType(SetupFlow), findsNothing);
    });
  });

  testWidgets('intro at 2x text: no picture, nothing overflows', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(360, 740);
    tester.view.devicePixelRatio = 1;
    tester.platformDispatcher.textScaleFactorTestValue = 2;
    addTearDown(tester.view.reset);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    await tester.pumpWidget(
      MaterialApp(
        theme: darkTheme(),
        home: IntroScreen(onStart: () {}),
      ),
    );
    await tester.pump(const Duration(seconds: 1));
    expect(find.text('10:42'), findsNothing);
    expect(find.text('Start setup'), findsOneWidget);
  });

  testWidgets('intro: the welcome, with nothing asked', (tester) async {
    tester.view.physicalSize = const Size(360, 740);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    var started = false;
    await tester.pumpWidget(
      MaterialApp(
        theme: darkTheme(),
        home: IntroScreen(onStart: () => started = true),
      ),
    );
    await tester.pump(const Duration(seconds: 1));
    expect(find.text('Welcome to SwipeWise'), findsOneWidget);
    expect(find.text('3x'), findsOneWidget);
    await tester.tap(find.text('Start setup'));
    expect(started, isTrue);
  });

  testWidgets('approximate location surfaces Precise location needed', (
    tester,
  ) async {
    await pump(
      tester,
      FlowStep.locationBlocked,
      perms: const Perms(
        notifications: true,
        locationBlocked: true,
        preciseLocation: false,
      ),
    );
    expect(find.text('Precise location needed'), findsOneWidget);
  });

  testWidgets('WelcomeScreen does not overflow in landscape at 2x text', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(640, 320);
    tester.view.devicePixelRatio = 1;
    tester.platformDispatcher.textScaleFactorTestValue = 2;
    addTearDown(tester.view.reset);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    await tester.pumpWidget(
      ProviderScope(
        overrides: [authProvider.overrideWith(_FixedAuth.new)],
        child: MaterialApp(theme: darkTheme(), home: const WelcomeScreen()),
      ),
    );
    await tester.pump();
    expect(find.text('Continue with Google'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
}

class _FixedAuth extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'local:test');
}
