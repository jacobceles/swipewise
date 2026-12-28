import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/catalog_repository.dart';
import 'package:swipewise/api/engine_ranker.dart';
import 'package:swipewise/api/reward_engine.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/screens/advisor_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../real_font.dart';
import '../support/offer_fakes.dart';

/// Abroad, a foreign fee can take more than the top card earns. It is still
/// the cheapest card there, but the Advisor may not show it as earning.
void main() {
  setUpAll(() async {
    GoogleFonts.config.allowRuntimeFetching = false;
    await loadRealFont(); // Tiles must fit a small phone.
  });

  Future<void> open(
    WidgetTester tester,
    AdvisorView view, {
    double? cost,
    String currency = 'USD',
    bool rated = true,
    List<CategoryTileData>? tiles,
    String? noCardReason,
  }) async {
    tester.view.physicalSize = const Size(360, 740);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    BrandPick brand(String name, double rate, double? cost, bool isBonus) =>
        BrandPick(
          brandId: name,
          displayName: name,
          cardId: 'c',
          cardName: 'Card',
          rate: rated ? rate : null,
          currency: currency,
          category: RewardCategory.dining,
          isBonus: isBonus,
          cost: cost,
        );
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          ...noOffers,
          advisorViewProvider.overrideWith(() => _View(view)),
          nearbyEnabledProvider.overrideWith(_On.new),
          cardsProvider.overrideWith((_) async => const <CardSummary>[]),
          travelIsForeignProvider.overrideWith((_) async => false),
          categoryTilesProvider.overrideWith(
            (_) async =>
                tiles ??
                [
                  CategoryTileData(
                    category: RewardCategory.dining,
                    bestRate: rated ? 2 : null,
                    bestCardName: 'Card',
                    isBonus: true,
                    brandBonusCount: 0,
                    currency: currency,
                    bestCost: cost,
                  ),
                ],
          ),
          // The engine lists bonuses first.
          brandTilesProvider.overrideWith(
            (_) async => [
              brand('Shop Bonus', 2, cost, true),
              brand(
                'Shop Plain',
                1,
                cost == null || !rated ? cost : cost + 1,
                false,
              ),
            ],
          ),
          nearbyMerchantsProvider.overrideWith(
            (_) async => (
              place: null,
              stores: [
                NearbyMerchantWithReward(
                  merchant: const NearbyMerchant(
                    id: 's',
                    name: 'Shop Nearby',
                    lat: 0,
                    lng: 0,
                    distanceMi: 0,
                  ),
                  bestCardName: noCardReason == null ? 'Card' : null,
                  noCardReason: noCardReason,
                  bestRate: rated ? 2 : null,
                  bestCurrency: currency,
                  bestCost: cost,
                ),
              ],
            ),
          ),
        ],
        child: MaterialApp(theme: darkTheme(), home: const AdvisorScreen()),
      ),
    );
    await tester.pumpAndSettle();
  }

  Color? colorOf(WidgetTester tester, String text) =>
      tester.widget<Text>(find.text(text)).style?.color;

  test('a category tile gets its cost from the engine', () async {
    Future<double?> cost(String country) async {
      final container = ProviderContainer(
        overrides: [
          ...noOffers,
          sessionProvider.overrideWithValue(
            Session.from(AuthState(isLoggedIn: true, userId: 'u')),
          ),
          engineRankerProvider.overrideWith(
            (_) async => EngineRanker(
              snapshot: CatalogSnapshot(
                products: const {
                  'p': CardProduct(
                    id: 'p',
                    issuer: 'x',
                    displayName: 'P',
                    catalogVersion: 't',
                    foreignTxFeePct: 2.5,
                  ),
                },
                rulesByProduct: const {
                  'p': [
                    RewardRule(
                      ruleId: 'r',
                      productId: 'p',
                      kind: RewardRuleKind.baseline,
                      rate: 1,
                      pointSystemId: 'usd',
                    ),
                  ],
                },
                exclusionsByRule: const {},
                pointSystems: const {},
              ),
              linkedCards: const [
                LinkedCard(cardId: 'c', cardProductId: 'p', cardName: 'Card'),
              ],
              when: DateTime(2026),
              currentCountry: country,
            ),
          ),
        ],
      );
      addTearDown(container.dispose);
      return (await container.read(categoryTilesProvider.future))
          .first
          .bestCost;
    }

    expect(await cost('FR'), 1.5);
    expect(await cost('US'), isNull);
  });

  testWidgets('a category tile shows the cost, not the rate', (tester) async {
    await open(tester, AdvisorView.categories, cost: 0.5);
    expect(find.text('-0.5%'), findsOneWidget);
    expect(find.text('Lowest cost: Card'), findsOneWidget);
    expect(find.text('2%'), findsNothing);
    expect(colorOf(tester, '-0.5%'), isNot(AppColors.primary));
  });

  for (final (cost, line) in [
    (0.0, 'No foreign fee: Card'),
    (null, 'Card · value unknown'),
  ]) {
    testWidgets('"$line" on a tile, a brand and in search', (tester) async {
      await open(tester, AdvisorView.categories, cost: cost, rated: false);
      expect(find.text(line), findsOneWidget);
      expect(find.textContaining('%'), findsNothing);

      await tester.tap(find.byTooltip('Search'));
      await tester.pumpAndSettle();
      for (final query in ['dining', 'plain', 'nearby']) {
        await tester.enterText(find.byType(TextField), query);
        await tester.pumpAndSettle();
        expect(find.text(line), findsOneWidget, reason: query);
      }

      await tester.pumpWidget(const SizedBox.shrink());
      await open(tester, AdvisorView.brands, cost: cost, rated: false);
      expect(find.text(line), findsAtLeast(1));
      expect(find.text('WHERE YOUR CARDS WIN'), findsNothing);
      expect(find.textContaining('earns'), findsNothing);
    });
  }

  testWidgets('search says why a store takes none of the cards', (
    tester,
  ) async {
    const reason = 'Costco takes Mastercard only';
    await open(tester, AdvisorView.categories, noCardReason: reason);
    await tester.tap(find.byTooltip('Search'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'nearby');
    await tester.pumpAndSettle();
    expect(find.text(reason), findsOneWidget);
  });

  for (final (name, rate, cost) in [
    ('losing', 2.0, 0.5),
    ('unrated', null, null),
  ]) {
    testWidgets('a $name bonus tile sorts among the everyday ones', (
      tester,
    ) async {
      CategoryTileData tile(
        RewardCategory c,
        bool isBonus, [
        double? rate = 2,
        double? cost,
      ]) => CategoryTileData(
        category: c,
        bestRate: rate,
        bestCardName: 'Card',
        isBonus: isBonus,
        brandBonusCount: 0,
        bestCost: cost,
      );
      final (everyday, losing, winning) = (
        RewardCategory.dining,
        RewardCategory.grocery,
        RewardCategory.gas,
      );
      await open(
        tester,
        AdvisorView.categories,
        tiles: [
          tile(everyday, false),
          tile(losing, true, rate, cost),
          tile(winning, true),
        ],
      );
      // Two tiles a row.
      Offset at(RewardCategory c) => tester.getTopLeft(find.text(c.label));
      expect(at(winning).dy, at(everyday).dy);
      expect(at(winning).dx, lessThan(at(everyday).dx));
      expect(at(losing).dy, greaterThan(at(everyday).dy));
    });
  }

  testWidgets('a category tile that earns is unchanged', (tester) async {
    await open(tester, AdvisorView.categories);
    expect(find.text('Card'), findsOneWidget);
    expect(colorOf(tester, '2%'), AppColors.primary);
  });

  testWidgets('a losing brand bonus is no win', (tester) async {
    await open(tester, AdvisorView.brands, cost: 0.5);
    expect(find.text('WHERE YOUR CARDS WIN'), findsNothing);
    expect(find.text('All other brands (2)'), findsOneWidget);
    // The everyday card's cost, not the bonus's.
    expect(find.text('Lowest cost: Card · 1.5% after fees'), findsOneWidget);
    expect(find.textContaining('earns'), findsNothing);

    await tester.tap(find.text('All other brands (2)'));
    await tester.pumpAndSettle();
    expect(find.text('Lowest cost: Card · 0.5% after fees'), findsOneWidget);
    expect(find.text('Lowest cost: Card · 1.5% after fees'), findsNWidgets(2));
  });

  testWidgets('brands that earn are unchanged', (tester) async {
    await open(tester, AdvisorView.brands);
    expect(find.text('WHERE YOUR CARDS WIN'), findsOneWidget);
    expect(find.text('Card · 2%'), findsOneWidget);
    expect(find.text('Your Card earns 1% everywhere else'), findsOneWidget);
  });

  for (final (currency, cost, category, brand, store) in const [
    (
      'USD',
      0.5,
      'Lowest cost: Card · 0.5% after fees',
      'Lowest cost: Card · 1.5% after fees',
      'Lowest cost: Card · 0.5% after fees',
    ),
    ('USD', null, 'Card · 2%', 'Card · 1%', 'Best: Card · 2%'),
    ('POINTS', null, 'Card · 2x', 'Card · 1x', 'Best: Card · 2x'),
  ]) {
    testWidgets('search shows $currency with cost $cost in every section', (
      tester,
    ) async {
      await open(
        tester,
        AdvisorView.categories,
        cost: cost,
        currency: currency,
      );
      await tester.tap(find.byTooltip('Search'));
      await tester.pumpAndSettle();
      for (final (query, line) in [
        ('dining', category),
        ('plain', brand),
        ('nearby', store),
      ]) {
        await tester.enterText(find.byType(TextField), query);
        await tester.pumpAndSettle();
        expect(find.text(line), findsOneWidget, reason: query);
      }
    });
  }
}

class _View extends AdvisorViewNotifier {
  _View(this.view);
  final AdvisorView view;
  @override
  AdvisorView build() => view;
}

class _On extends NearbyEnabledNotifier {
  @override
  bool build() => true;
}
