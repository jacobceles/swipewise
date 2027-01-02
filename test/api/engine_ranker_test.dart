import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/catalog_repository.dart';
import 'package:swipewise/api/engine_ranker.dart';
import 'package:swipewise/api/reward_category_mapper.dart';
import 'package:swipewise/api/reward_engine.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/models/reward_category.dart';

/// Pure tests for the ranking loops that turn the engine into the UI's
/// best-card / catch-all / ranking outputs — the coverage the old
/// SQL-ranker integration test used to provide, now DB-free.
void main() {
  final when = DateTime(2026, 2, 15);

  RewardRule rule(
    String product,
    String id,
    RewardRuleKind kind, {
    RewardCategory? category,
    String? brand,
    required double rate,
    String ps = 'usd',
  }) => RewardRule(
    ruleId: id,
    productId: product,
    kind: kind,
    category: category,
    brand: brand,
    rate: rate,
    pointSystemId: ps,
  );

  CatalogSnapshot snap(
    List<RewardRule> rules, {
    Map<String, double> ps = const {'usd': 1.0},
  }) {
    final products = <String, CardProduct>{};
    final byProduct = <String, List<RewardRule>>{};
    for (final r in rules) {
      products.putIfAbsent(
        r.productId,
        () => CardProduct(
          id: r.productId,
          issuer: 'x',
          displayName: r.productId,
          catalogVersion: 't',
        ),
      );
      (byProduct[r.productId] ??= []).add(r);
    }
    return CatalogSnapshot(
      products: products,
      rulesByProduct: byProduct,
      exclusionsByRule: const {},
      pointSystems: {
        for (final e in ps.entries)
          e.key: PointSystem(
            id: e.key,
            displayName: e.key,
            baselineCentValue: e.value,
          ),
      },
    );
  }

  LinkedCard link(String cardId, String product, String name) =>
      LinkedCard(cardId: cardId, cardProductId: product, cardName: name);

  EngineRanker ranker(
    CatalogSnapshot s,
    List<LinkedCard> links, {
    List<String> pref = const [],
  }) => EngineRanker(
    snapshot: s,
    linkedCards: links,
    when: when,
    cardPreferenceOrder: pref,
  );

  final catalog = snap([
    rule(
      'a',
      'a#cat',
      RewardRuleKind.category,
      category: RewardCategory.dining,
      rate: 3,
    ),
    rule('a', 'a#base', RewardRuleKind.baseline, rate: 1),
    rule(
      'b',
      'b#cat',
      RewardRuleKind.category,
      category: RewardCategory.dining,
      rate: 2,
    ),
    rule('b', 'b#base', RewardRuleKind.baseline, rate: 1.5),
    rule(
      'b',
      'b#brand',
      RewardRuleKind.brand,
      category: RewardCategory.dining,
      brand: 'chipotle',
      rate: 5,
    ),
  ]);
  final links = [link('c1', 'a', 'Card A'), link('c2', 'b', 'Card B')];

  test('best card per category picks the highest effective rate', () {
    final lookup = ranker(catalog, links).bestCardByCategory();
    expect(lookup.byCategory[RewardCategory.dining]?.id, 'c1'); // 3% > 2%
    expect(lookup.byCategory[RewardCategory.dining]?.rate, 3);
  });

  test('best catch-all card is the highest baseline', () {
    final pick = ranker(catalog, links).bestCatchAllCard();
    expect(pick?.id, 'c2'); // 1.5% > 1%
    expect(pick?.rate, 1.5);
  });

  group('bestCardByCategoryAll — the browsable Categories grid', () {
    test('covers every category, not just the ones a card names', () {
      final all = ranker(catalog, links).bestCardByCategoryAll();
      expect(
        all.map((p) => p.category).toSet(),
        RewardCategory.values.toSet(),
        reason:
            'a category with no bonus must still appear, showing the best '
            'everyday rate — hiding it reads as "SwipeWise does not know '
            'this category exists"',
      );
    });

    test('flags a bonus as a bonus and a fallback as baseline', () {
      final byCat = {
        for (final p in ranker(catalog, links).bestCardByCategoryAll())
          p.category: p,
      };
      // dining has a real 3% category rule on Card A.
      expect(byCat[RewardCategory.dining]!.isBonus, isTrue);
      expect(byCat[RewardCategory.dining]!.rate, 3);
      // Nothing names transit, so it falls back to the best baseline (1.5%).
      expect(byCat[RewardCategory.transit]!.isBonus, isFalse);
      expect(byCat[RewardCategory.transit]!.rate, 1.5);
      expect(byCat[RewardCategory.transit]!.cardId, 'c2');
    });

    test('a wallet that earns nothing reports 0%, not a missing tile', () {
      // A no-baseline card — secured / balance-transfer / store, which is 118
      // of the catalog's 410 products. 0% is the real rate these pay, so the
      // category still gets a tile; there is just no card to crown.
      final storeOnly = snap([
        rule(
          's',
          's#brand',
          RewardRuleKind.brand,
          category: RewardCategory.apparel,
          brand: 'gap',
          rate: 5,
        ),
      ]);
      final r = ranker(storeOnly, [link('c9', 's', 'Store Card')]);
      final byCat = {for (final p in r.bestCardByCategoryAll()) p.category: p};

      expect(byCat.keys.toSet(), RewardCategory.values.toSet());
      final grocery = byCat[RewardCategory.grocery]!;
      expect(grocery.rate, 0);
      expect(grocery.isBonus, isFalse);
      expect(
        grocery.cardName,
        isNull,
        reason: 'every card ties at nothing, so naming a winner would mislead',
      );

      // And the sheet behind that tile lists the cards at 0 rather than being
      // empty — an empty sheet reads as a bug, not as an answer.
      final sheet = r.rewardRanking(RewardCategory.grocery);
      expect(sheet.general, hasLength(1));
      expect(sheet.general.single.rate, 0);
    });

    test('a category some card DOES earn is unaffected by the 0% fallback', () {
      final r = ranker(catalog, links);
      final sheet = r.rewardRanking(RewardCategory.dining);
      expect(
        sheet.general.map((g) => g.rate),
        [3, 2],
        reason:
            'the fallback is guarded on nothing matching — a card that simply '
            'loses at dining must not appear as a 0% row',
      );
    });
  });

  test('every pick says the order of the cards behind it', () {
    final r = ranker(catalog, links);
    final lookup = r.bestCardByCategory();
    expect(lookup.byCategory[RewardCategory.dining]?.cardOrder, ['c1', 'c2']);
    expect(lookup.byBrand['chipotle']?.cardOrder, ['c2', 'c1']);
    expect(r.bestCatchAllCard()?.cardOrder, ['c2', 'c1']);
    for (final e in [...lookup.byCategory.values, ...lookup.byBrand.values]) {
      expect(e.cardOrder.first, e.id);
      expect(e.cardOrder.toSet(), hasLength(e.cardOrder.length));
    }
  });

  test('byBrand surfaces the brand-bonus card', () {
    final lookup = ranker(catalog, links).bestCardByCategory();
    expect(lookup.byBrand['chipotle']?.id, 'c2');
    expect(lookup.byBrand['chipotle']?.rate, 5);
  });

  test('brand-bonus counts per category (regression: dynamic rule list)', () {
    // Guards the `?? const <RewardRule>[]` typing: an untyped `const []`
    // fallback makes the loop var `dynamic`, so `category.name` dispatches
    // dynamically and the `EnumName` extension getter is invisible —
    // throwing `NoSuchMethodError: ... has no instance getter 'name'`.
    final counts = ranker(catalog, links).brandBonusCountsByCategory();
    expect(counts[RewardCategory.dining], 1);
  });

  test('reward ranking returns cards sorted best-first', () {
    final r = ranker(catalog, links).rewardRanking(RewardCategory.dining);
    expect(r.general.first.cardId, 'c1');
    expect(r.general.first.isBest, isTrue);
    expect(r.general.map((e) => e.cardId), ['c1', 'c2']);
  });

  group('reward kinds', () {
    test('kind derives from the point system', () {
      expect(RewardKind.of('usd'), RewardKind.cash);
      expect(RewardKind.of('cad'), RewardKind.cash);
      expect(RewardKind.of('other'), RewardKind.other);
      expect(RewardKind.of('amex.membership-rewards'), RewardKind.points);
      expect(RewardKind.of('scotiabank.scene-plus'), RewardKind.points);
    });

    test('brand bonuses sort by effective value, not raw rate', () {
      // 7x Hilton (0.6¢) = 4.2¢ loses to 4x MR (2¢) = 8¢.
      final s = snap(
        [
          rule(
            'h',
            'h#brand',
            RewardRuleKind.brand,
            category: RewardCategory.dining,
            brand: 'joes',
            rate: 7,
            ps: 'hilton',
          ),
          rule(
            'm',
            'm#brand',
            RewardRuleKind.brand,
            category: RewardCategory.dining,
            brand: 'joes',
            rate: 4,
            ps: 'mr',
          ),
        ],
        ps: const {'usd': 1.0, 'hilton': 0.6, 'mr': 2.0},
      );
      final rows = ranker(s, [
        link('cH', 'h', 'Hilton'),
        link('cM', 'm', 'Gold'),
      ]).rewardRanking(RewardCategory.dining).brandBonuses;
      expect(rows.map((r) => r.cardId), ['cM', 'cH']);
      expect(rows.first.kind, RewardKind.points);
      expect(rows.first.programName, 'mr');
      expect(rows.first.effectiveCentsPerDollar, 8);
    });

    test('an `other` reward ranks last and carries the issuer wording', () {
      final s = snap(
        [
          const RewardRule(
            ruleId: 'o#cat',
            productId: 'o',
            kind: RewardRuleKind.category,
            category: RewardCategory.gas,
            rate: 1,
            pointSystemId: 'other',
            notes: '1 Scene+ point per litre on fuel purchases at Shell',
          ),
          rule(
            'c',
            'c#cat',
            RewardRuleKind.category,
            category: RewardCategory.gas,
            rate: 2,
          ),
          rule(
            'p',
            'p#cat',
            RewardRuleKind.category,
            category: RewardCategory.gas,
            rate: 3,
            ps: 'scene',
          ),
        ],
        ps: const {'usd': 1.0, 'scene': 1.0, 'other': 0.0},
      );
      final general = ranker(s, [
        link('cO', 'o', 'Value'),
        link('cC', 'c', 'Momentum'),
        link('cP', 'p', 'Gold'),
      ]).rewardRanking(RewardCategory.gas).general;
      expect(general.map((r) => r.kind), [
        RewardKind.points,
        RewardKind.cash,
        RewardKind.other,
      ]);
      expect(
        general.last.issuerWording,
        '1 Scene+ point per litre on fuel purchases at Shell',
      );
      expect(general.first.issuerWording, isNull);
    });
  });

  test('a tie breaks on preference order', () {
    final tied = snap([
      rule(
        'a',
        'a#cat',
        RewardRuleKind.category,
        category: RewardCategory.dining,
        rate: 3,
      ),
      rule('a', 'a#base', RewardRuleKind.baseline, rate: 1),
      rule(
        'b',
        'b#cat',
        RewardRuleKind.category,
        category: RewardCategory.dining,
        rate: 3,
      ),
      rule('b', 'b#base', RewardRuleKind.baseline, rate: 1),
    ]);
    // c2 preferred over c1 → wins the tie despite equal rate.
    final lookup = ranker(tied, links, pref: ['c2', 'c1']).bestCardByCategory();
    expect(lookup.byCategory[RewardCategory.dining]?.id, 'c2');
  });

  test('mixed-currency cards rank on cents-per-dollar, not raw rate', () {
    final mixed = snap(
      [
        rule(
          'a',
          'a#cat',
          RewardRuleKind.category,
          category: RewardCategory.dining,
          rate: 2,
          ps: 'ur',
        ),
        rule('a', 'a#base', RewardRuleKind.baseline, rate: 1),
        rule(
          'b',
          'b#cat',
          RewardRuleKind.category,
          category: RewardCategory.dining,
          rate: 3,
          ps: 'usd',
        ),
        rule('b', 'b#base', RewardRuleKind.baseline, rate: 1),
      ],
      ps: {'usd': 1.0, 'ur': 2.0},
    );
    // a: 2×2.0 = 4¢/$ beats b: 3×1.0 = 3¢/$.
    final lookup = ranker(mixed, links).bestCardByCategory();
    expect(lookup.byCategory[RewardCategory.dining]?.id, 'c1');
  });

  // `bestCardByBrand` iterates the in-memory brand registry, so these load a
  // tiny fixture: `chipotle` (dining → a card bonuses it) and `acme`
  // (officeSupply → no card bonuses it, falls to baseline).
  group('bestCardByBrand', () {
    setUp(() {
      applyBrandsJson('''
      [
        {"brandId":"chipotle","displayName":"Chipotle","category":"dining","aliases":["chipotle"]},
        {"brandId":"acme","displayName":"Acme","category":"officeSupply","aliases":["acme"]}
      ]
      ''');
    });
    tearDown(resetBrandRegistry);

    test('a brand-bonus brand surfaces as a win with the bonus card', () {
      final picks = ranker(catalog, links).bestCardByBrand();
      final chipotle = picks.firstWhere((p) => p.brandId == 'chipotle');
      expect(chipotle.cardId, 'c2'); // c2 (product b) has the 5x chipotle rule
      expect(chipotle.rate, 5);
      expect(chipotle.isBonus, isTrue);
    });

    test('a no-bonus brand falls to the catch-all card in the tail', () {
      final picks = ranker(catalog, links).bestCardByBrand();
      final acme = picks.firstWhere((p) => p.brandId == 'acme');
      expect(acme.cardId, 'c2'); // highest baseline (1.5%)
      expect(acme.rate, 1.5);
      expect(acme.isBonus, isFalse);
    });

    test('wins sort ahead of the baseline tail', () {
      final picks = ranker(catalog, links).bestCardByBrand();
      final iChipotle = picks.indexWhere((p) => p.brandId == 'chipotle');
      final iAcme = picks.indexWhere((p) => p.brandId == 'acme');
      expect(iChipotle, lessThan(iAcme));
    });

    test('a wallet with no baseline drops a brand with no applicable rule', () {
      final noBaseline = snap([
        rule(
          'a',
          'a#brand',
          RewardRuleKind.brand,
          category: RewardCategory.dining,
          brand: 'chipotle',
          rate: 5,
        ),
      ]);
      final picks = ranker(noBaseline, [
        link('c1', 'a', 'Card A'),
      ]).bestCardByBrand();
      final ids = picks.map((p) => p.brandId);
      expect(ids, contains('chipotle')); // brand rule still applies
      expect(ids, isNot(contains('acme'))); // no rule, no baseline → dropped
    });
  });

  group('foreign-travel mode (N7)', () {
    // Two cards, identical 2% baseline; card B carries a 3% foreign-tx fee.
    final s = CatalogSnapshot(
      products: {
        'A': const CardProduct(
          id: 'A',
          issuer: 'x',
          displayName: 'A',
          catalogVersion: 't',
          // Explicit: omitting this now means *unknown*, not 0%.
          foreignTxFeePct: 0.0,
        ),
        'B': const CardProduct(
          id: 'B',
          issuer: 'x',
          displayName: 'B',
          catalogVersion: 't',
          foreignTxFeePct: 3.0,
        ),
      },
      rulesByProduct: {
        'A': [rule('A', 'a', RewardRuleKind.baseline, rate: 2.0)],
        'B': [rule('B', 'b', RewardRuleKind.baseline, rate: 2.0)],
      },
      exclusionsByRule: const {},
      pointSystems: const {
        'usd': PointSystem(
          id: 'usd',
          displayName: 'usd',
          baselineCentValue: 1.0,
        ),
      },
    );
    final links = [link('cA', 'A', 'Card A'), link('cB', 'B', 'Card B')];

    test('at home the fee is ignored — the preference breaks the tie', () {
      final ranking = EngineRanker(
        snapshot: s,
        linkedCards: links,
        when: when,
        cardPreferenceOrder: const ['cB'],
      ).rewardRanking(RewardCategory.dining).general;
      expect(ranking.first.cardId, 'cB'); // equal rate → preferred card wins
    });

    test(
      'abroad the 3% FX fee sinks card B below A, overriding the preference',
      () {
        final ranking = EngineRanker(
          snapshot: s,
          linkedCards: links,
          when: when,
          cardPreferenceOrder: const ['cB'],
          currentCountry: 'FR',
        ).rewardRanking(RewardCategory.dining).general;
        expect(ranking.first.cardId, 'cA'); // no-FX-fee card wins abroad
      },
    );

    test('the everyday pick also pays the FX fee abroad', () {
      EngineRanker r({required bool abroad}) => EngineRanker(
        snapshot: s,
        linkedCards: links,
        when: when,
        cardPreferenceOrder: const ['cB'],
        currentCountry: abroad ? 'FR' : 'US',
      );
      expect(r(abroad: false).bestCatchAllCard()?.id, 'cB');
      expect(r(abroad: true).bestCatchAllCard()?.id, 'cA');
    });
  });

  group('a pick that costs more than it earns', () {
    // One card: 1% everywhere, 2% dining, 4% at Chipotle, 2.5% fee abroad.
    EngineRanker one({
      String country = 'CA',
      double? fee = 2.5,
      String ps = 'usd',
      double cent = 1,
    }) => EngineRanker(
      snapshot: CatalogSnapshot(
        products: {
          'p': CardProduct(
            id: 'p',
            issuer: 'x',
            displayName: 'P',
            catalogVersion: 't',
            foreignTxFeePct: fee,
          ),
        },
        rulesByProduct: {
          'p': [
            rule('p', 'base', RewardRuleKind.baseline, rate: 1, ps: ps),
            rule(
              'p',
              'dining',
              RewardRuleKind.category,
              category: RewardCategory.dining,
              rate: 2,
              ps: ps,
            ),
            rule(
              'p',
              'brand',
              RewardRuleKind.brand,
              category: RewardCategory.dining,
              brand: 'chipotle',
              rate: 4,
              ps: ps,
            ),
            rule(
              'p',
              'losing-brand',
              RewardRuleKind.brand,
              category: RewardCategory.dining,
              brand: 'losing-diner',
              rate: 2.2,
              ps: ps,
            ),
          ],
        },
        exclusionsByRule: const {
          'dining': {'unlisted-diner'},
        },
        pointSystems: {
          ps: PointSystem(id: ps, displayName: ps, baselineCentValue: cent),
        },
      ),
      linkedCards: [link('c', 'p', 'Card')],
      when: when,
      currentCountry: country,
    );

    setUp(
      () =>
          applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync()),
    );

    tearDown(resetBrandRegistry);

    test('every pick carries what it costs, and none when it earns', () {
      final r = one();
      final lookup = r.bestCardByCategory();
      expect(lookup.byCategory[RewardCategory.dining]!.cost, 0.5);
      expect(lookup.byCategory[RewardCategory.other]!.cost, 1.5);
      expect(lookup.byBrand['chipotle']!.cost, isNull);
      expect(lookup.byBrand['losing-diner']!.cost, 0.3);
      expect(r.bestCatchAllCard()!.cost, 1.5);
      final tiles = {for (final p in r.bestCardByCategoryAll()) p.category: p};
      expect(tiles[RewardCategory.dining]!.cost, 0.5);
      expect(tiles[RewardCategory.grocery]!.cost, 1.5);
      final brands = {for (final p in r.bestCardByBrand()) p.brandId: p};
      expect(brands['chipotle']!.cost, isNull);
      expect(brands['walmart']!.cost, 1.5);
      // Stores with their own network rules are resolved on their own path.
      expect(lookup.byBrand['costco']!.cost, 1.5);
      expect(lookup.byBrand['unlisted-diner']!.cost, 1.5);
      // Coffee has no rule of its own: it earns the dining rate.
      expect(lookup.byCategory[RewardCategory.coffee]!.cost, 0.5);
      // The raw rate and the order are untouched.
      expect(r.bestCatchAllCard()!.rate, 1);
    });

    test('nothing costs at home, with an unknown fee, or as `other`', () {
      for (final r in [
        one(country: 'US'),
        one(fee: null),
        one(ps: 'other', cent: 0),
      ]) {
        expect(r.bestCatchAllCard()!.cost, isNull);
        final lookup = r.bestCardByCategory();
        expect(
          [
            ...lookup.byCategory.values,
            ...lookup.byBrand.values,
          ].map((e) => e.cost),
          everyElement(isNull),
        );
        expect(
          r.bestCardByCategoryAll().map((p) => p.cost),
          everyElement(isNull),
        );
        expect(r.bestCardByBrand().map((p) => p.cost), everyElement(isNull));
      }
    });

    test('the rule rounds to the one decimal shown', () {
      expect(costAfterFees(RewardKind.cash, -1.5), 1.5);
      expect(costAfterFees(RewardKind.points, -1.56), 1.6);
      expect(costAfterFees(RewardKind.cash, -0.04), isNull);
      expect(costAfterFees(RewardKind.cash, 0), isNull);
      expect(costAfterFees(RewardKind.cash, 2), isNull);
      expect(costAfterFees(RewardKind.other, -3), isNull);
      expect(unratedLine('X', 1, 1.5), 'Lowest cost: X · 1.5% after fees');
      expect(unratedLine('X', 1, 2), 'Lowest cost: X · 2% after fees');
      expect(unratedLine('X', null, 0), 'No foreign fee: X');
      expect(unratedLine('X', null, null), 'X · value unknown');
      expect(unratedLine('X', 1, null), isNull);
    });
  });

  group('a card without rewards is cheaper than a losing one', () {
    // A losing card in Canada: 1% everywhere, 2% dining, 2.5% fee.
    const losing = CardProduct(
      id: 'p',
      issuer: 'x',
      displayName: 'P',
      network: 'Mastercard',
      catalogVersion: 't',
      foreignTxFeePct: 2.5,
    );
    CardProduct plain(
      String id, {
      double? fee = 0,
      String? network = 'Mastercard',
      String? currency,
    }) => CardProduct(
      id: id,
      issuer: 'x',
      displayName: id,
      network: network,
      catalogVersion: 't',
      foreignTxFeePct: fee,
      currency: currency,
    );
    EngineRanker wallet(
      List<CardProduct> others, {
      String country = 'CA',
      List<RewardRule> rules = const [],
      List<String> pref = const [],
      bool withLosing = true,
    }) {
      final products = [if (withLosing) losing, ...others];
      return EngineRanker(
        snapshot: CatalogSnapshot(
          products: {for (final p in products) p.id: p},
          rulesByProduct: {
            'p': [
              rule('p', 'base', RewardRuleKind.baseline, rate: 1),
              rule(
                'p',
                'dining',
                RewardRuleKind.category,
                category: RewardCategory.dining,
                rate: 2,
              ),
              rule(
                'p',
                'brand',
                RewardRuleKind.brand,
                category: RewardCategory.dining,
                brand: 'chipotle',
                rate: 4,
              ),
            ],
            for (final r in rules)
              r.productId: [
                for (final s in rules)
                  if (s.productId == r.productId) s,
              ],
          },
          exclusionsByRule: const {},
          pointSystems: const {
            'usd': PointSystem(
              id: 'usd',
              displayName: 'usd',
              baselineCentValue: 1,
            ),
            'other': PointSystem(
              id: 'other',
              displayName: 'other',
              baselineCentValue: 0,
            ),
          },
        ),
        linkedCards: [for (final p in products) link(p.id, p.id, p.id)],
        when: when,
        currentCountry: country,
        cardPreferenceOrder: pref,
      );
    }

    /// What every pick path names, as "id rate cost".
    Set<String> picks(EngineRanker r) {
      final lookup = r.bestCardByCategory();
      return {
        for (final e in [
          ?lookup.byCategory[RewardCategory.dining],
          lookup.byCategory[RewardCategory.other]!,
          // None where its stores take no card of the wallet.
          ?lookup.byBrand['costco'],
        ])
          '${e.id} ${e.rate} ${e.cost}',
        for (final p in r.bestCardByCategoryAll())
          '${p.cardId} ${p.rate} ${p.cost}',
        for (final p in r.bestCardByBrand())
          if (p.brandId != 'chipotle') '${p.cardId} ${p.rate} ${p.cost}',
        if (r.bestCatchAllCard() case final c?) '${c.id} ${c.rate} ${c.cost}',
      };
    }

    setUp(
      () =>
          applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync()),
    );
    tearDown(resetBrandRegistry);

    test('every pick names it, without a rate and as no bonus', () {
      final r = wallet([plain('z')]);
      expect(picks(r), {'z null 0.0'});
      expect(r.bestCardByCategoryAll().any((p) => p.isBonus), isFalse);
      final brands = r.bestCardByBrand();
      expect(brands.where((p) => p.isBonus).map((p) => p.brandId), [
        'chipotle',
      ]);
      // 4% still earns after the fee.
      expect(brands.first.cardId, 'p');
      expect(brands.first.rate, 4);
    });

    test('also a card that bills in the currency used there', () {
      expect(picks(wallet([plain('z', fee: null, currency: 'CAD')])), {
        'z null 0.0',
      });
    });

    test('never at home, or for a fee that is charged or unknown', () {
      final z = plain('z');
      expect(picks(wallet([z], country: 'US')), {'p 1.0 null', 'p 2.0 null'});
      for (final fee in [null, 3.0]) {
        expect(picks(wallet([plain('z', fee: fee)])), {
          'p 1.0 1.5',
          'p 2.0 0.5',
        });
      }
    });

    test('never a store card: other stores may not take it', () {
      expect(picks(wallet([plain('z', network: null)])), {
        'p 1.0 1.5',
        'p 2.0 0.5',
      });
    });

    test('never at a store that refuses its network', () {
      final r = wallet([plain('z', network: 'Visa')]);
      final costco = r.bestCardByCategory().byBrand['costco']!;
      expect((costco.id, costco.cost), ('p', 1.5));
      final sheet = r.rewardRanking(
        RewardCategory.wholesale,
        brandFilter: 'costco',
      );
      expect(sheet.general.map((e) => e.cardId), ['p']);
    });

    test('never where the store refuses the losing card too', () {
      final r = wallet(
        [plain('q', fee: 2.5, network: 'Visa'), plain('z', network: 'Visa')],
        rules: [rule('q', 'q', RewardRuleKind.baseline, rate: 1)],
        withLosing: false,
      );
      expect(r.bestCatchAllCard()?.id, 'z');
      expect(r.bestCardByCategory().byBrand['costco'], isNull);
      expect(
        r.bestCardByBrand().map((p) => p.brandId),
        isNot(contains('costco')),
      );
      final sheet = r.rewardRanking(
        RewardCategory.wholesale,
        brandFilter: 'costco',
      );
      expect(sheet.general.any((e) => e.noForeignFee || e.isBest), isFalse);
    });

    test('of several, the preferred one, else by name', () {
      final all = [plain('x'), plain('z'), plain('y')];
      expect(picks(wallet(all)), {'z null 0.0'});
      expect(picks(wallet(all.reversed.toList())), {'z null 0.0'});
      expect(picks(wallet(all, pref: ['x'])), {'x null 0.0'});
    });

    test('the ranking sheet lists it first, not as best', () {
      List<(String, bool, bool)> rows(EngineRanker r) => [
        for (final e in r.rewardRanking(RewardCategory.grocery).general)
          (e.cardId, e.noForeignFee, e.isBest),
      ];
      expect(rows(wallet([plain('y'), plain('z')])), [
        ('z', true, false),
        ('p', false, false),
      ]);
      expect(rows(wallet([plain('z')], country: 'US')), [('p', false, true)]);
    });

    group('with only `other` rewards', () {
      final rules = [
        rule('o', 'o', RewardRuleKind.baseline, rate: 4, ps: 'other'),
      ];

      test('it is named for its missing fee, on its own sheet row', () {
        final r = wallet([plain('o')], rules: rules);
        expect(picks(r), {'o null 0.0'});
        final rows = r.rewardRanking(RewardCategory.grocery).general;
        expect(rows.map((e) => (e.cardId, e.noForeignFee)), [
          ('o', true),
          ('p', false),
        ]);
        expect(rows.any((e) => e.isBest), isFalse);
      });

      test('an unknown value never wins over a known one', () {
        expect(
          picks(wallet([plain('o', fee: null)], rules: rules, pref: ['o'])),
          {'p 1.0 1.5', 'p 2.0 0.5'},
        );
      });

      test('the sheet lists it after every known value, never as best', () {
        List<(String, bool)> rows(EngineRanker r, [String? brand]) => [
          for (final e
              in r
                  .rewardRanking(RewardCategory.wholesale, brandFilter: brand)
                  .general)
            (e.cardId, e.isBest),
        ];
        // Its value counts as 0, so only its fee could rank it below a loser.
        final unknown = plain('o', fee: null);
        expect(rows(wallet([unknown], rules: rules)), [
          ('p', false),
          ('o', false),
        ]);
        expect(rows(wallet([unknown], rules: rules, withLosing: false)), [
          ('o', false),
        ]);
        // The free card first, then known, unknown and refused ones.
        expect(
          rows(
            wallet(
              [unknown, plain('z'), plain('v', network: 'Visa', fee: 2.5)],
              rules: [
                ...rules,
                rule('v', 'v', RewardRuleKind.baseline, rate: 2),
              ],
            ),
            'costco',
          ),
          [('z', false), ('p', false), ('o', false), ('v', false)],
        );
      });

      test('alone in the wallet it is still named, without a rate', () {
        for (final country in ['US', 'CA']) {
          expect(
            picks(
              wallet(
                [plain('o')],
                rules: rules,
                country: country,
                withLosing: false,
              ),
            ),
            {'o null null'},
          );
        }
      });
    });
  });

  group('foreign-travel mode — unknown fee is not a free pass', () {
    // Identical 2% baselines. K is *known* to charge nothing; U's fee was never
    // captured. Nothing is docked from either, so they tie on effective rate —
    // and the preference deliberately favours the unknown card, so only the
    // tie-break can separate them.
    final s = CatalogSnapshot(
      products: {
        'K': const CardProduct(
          id: 'K',
          issuer: 'x',
          displayName: 'K',
          catalogVersion: 't',
          foreignTxFeePct: 0.0,
        ),
        'U': const CardProduct(
          id: 'U',
          issuer: 'x',
          displayName: 'U',
          catalogVersion: 't',
        ),
      },
      rulesByProduct: {
        'K': [rule('K', 'k', RewardRuleKind.baseline, rate: 2.0)],
        'U': [rule('U', 'u', RewardRuleKind.baseline, rate: 2.0)],
      },
      exclusionsByRule: const {},
      pointSystems: const {
        'usd': PointSystem(
          id: 'usd',
          displayName: 'usd',
          baselineCentValue: 1.0,
        ),
      },
    );
    final links = [link('cK', 'K', 'Card K'), link('cU', 'U', 'Card U')];

    test('abroad, a known 0% beats an unknown fee', () {
      final ranking = EngineRanker(
        snapshot: s,
        linkedCards: links,
        when: when,
        cardPreferenceOrder: const ['cU'],
        currentCountry: 'FR',
      ).rewardRanking(RewardCategory.dining).general;
      expect(ranking.first.cardId, 'cK');
    });

    test('at home the distinction is ignored — preference wins', () {
      final ranking = EngineRanker(
        snapshot: s,
        linkedCards: links,
        when: when,
        cardPreferenceOrder: const ['cU'],
      ).rewardRanking(RewardCategory.dining).general;
      expect(ranking.first.cardId, 'cU');
    });

    test('an unknown fee is never invented as a cost', () {
      // U must keep its full 2%: docking a guessed fee would be the mirror
      // -image lie of claiming it charges nothing.
      final ranking = EngineRanker(
        snapshot: s,
        linkedCards: links,
        when: when,
        currentCountry: 'FR',
      ).rewardRanking(RewardCategory.dining).general;
      final u = ranking.firstWhere((r) => r.cardId == 'cU');
      expect(u.effectiveCentsPerDollar, 2.0);
    });
  });

  group('foreign fee per card in a wallet with US and Canadian cards', () {
    // The Canadian card earns more, but each card's fee costs more than the
    // difference, so whichever card is at home must win.
    CardProduct product(String id, String? country, double? fee) => CardProduct(
      id: id,
      issuer: 'x',
      displayName: id,
      catalogVersion: 't',
      country: country,
      foreignTxFeePct: fee,
    );
    CatalogSnapshot mixed({
      double? usFee = 3,
      double? caFee = 2.5,
      double usRate = 1.5,
    }) => CatalogSnapshot(
      products: {
        // No country: a catalog from before Canada, read as American.
        'us': product('us', null, usFee),
        'us2': product('us2', 'US', usFee),
        'ca': product('ca', 'CA', caFee),
      },
      rulesByProduct: {
        'us': [rule('us', 'u', RewardRuleKind.baseline, rate: usRate)],
        'us2': [rule('us2', 'u2', RewardRuleKind.baseline, rate: 1)],
        'ca': [rule('ca', 'c', RewardRuleKind.baseline, rate: 2)],
      },
      exclusionsByRule: const {},
      pointSystems: const {
        'usd': PointSystem(id: 'usd', displayName: 'usd', baselineCentValue: 1),
      },
    );
    final us = link('cUs', 'us', 'US Card');
    final us2 = link('cUs2', 'us2', 'Other US Card');
    final ca = link('cCa', 'ca', 'CA Card');

    EngineRanker at(
      String? country, {
      CatalogSnapshot? snapshot,
      List<LinkedCard>? cards,
      String home = 'US',
      List<String> pref = const [],
    }) => EngineRanker(
      snapshot: snapshot ?? mixed(),
      linkedCards: cards ?? [us, ca],
      when: when,
      currentCountry: country,
      homeCountry: home,
      cardPreferenceOrder: pref,
    );
    Map<String, double> values(EngineRanker r) => {
      for (final c in r.rewardRanking(RewardCategory.dining).general)
        c.cardId: c.effectiveCentsPerDollar,
    };

    // The user's home must not matter once the location is known.
    for (final home in ['US', 'CA']) {
      test('at a US store only the Canadian card pays its fee, home $home', () {
        final r = at('US', home: home);
        expect(values(r), {'cUs': 1.5, 'cCa': -0.5});
        expect(r.bestCatchAllCard()?.id, 'cUs');
      });

      test('at a Canadian store only the US card pays it, home $home', () {
        final r = at('CA', home: home);
        expect(values(r), {'cCa': 2.0, 'cUs': -1.5});
        expect(r.bestCatchAllCard()?.id, 'cCa');
      });
    }

    test("without a location the user is in the wallet's country", () {
      final mostlyUs = at(null, cards: [us, us2, ca], home: 'CA');
      expect(values(mostlyUs), {'cUs': 1.5, 'cUs2': 1.0, 'cCa': -0.5});
      expect(mostlyUs.bestCatchAllCard()?.id, 'cUs');
      // An even split is decided by the home country.
      expect(values(at(null, home: 'CA')), {'cCa': 2.0, 'cUs': -1.5});
      expect(at(null, home: 'CA').bestCatchAllCard()?.id, 'cCa');
    });

    test('in a third country every card pays its fee', () {
      final r = at('FR');
      expect(values(r), {'cCa': -0.5, 'cUs': -1.5});
      expect(r.bestCatchAllCard()?.id, 'cCa');
    });

    group('tie-break on a known fee', () {
      test('a card at home beats a foreign one whose fee is unknown', () {
        // Neither fee was captured; at home that doesn't matter.
        final r = at(
          'US',
          snapshot: mixed(usFee: null, caFee: null, usRate: 2),
          pref: ['cCa'],
        );
        expect(values(r), {'cUs': 2.0, 'cCa': 2.0});
        expect(
          r.rewardRanking(RewardCategory.dining).general.first.cardId,
          'cUs',
        );
        expect(r.bestCatchAllCard()?.id, 'cUs');
      });

      test('a card at home and a known 0% are equally known', () {
        final r = at(
          'US',
          snapshot: mixed(usFee: null, caFee: 0, usRate: 2),
          pref: ['cCa'],
        );
        expect(
          r.rewardRanking(RewardCategory.dining).general.first.cardId,
          'cCa',
        );
        expect(r.bestCatchAllCard()?.id, 'cCa');
      });
    });
  });

  group('a US dollar card from Canada', () {
    CatalogSnapshot wallet({String? currency = 'USD', double? fee}) =>
        CatalogSnapshot(
          products: {
            'usd': CardProduct(
              id: 'usd',
              issuer: 'x',
              displayName: 'usd',
              catalogVersion: 't',
              country: 'CA',
              currency: currency,
              foreignTxFeePct: fee,
            ),
            'cad': const CardProduct(
              id: 'cad',
              issuer: 'x',
              displayName: 'cad',
              catalogVersion: 't',
              country: 'CA',
              currency: 'CAD',
              foreignTxFeePct: 2.5,
            ),
            'us': const CardProduct(
              id: 'us',
              issuer: 'x',
              displayName: 'us',
              catalogVersion: 't',
              country: 'US',
              currency: 'USD',
              foreignTxFeePct: 3,
            ),
          },
          rulesByProduct: {
            'usd': [rule('usd', 'usd', RewardRuleKind.baseline, rate: 1)],
            'cad': [rule('cad', 'cad', RewardRuleKind.baseline, rate: 1)],
            'us': [rule('us', 'us', RewardRuleKind.baseline, rate: 1)],
          },
          exclusionsByRule: const {},
          pointSystems: const {
            'usd': PointSystem(
              id: 'usd',
              displayName: 'usd',
              baselineCentValue: 1,
            ),
          },
        );
    final usd = link('cUsd', 'usd', 'US Dollar Card');
    final cad = link('cCad', 'cad', 'Everyday Card');
    final us = link('cUs', 'us', 'American Card');

    EngineRanker at(
      String? country,
      List<LinkedCard> cards, {
      CatalogSnapshot? snapshot,
      List<String> pref = const [],
    }) => EngineRanker(
      snapshot: snapshot ?? wallet(),
      linkedCards: cards,
      when: when,
      currentCountry: country,
      homeCountry: 'CA',
      cardPreferenceOrder: pref,
    );
    Map<String, double> values(EngineRanker r) => {
      for (final c in r.rewardRanking(RewardCategory.dining).general)
        c.cardId: c.effectiveCentsPerDollar,
    };

    test('converts at a Canadian store, not at a US one', () {
      final canada = at('CA', [usd, cad], pref: ['cUsd']);
      expect(values(canada), {'cCad': 1.0, 'cUsd': -1.5});
      expect(canada.bestCatchAllCard()?.id, 'cCad');
      final states = at('US', [usd, cad], pref: ['cCad']);
      expect(values(states), {'cUsd': 1.0, 'cCad': -1.5});
      expect(states.bestCatchAllCard()?.id, 'cUsd');
    });

    test('is still Canadian when nothing says where the user is', () {
      // The only card, so the wallet's country is the card's: Canada.
      expect(values(at(null, [usd])), {'cUsd': -1.5});
      expect(values(at('CA', [usd])), {'cUsd': -1.5});
      expect(values(at('US', [usd])), {'cUsd': 1.0});
      expect(at(null, [usd]).bestCatchAllCard()?.id, 'cUsd');
      expect(values(at(null, [usd, cad])), {'cCad': 1.0, 'cUsd': -1.5});
    });

    test('pays the assumed fee in a third country too', () {
      expect(values(at('FR', [usd, us])), {'cUsd': -1.5, 'cUs': -2.0});
    });

    test('a captured fee beats the assumed one', () {
      final s = wallet(fee: 1);
      expect(values(at('CA', [usd], snapshot: s)), {'cUsd': 0.0});
      expect(values(at('US', [usd], snapshot: s)), {'cUsd': 1.0});
    });

    // Catalogs that don't say USD yet: the fee stays unknown, never charged.
    for (final currency in ['CAD', null]) {
      test('labelled $currency it is as before: unknown fee in the US', () {
        final s = wallet(currency: currency);
        final canada = at('CA', [usd, cad], snapshot: s, pref: ['cUsd']);
        expect(values(canada), {'cUsd': 1.0, 'cCad': 1.0});
        expect(canada.bestCatchAllCard()?.id, 'cUsd');
        final states = at('US', [usd, us], snapshot: s, pref: ['cUsd']);
        expect(values(states), {'cUs': 1.0, 'cUsd': 1.0});
        expect(states.bestCatchAllCard()?.id, 'cUs');
      });
    }

    test('a US wallet is unchanged', () {
      for (final here in ['US', null]) {
        expect(values(at(here, [us])), {'cUs': 1.0});
      }
      expect(values(at('CA', [us])), {'cUs': -2.0});
    });
  });

  test('picks carry the reward unit: points read "4x", cash back "%"', () {
    final s = snap(
      [
        rule('gold', 'g-base', RewardRuleKind.baseline, rate: 1, ps: 'mr'),
        rule(
          'gold',
          'g-dine',
          RewardRuleKind.category,
          category: RewardCategory.dining,
          rate: 4,
          ps: 'mr',
        ),
        rule('cad-cash', 'c-base', RewardRuleKind.baseline, rate: 1, ps: 'cad'),
      ],
      ps: const {'mr': 2.0, 'cad': 1.0},
    );
    final r = ranker(s, [
      link('c1', 'gold', 'Gold'),
      link('c2', 'cad-cash', 'Cash'),
    ]);
    expect(
      r.bestCardByCategory().byCategory[RewardCategory.dining]?.currency,
      'POINTS',
    );
    final dining = r.bestCardByCategoryAll().firstWhere(
      (p) => p.category == RewardCategory.dining,
    );
    expect(dining.currency, 'POINTS');
    expect(r.bestCatchAllCard()?.currency, 'POINTS'); // 1x mr at 2¢ > 1% cad
    final cashOnly = ranker(s, [link('c2', 'cad-cash', 'Cash')]);
    expect(cashOnly.bestCatchAllCard()?.currency, 'USD');
  });

  group('floating-point near-ties and exclusions in bestCardByCategory (R3, R6)', () {
    test('floating-point near-ties within 1e-6 fall through to preference order (R6)', () {
      // 1 * 1.8 = 1.8 vs 3 * 0.6 = 1.7999999999999998 in IEEE-754 double.
      final nearTie = snap(
        [
          rule('a', 'a#b', RewardRuleKind.baseline, rate: 1, ps: 'p18'),
          rule('b', 'b#b', RewardRuleKind.baseline, rate: 3, ps: 'p06'),
        ],
        ps: const {'p18': 1.8, 'p06': 0.6},
      );
      final lookup = ranker(
        nearTie,
        [link('c1', 'a', 'Card A'), link('c2', 'b', 'Card B')],
        pref: const ['c2', 'c1'],
      ).bestCardByCategory();
      expect(lookup.byCategory[RewardCategory.other]?.id, 'c2');
    });

    test('bestCardByCategory populates travel/gas subcategories while respecting excludedCategories (R3)', () {
      final s = snap([
        RewardRule(
          ruleId: 'costco#travel',
          productId: 'costco',
          kind: RewardRuleKind.category,
          category: RewardCategory.travel,
          rate: 3,
          pointSystemId: 'usd',
          excludedCategories: const [RewardCategory.transit],
        ),
        RewardRule(
          ruleId: 'costco#gas',
          productId: 'costco',
          kind: RewardRuleKind.category,
          category: RewardCategory.gas,
          rate: 4,
          pointSystemId: 'usd',
          excludedCategories: const [RewardCategory.evCharging],
        ),
        rule('costco', 'costco#base', RewardRuleKind.baseline, rate: 1),
        rule('dc', 'dc#base', RewardRuleKind.baseline, rate: 2),
      ]);
      final lookup = ranker(s, [
        link('c1', 'costco', 'Costco Visa'),
        link('c2', 'dc', 'Double Cash'),
      ]).bestCardByCategory();

      // Non-excluded travel subcategories get the 3% travel bonus.
      expect(lookup.byCategory[RewardCategory.hotels]?.id, 'c1');
      expect(lookup.byCategory[RewardCategory.hotels]?.rate, 3);
      expect(lookup.byCategory[RewardCategory.airlines]?.id, 'c1');
      expect(lookup.byCategory[RewardCategory.carRentals]?.id, 'c1');

      // Excluded transit and evCharging do NOT get the excluded bonus in
      // byCategory (so callers fall back to catchAll = Double Cash 2%).
      expect(lookup.byCategory[RewardCategory.transit], isNull);
      expect(lookup.byCategory[RewardCategory.evCharging], isNull);
    });

    test(
      'brands in snapshot.exclusionsByRule are evaluated in byBrand (R3)',
      () {
        applyBrandsJson('''
        [
          {"brandId":"kroger-gas","displayName":"Kroger Fuel","category":"gas","aliases":["kroger fuel"]}
        ]
        ''');
        addTearDown(resetBrandRegistry);

        final s = CatalogSnapshot(
          products: {
            'costco': const CardProduct(
              id: 'costco',
              issuer: 'citi',
              displayName: 'Costco Visa',
              catalogVersion: 't',
            ),
            'dc': const CardProduct(
              id: 'dc',
              issuer: 'citi',
              displayName: 'Double Cash',
              catalogVersion: 't',
            ),
          },
          rulesByProduct: {
            'costco': [
              rule(
                'costco',
                'costco#gas',
                RewardRuleKind.category,
                category: RewardCategory.gas,
                rate: 4,
              ),
              rule('costco', 'costco#base', RewardRuleKind.baseline, rate: 1),
            ],
            'dc': [rule('dc', 'dc#base', RewardRuleKind.baseline, rate: 2)],
          },
          exclusionsByRule: const {
            'costco#gas': {'kroger-gas'},
          },
          pointSystems: const {
            'usd': PointSystem(
              id: 'usd',
              displayName: 'usd',
              baselineCentValue: 1.0,
            ),
          },
        );

        final lookup = ranker(s, [
          link('c1', 'costco', 'Costco Visa'),
          link('c2', 'dc', 'Double Cash'),
        ]).bestCardByCategory();

        // General gas winner is Costco Visa 4%, but at Kroger Fuel (excluded on
        // costco#gas) byBrand['kroger-gas'] resolves to Double Cash 2% with
        // brand: null (not a brand bonus).
        expect(lookup.byCategory[RewardCategory.gas]?.id, 'c1');
        expect(lookup.byBrand['kroger-gas']?.id, 'c2');
        expect(lookup.byBrand['kroger-gas']?.rate, 2);
        expect(lookup.byBrand['kroger-gas']?.brand, isNull);
      },
    );
  });
}
