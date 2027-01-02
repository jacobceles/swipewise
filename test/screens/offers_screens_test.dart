import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/reward_category_mapper.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/offers/offer_models.dart';
import 'package:swipewise/offers/offer_providers.dart';
import 'package:swipewise/offers/offer_repository.dart';
import 'package:swipewise/offers/offer_run.dart';
import 'package:swipewise/offers/offer_settings.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/screens/offers/offer_bank_page.dart';
import 'package:swipewise/screens/offers/offer_bank_row.dart';
import 'package:swipewise/screens/offers/offer_details_sheet.dart';
import 'package:swipewise/screens/offers/offer_sync_screen.dart';
import 'package:swipewise/screens/reward_ranking_sheet.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../offers/fake_bank.dart';
import '../offers/offer_samples.dart';
import '../real_font.dart';

/// The offer screens at normal and at Android's largest text. An overflow
/// fails a test by itself.
void main() {
  setUpAll(() async {
    GoogleFonts.config.allowRuntimeFetching = false;
    await initCategoryRegistry();
    await initBrandRegistry();
    await loadRealFont();
  });

  final flex = sampleCard('flex', 'Freedom Flex', lastFour: '1234');
  final sapphire = sampleCard('sap', 'Sapphire Preferred', lastFour: '5678');
  final offers = [
    onCards(sampleOffer('Starbucks'), [flex]),
    onCards(
      sampleOffer('Lumen Audio', channel: OfferChannel.online, maxUses: 1),
      [flex, sapphire],
    ),
    onCards(sampleOffer('Pinecrest Hotels', channel: OfferChannel.unknown), [
      sapphire,
    ]),
    onCards(sampleOffer('Tilden Books'), [flex], state: OfferState.used),
    onCards(sampleOffer('Corner Fuel', bank: OfferBank.usBank), const []),
  ];

  final chase = OfferLogin.first(OfferBank.chase);
  late FakeBank bank;
  late _Sync sync;
  setUp(() {
    bank = FakeBank(OfferBank.chase, {});
    sync = _Sync();
  });

  Future<void> show(
    WidgetTester tester,
    Widget home, {
    double text = 1,
    List<OfferWithCards>? list,
    List<OfferConnection> connections = const [],
    RewardRankingResult? ranking,
    Map<OfferLogin, List<OfferBankCard>> logins = const {},
  }) async {
    tester.view.physicalSize = const Size(360, 780);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          cardsProvider.overrideWith((_) async => [flex, sapphire]),
          offersProvider.overrideWith((_) async => list ?? offers),
          offerConnectionsProvider.overrideWith((_) async => connections),
          offerLoginCardsProvider.overrideWith((_) async => logins),
          offersSupportedProvider.overrideWith((_) async => true),
          offerSettingsProvider.overrideWith(
            (_) async => OfferSettings.bundled,
          ),
          offerBankViewProvider.overrideWithValue(bank),
          offerSyncProvider.overrideWith(() => sync),
          travelIsForeignProvider.overrideWith((_) async => false),
          cardRewardsByCardProvider.overrideWith((_, _) async => const []),
          if (ranking != null)
            rewardRankingProvider.overrideWith((_, _) async => ranking),
        ],
        child: MaterialApp(
          theme: darkTheme(),
          builder: (context, child) => MediaQuery(
            data: MediaQuery.of(context)
                .copyWith(textScaler: TextScaler.linear(text)),
            child: child!,
          ),
          home: home,
        ),
      ),
    );
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
  }

  OfferRun run(OfferStep step) => OfferRun(
    view: bank,
    repository: OfferRepository(),
    userId: 'me',
    login: chase,
    settings: OfferSettings.bundled[OfferBank.chase],
    walletCards: const [
      (id: 'flex', name: 'Freedom Flex', lastFour: null),
      (id: 'sap', name: 'Sapphire Preferred', lastFour: null),
    ],
    isOnline: () async => true,
    onChange: () {},
  )..step = step;

  for (final text in [1.0, 2.0]) {
    testWidgets('sign-in: the page is where the app left room, $text', (
      tester,
    ) async {
      sync.now = OfferSyncState(
        chase,
        run: run(OfferStep.signIn)..host = 'secure.chase.com',
      );
      await show(tester, OfferSyncScreen(chase), text: text);
      await tester.pump();
      expect(find.text('secure.chase.com'), findsOneWidget);
      final at = bank.placed!;
      expect((at.left, at.right), (0, 360));
      final note = find.textContaining('Your password goes to Chase');
      expect(at.bottom, lessThan(tester.getRect(note).top));
      expect(
        at.top,
        greaterThan(tester.getRect(find.text('secure.chase.com')).bottom),
      );

      // Anything the app opens on top must not be under the bank's page.
      final navigator = tester.state<NavigatorState>(find.byType(Navigator));
      showDialog<void>(
        context: navigator.context,
        builder: (_) => const AlertDialog(title: Text('Above')),
      );
      await tester.pumpAndSettle();
      expect(bank.placed, isNull);
      navigator.pop();
      await tester.pumpAndSettle();
      expect(bank.placed, at);

      // The keyboard takes room from the page, not from the note.
      tester.view.viewInsets = const FakeViewPadding(bottom: 300);
      await tester.pumpAndSettle();
      expect(bank.placed!.bottom, lessThan(at.bottom - 200));
      tester.view.resetViewInsets();

      // On to reading: the page goes behind.
      sync.show(OfferSyncState(chase, run: run(OfferStep.reading)));
      await tester.pump();
      expect(bank.placed, isNull);
      expect(find.text('Syncing Chase offers'), findsOneWidget);
    });

    testWidgets('finding offers says that nothing is added yet, $text', (
      tester,
    ) async {
      sync.now = OfferSyncState(chase);
      await show(tester, OfferSyncScreen(chase), text: text);
      expect(find.text('Opening Chase'), findsOneWidget);
      final reading = run(OfferStep.reading)
        ..cards = [
          OfferCardProgress('Freedom Flex', walletCardId: 'flex'),
          OfferCardProgress('Sapphire Preferred', walletCardId: 'sap'),
        ]
        ..current = 1
        ..found = 240;
      sync.show(OfferSyncState(chase, run: reading));
      await tester.pump();
      expect(
        find.text('Card 2 of 2 · 240 offers so far\nNothing is added yet'),
        findsOneWidget,
      );
      expect(find.text('Starts once all are found'), findsOneWidget);
      expect(find.text('Offers already added stay added'), findsNothing);
      expect(find.byIcon(LucideIcons.circleCheck), findsNothing);
    });

    testWidgets('adding, with each offer as it is added, $text', (
      tester,
    ) async {
      final adding = run(OfferStep.adding)
        ..cards = [
          OfferCardProgress('Freedom Flex', walletCardId: 'flex')
            ..total = 40
            ..added = 40
            ..done = true,
          OfferCardProgress('Sapphire Preferred')
            ..total = 36
            ..added = 12,
          OfferCardProgress('Freedom Unlimited')..total = 20,
        ]
        ..current = 1
        ..found = 58
        ..adding = [sampleOffer('Lumen Audio')];
      adding.justAdded.addAll([
        (offer: sampleOffer('Corner Fuel'), card: adding.cards[0]),
        (offer: sampleOffer('Starbucks'), card: adding.cards[1]),
      ]);
      sync.now = OfferSyncState(chase, run: adding);
      await show(tester, OfferSyncScreen(chase), text: text);
      expect(find.text('58 offers on 3 cards'), findsOneWidget);
      expect(
        find.text('52 of 96 added\nCard 2 of 3: Sapphire Preferred'),
        findsOneWidget,
      );
      // The one under way first, then the latest.
      var last = 0.0;
      for (final store in ['Lumen Audio', 'Starbucks', 'Corner Fuel']) {
        await tester.scrollUntilVisible(find.text(store), 60);
        await tester.pump();
        final scrolled = tester
            .state<ScrollableState>(find.byType(Scrollable).first)
            .position
            .pixels;
        final at = tester.getTopLeft(find.text(store)).dy + scrolled;
        expect(at, greaterThan(last), reason: store);
        last = at;
      }
      expect(
        find.bySemanticsLabel(RegExp('Added.*Corner Fuel', dotAll: true)),
        findsOneWidget,
      );
      await tester.tap(find.text('Stop'));
      expect(adding.stopping, isTrue);
    });

    testWidgets('every result page, $text', (tester) async {
      for (final outcome in OfferSyncOutcome.values) {
        sync = _Sync();
        sync.now = OfferSyncState(
          chase,
          result: OfferRunResult(
            outcome,
            ready: 58,
            cards: 3,
            added: 52,
            total: 96,
            failed: outcome == OfferSyncOutcome.someFailed
                ? [
                    (
                      offer: offers.first.offer,
                      notOn: ['Sapphire Preferred'],
                      onOthers: 2,
                    ),
                  ]
                : const [],
          ),
        );
        await show(tester, OfferSyncScreen(chase), text: text);
        expect(find.text('Done'), findsOneWidget, reason: '$outcome');
        await tester.pumpWidget(const SizedBox());
      }
    });

    testWidgets("a bank's offers, their filters and details, $text", (
      tester,
    ) async {
      final connected = OfferConnection(
        login: chase,
        profile: 'p',
        connectedAt: DateTime.now(),
        lastSyncedAt: DateTime.now(),
        lastOutcome: OfferSyncOutcome.done,
      );
      await show(
        tester,
        const OfferBankPage(OfferBank.chase),
        text: text,
        connections: [connected],
      );
      expect(find.text('3 offers'), findsOneWidget);
      expect(find.text('All 3'), findsOneWidget);
      expect(find.text('Corner Fuel'), findsNothing);
      await tester.tap(find.widgetWithText(ChoiceChip, 'In store'));
      await tester.pumpAndSettle();
      expect(find.text('Starbucks'), findsOneWidget);
      expect(find.text('Lumen Audio'), findsNothing);
      await tester.tap(find.text('Starbucks'));
      await tester.pumpAndSettle();
      expect(find.text('PAY WITH'), findsOneWidget);
      expect(find.text('January 31, 2099'), findsOneWidget);
    });
  }

  for (final text in [1.0, 2.0]) {
    testWidgets('"Which cards are on this login?", $text', (tester) async {
      final asking = run(OfferStep.choosing)
        ..cardsToChoose = const [
          (id: 'flex', name: 'Freedom Flex', lastFour: '1234'),
          (id: 'sap', name: 'Sapphire Preferred', lastFour: null),
        ];
      sync.now = OfferSyncState(chase, run: asking);
      await show(tester, OfferSyncScreen(chase), text: text);
      ElevatedButton go() =>
          tester.widget(find.widgetWithText(ElevatedButton, 'Continue'));
      expect(go().onPressed, isNull);
      await tester.ensureVisible(find.text('Freedom Flex'));
      await tester.tap(find.text('Freedom Flex'));
      await tester.pump();
      expect(go().onPressed, isNotNull);
      await tester.tap(find.text('Freedom Flex'));
      await tester.pump();
      expect(go().onPressed, isNull);
    });

    testWidgets('a list that looks wrong, $text', (tester) async {
      sync.now = OfferSyncState(
        chase,
        run: run(OfferStep.different)
          ..difference = (saved: 58, still: 2, sameAs: null),
      );
      await show(tester, OfferSyncScreen(chase), text: text);
      expect(find.textContaining('Only 2 of your 58'), findsOneWidget);
      expect(find.text('Keep my saved offers'), findsOneWidget);
    });

    testWidgets('a list for other cards, $text', (tester) async {
      sync.now = OfferSyncState(
        chase,
        run: run(OfferStep.different)
          ..difference = (saved: 0, still: null, sameAs: null),
      );
      await show(tester, OfferSyncScreen(chase), text: text);
      expect(find.textContaining('None of the cards'), findsOneWidget);
    });

    testWidgets('a new login that is an old one, $text', (tester) async {
      final second = OfferLogin.other(OfferBank.chase, 'abc');
      sync.now = OfferSyncState(
        second,
        run: run(OfferStep.different)
          ..difference = (saved: 0, still: 0, sameAs: chase),
      );
      await show(
        tester,
        OfferSyncScreen(second),
        text: text,
        logins: {
          chase: [
            const OfferBankCard(
              bank: OfferBank.chase,
              id: 'b',
              label: 'F',
              walletCardId: 'flex',
            ),
          ],
        },
      );
      expect(find.text('You already have this login'), findsOneWidget);
      expect(find.textContaining('the login for Freedom Flex'), findsOneWidget);
    });

    testWidgets('two logins: a row each, and the card on neither, $text', (
      tester,
    ) async {
      final second = OfferLogin.other(OfferBank.chase, 'abc');
      OfferConnection at(OfferLogin login) => OfferConnection(
        login: login,
        profile: 'p',
        connectedAt: DateTime.now(),
        lastSyncedAt: DateTime.now(),
        lastOutcome: OfferSyncOutcome.done,
      );
      OfferBankCard on(String id) => OfferBankCard(
        bank: OfferBank.chase,
        id: 'b$id',
        label: id,
        walletCardId: id,
      );
      await show(
        tester,
        const OfferBankPage(OfferBank.chase),
        text: text,
        list: const [],
        connections: [at(chase), at(second)],
        logins: {
          chase: [on('flex')],
          second: [on('gone')],
        },
      );
      expect(find.text('Freedom Flex · Synced today'), findsOneWidget);
      expect(find.text('Login 2 · Synced today'), findsOneWidget);
      expect(find.text('Sync'), findsNWidgets(2));
      expect(
        find.text("Sapphire Preferred isn't included yet"),
        findsOneWidget,
      );
      final add = find.text('Add another Chase login');
      await tester.scrollUntilVisible(add, 200);
      expect(add, findsOneWidget);
      await tester.scrollUntilVisible(find.text('Disconnect Login 2'), 200);
      await tester.ensureVisible(find.text('Disconnect Freedom Flex'));
      await tester.tap(find.text('Disconnect Freedom Flex'));
      await tester.pumpAndSettle();
      expect(find.text('Disconnect Freedom Flex?'), findsOneWidget);
    });
  }

  testWidgets('"Which card is this?" picks nothing by itself', (tester) async {
    final asking = run(OfferStep.matching)
      ..questions = const [
        OfferBankCard(
          bank: OfferBank.chase,
          id: 'hash',
          label: 'Freedom',
          lastFour: '4821',
        ),
      ];
    sync.now = OfferSyncState(chase, run: asking);
    await show(tester, OfferSyncScreen(chase));
    ElevatedButton go() =>
        tester.widget(find.widgetWithText(ElevatedButton, 'Continue'));
    expect(go().onPressed, isNull);
    await tester.tap(find.text('Freedom Flex'));
    await tester.pump();
    expect(go().onPressed, isNotNull);
  });

  testWidgets('the first connect says what happens, and "Not now" stops', (
    tester,
  ) async {
    await show(
      tester,
      const Scaffold(body: OfferBankRow(OfferBank.chase)),
      list: const [],
    );
    await tester.tap(find.text('Connect'));
    await tester.pumpAndSettle();
    expect(find.text('Every offer is added'), findsOneWidget);
    await tester.tap(find.text('Not now'));
    await tester.pumpAndSettle();
    expect(find.byType(OfferSyncScreen), findsNothing);
    await tester.tap(find.text('Connect'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Continue to Chase'));
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));
    expect(sync.started, chase);
  });

  testWidgets("a store's page: the best card first, then the offer", (
    tester,
  ) async {
    await show(
      tester,
      Builder(
        builder: (context) => TextButton(
          onPressed: () => showRewardRankingSheet(
            context,
            category: RewardCategory.coffee,
            merchantName: 'Starbucks',
          ),
          child: const Text('open'),
        ),
      ),
      text: 1,
      ranking: RewardRankingResult(
        general: [
          ranked(sapphire, 3.8, kind: RewardKind.points),
          ranked(flex, 3),
        ],
        brandBonuses: const [],
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    double top(String t) => tester.getTopLeft(find.text(t)).dy;
    expect(find.text('Offer here'), findsOneWidget);
    expect(
      find.text('Only if you pay with Freedom Flex ••1234'),
      findsOneWidget,
    );
    expect(find.text('\$2.60'), findsOneWidget);
    expect(find.text('\$0.76'), findsOneWidget);
    expect(
      tester.getTopLeft(find.text('Sapphire Preferred').first).dy,
      lessThan(top('Offer here')),
    );
    expect(top('Offer here'), lessThan(top('Freedom Flex')));
  });

  testWidgets("a store's page says how often an offer works, from where "
      'another card earns more, and what is for every such store', (
    tester,
  ) async {
    await show(
      tester,
      Builder(
        builder: (context) => TextButton(
          onPressed: () => showRewardRankingSheet(
            context,
            category: RewardCategory.coffee,
            merchantName: 'Starbucks',
          ),
          child: const Text('open'),
        ),
      ),
      list: [
        onCards(sampleOffer('Starbucks', maxUses: 1), [flex]),
        onCards(
          sampleOffer(
            'Dining',
            bank: OfferBank.usBank,
            category: 'Shopping',
            maxUses: 2,
          ),
          const [],
        ),
      ],
      text: 1,
      ranking: RewardRankingResult(
        general: [ranked(sapphire, 5), ranked(flex, 1)],
        brandBonuses: const [],
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    expect(find.text('Works once'), findsOneWidget);
    expect(
      find.text('Above about \$125, Sapphire Preferred earns more'),
      findsOneWidget,
    );
    await tester.scrollUntilVisible(
      find.text('Dining offer'),
      200,
      scrollable: find.byType(Scrollable).last,
    );
    expect(find.text('Up to 2 times'), findsOneWidget);
    expect(find.text('Should count here. Check the terms.'), findsOneWidget);
  });

  testWidgets('details without saved terms say where to get them', (
    tester,
  ) async {
    final o = onCards(sampleOffer('A', terms: null), [flex]);
    await show(
      tester,
      Builder(
        builder: (context) => TextButton(
          onPressed: () => showOfferDetails(context, o),
          child: const Text('open'),
        ),
      ),
      list: [o],
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    expect(
      find.text('Sign in to Chase to see the full terms.'),
      findsOneWidget,
    );
    expect(find.text('Already used it? Mark as used'), findsOneWidget);
  });
}

/// The sync's screen without a sync.
class _Sync extends OfferSync {
  OfferSyncState? now;
  OfferLogin? started;

  void show(OfferSyncState next) => state = next;

  @override
  OfferSyncState? build() => now;

  @override
  Future<void> start(OfferLogin login) async => started = login;
}
