import 'package:material_ui/material_ui.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:swipewise/api/reward_category_mapper.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/screens/reward_ranking_sheet.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../support/offer_fakes.dart';

/// The ranking sheet's reward-kind filter: it narrows the rows in place, and a
/// kind nobody earns shows an empty state that leads back to All.
void main() {
  setUpAll(() async {
    GoogleFonts.config.allowRuntimeFetching = false;
    await initCategoryRegistry();
  });

  CategoryRewardRanking row(
    String id,
    String name,
    RewardKind kind,
    double rate,
    double eff, {
    bool isBest = false,
    String? currency,
    bool noForeignFee = false,
    bool refused = false,
  }) => CategoryRewardRanking(
    cardId: id,
    cardName: name,
    lastFour: '1234',
    rate: rate,
    earnedRecently: 0,
    isBest: isBest,
    kind: kind,
    effectiveCentsPerDollar: eff,
    programName: kind == RewardKind.points ? 'Membership Rewards' : null,
    currency: currency,
    noForeignFee: noForeignFee,
    notAcceptedReason: refused ? 'Shop takes Visa only' : null,
  );

  final result = RewardRankingResult(
    general: [
      row('g', 'Amex Gold', RewardKind.points, 4, 8, isBest: true),
      row('f', 'Freedom Flex', RewardKind.cash, 5, 5),
      row('d', 'Double Cash', RewardKind.cash, 2, 2),
      row('u', 'United Explorer', RewardKind.points, 2, 2.6, currency: 'MILES'),
    ],
    brandBonuses: const [],
  );

  Future<void> open(
    WidgetTester tester, {
    String? merchantName,
    bool locationUncertain = false,
    bool useLabel = false,
    RewardRankingResult? ranking,
  }) async {
    // Phone-sized, so a row or the filter that overflows fails the test.
    tester.view.physicalSize = const Size(360, 740);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          ...noOffers,
          rewardRankingProvider((
            category: RewardCategory.dining,
            merchantName: merchantName,
            brandId: null,
          )).overrideWith((ref) async => ranking ?? result),
        ],
        child: MaterialApp(
          theme: darkTheme(),
          home: Builder(
            builder: (context) => TextButton(
              onPressed: () => useLabel
                  ? showRewardRankingSheetForLabel(
                      context,
                      label: 'Dining',
                      merchantName: merchantName,
                      locationUncertain: locationUncertain,
                    )
                  : showRewardRankingSheet(
                      context,
                      category: RewardCategory.dining,
                      merchantName: merchantName,
                      locationUncertain: locationUncertain,
                    ),
              child: const Text('open'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
  }

  testWidgets('a row shows its last four, never a \$0.00 earned line', (
    tester,
  ) async {
    await open(tester);
    expect(find.text('•••• 1234'), findsWidgets);
    expect(find.textContaining('earned recently'), findsNothing);
  });

  testWidgets('the title counts the cards', (tester) async {
    await open(tester);
    expect(find.text('4 of your cards'), findsOneWidget);
    await tester.pumpWidget(const SizedBox.shrink());
    await open(
      tester,
      merchantName: 'Shop',
      ranking: RewardRankingResult(
        general: [row('f', 'Freedom Flex', RewardKind.cash, 5, 5)],
        brandBonuses: const [],
      ),
    );
    expect(find.textContaining('· 1 card'), findsOneWidget);
    expect(find.textContaining('of your card'), findsNothing);
  });

  testWidgets('All shows every card with the winner marked Best', (
    tester,
  ) async {
    await open(tester);
    expect(find.text('Amex Gold'), findsOneWidget);
    expect(find.text('Freedom Flex'), findsOneWidget);
    expect(find.text('Best'), findsOneWidget);
    expect(find.text('≈ 8¢ back per \$1'), findsOneWidget);
    expect(find.text('5%'), findsOneWidget);

    await tester.tap(find.text('How we rank'));
    await tester.pumpAndSettle();
    expect(find.text('How we rank cards'), findsOneWidget);
    await tester.ensureVisible(find.text('Got it'));
    await tester.tap(find.text('Got it'));
    await tester.pumpAndSettle();
    expect(find.text('How we rank cards'), findsNothing);
  });

  RewardRankingResult ranked(List<CategoryRewardRanking> rows) =>
      RewardRankingResult(general: rows, brandBonuses: const []);

  for (final (name, rows, title) in [
    (
      'a winner',
      [row('g', 'Gold', RewardKind.points, 4, 8, isBest: true)],
      'Best cards',
    ),
    (
      'only losing cards',
      [row('p', 'Points Card', RewardKind.points, 1, -1.6)],
      'Your cards',
    ),
    (
      'only unknown value',
      [row('o', 'Odd Card', RewardKind.other, 1, 0)],
      'Your cards',
    ),
    (
      'a card named for its missing foreign fee',
      [row('n', 'No Fee', RewardKind.cash, 0, 0, noForeignFee: true)],
      'Your cards',
    ),
    (
      'only refused cards',
      [row('r', 'Refused', RewardKind.cash, 2, 2, refused: true)],
      'Your cards',
    ),
  ]) {
    testWidgets('with $name the title says "$title"', (tester) async {
      await open(tester, ranking: ranked(rows));
      expect(find.text('$title for Dining'), findsOneWidget);
      await tester.pumpWidget(const SizedBox.shrink());
      await open(tester, merchantName: 'Shop', ranking: ranked(rows));
      expect(find.text('$title at Shop'), findsOneWidget);
    });
  }

  testWidgets('a card that costs more than it earns tops no filter', (
    tester,
  ) async {
    await open(
      tester,
      ranking: ranked([
        row('c', 'Cash Card', RewardKind.cash, 2, 2, isBest: true),
        row('p', 'Points Card', RewardKind.points, 1, -1.6),
      ]),
    );
    await tester.tap(find.text('Points').first);
    await tester.pumpAndSettle();
    expect(find.text('Costs ≈ 1.6¢ per \$1 after fees'), findsOneWidget);
    expect(find.text('Top points'), findsNothing);
  });

  testWidgets('a card that costs more than it earns is nobody\'s best', (
    tester,
  ) async {
    await open(
      tester,
      ranking: ranked([
        row('c', 'Cash Card', RewardKind.cash, 1, -1.5, isBest: true),
        row('p', 'Points Card', RewardKind.points, 1, -1.6),
      ]),
    );
    expect(find.text('Costs 1.5¢ per \$1 after fees'), findsOneWidget);
    expect(find.text('Costs ≈ 1.6¢ per \$1 after fees'), findsOneWidget);
    expect(find.textContaining('back per'), findsNothing);
    expect(find.text('Best'), findsNothing);
    final green = AppPalette.of(tester.element(find.text('Cash Card'))).green;
    expect(tester.widget<Text>(find.text('1%')).style?.color, isNot(green));
    // Still in order: the least bad card first.
    expect(
      tester.getTopLeft(find.text('Cash Card')).dy,
      lessThan(tester.getTopLeft(find.text('Points Card')).dy),
    );

    await tester.tap(find.text('Points').first);
    await tester.pumpAndSettle();
    expect(find.text('Points Card'), findsOneWidget);
    expect(find.textContaining('earns more here'), findsNothing);
    expect(find.text('Top points'), findsNothing);
  });

  for (final kind in [RewardKind.cash, RewardKind.other]) {
    testWidgets('a ${kind.name} card listed for its missing fee is not best', (
      tester,
    ) async {
      await open(
        tester,
        ranking: ranked([
          row('z', 'Free Card', kind, 0, 0, noForeignFee: true),
          row('l', 'Losing Card', RewardKind.cash, 1, -1.5),
        ]),
      );
      expect(find.text('No foreign fee'), findsOneWidget);
      expect(find.text('Best'), findsNothing);
      expect(find.textContaining('back per'), findsNothing);
      expect(
        tester.getTopLeft(find.text('Free Card')).dy,
        lessThan(tester.getTopLeft(find.text('Losing Card')).dy),
      );
      await tester.tap(
        find.text(kind == RewardKind.cash ? 'Cash' : 'Other').first,
      );
      await tester.pumpAndSettle();
      expect(find.text('Free Card'), findsOneWidget);
      expect(find.textContaining('Top '), findsNothing);
    });
  }

  testWidgets('one losing card leaves the winner its badge', (tester) async {
    await open(
      tester,
      ranking: ranked([
        row('g', 'Good Card', RewardKind.cash, 2, 2, isBest: true),
        row('l', 'Losing Card', RewardKind.cash, 1, -2),
      ]),
    );
    expect(find.text('Best'), findsOneWidget);
    expect(find.text('2¢ back per \$1'), findsOneWidget);
    expect(find.text('Costs 2¢ per \$1 after fees'), findsOneWidget);
  });

  testWidgets('exactly nothing back is not a cost', (tester) async {
    await open(
      tester,
      // A rounding error below zero reads as zero too.
      ranking: ranked([
        row('z', 'Zero Card', RewardKind.cash, 0, 0, isBest: true),
        row('r', 'Rounded Card', RewardKind.cash, 2.5, -1e-12),
      ]),
    );
    expect(find.text('0¢ back per \$1'), findsNWidgets(2));
    expect(find.text('Best'), findsOneWidget);
  });

  testWidgets('Cash keeps only cash rows and points to the hidden winner', (
    tester,
  ) async {
    await open(tester);
    await tester.tap(find.text('Cash').first);
    await tester.pumpAndSettle();

    expect(find.text('Amex Gold'), findsNothing);
    expect(find.text('Freedom Flex'), findsOneWidget);
    expect(find.text('Double Cash'), findsOneWidget);
    expect(find.text('Best'), findsNothing);
    expect(find.text('Top cash'), findsOneWidget);
    expect(find.text('Amex Gold earns more here'), findsOneWidget);

    await tester.tap(find.text('Show all'));
    await tester.pumpAndSettle();
    expect(find.text('Amex Gold'), findsOneWidget);
  });

  testWidgets('Other with no such rewards shows the empty state', (
    tester,
  ) async {
    await open(tester);
    await tester.tap(find.text('Other'));
    await tester.pumpAndSettle();

    expect(find.text('No “Other” rewards here'), findsOneWidget);
    expect(find.text('Freedom Flex'), findsNothing);

    await tester.tap(find.text('Show all 4 cards'));
    await tester.pumpAndSettle();
    expect(find.text('Freedom Flex'), findsOneWidget);
  });

  testWidgets('Miles get their own tab, apart from Points', (tester) async {
    await open(tester);
    await tester.tap(find.text('Miles').first);
    await tester.pumpAndSettle();
    expect(find.text('United Explorer'), findsOneWidget);
    expect(find.text('Amex Gold'), findsNothing);

    await tester.tap(find.text('Points').first);
    await tester.pumpAndSettle();
    expect(find.text('Amex Gold'), findsOneWidget);
    expect(find.text('United Explorer'), findsNothing);
  });

  testWidgets(
    'uncertain single-store notification opens advice without claiming presence',
    (tester) async {
      await open(
        tester,
        merchantName: 'Synthetic merchant',
        locationUncertain: true,
        useLabel: true,
      );
      expect(find.text('Nearby card advice'), findsOneWidget);
      expect(find.textContaining('Location uncertain'), findsOneWidget);
      expect(find.textContaining('Synthetic merchant'), findsOneWidget);
      expect(find.text('Best cards at Synthetic merchant'), findsNothing);
      expect(find.text('Amex Gold'), findsOneWidget);
    },
  );

  testWidgets(
    'ordinary manual merchant advice retains its existing wording and ranking',
    (tester) async {
      await open(tester, merchantName: 'Synthetic merchant');
      expect(find.text('Best cards at Synthetic merchant'), findsOneWidget);
      expect(find.textContaining('Location uncertain'), findsNothing);
      expect(find.text('Amex Gold'), findsOneWidget);
    },
  );
}
