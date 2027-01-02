import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/reward_category_mapper.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/offers/offer_advice.dart';
import 'package:swipewise/offers/offer_models.dart';

import 'offer_samples.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  setUpAll(() async {
    await initCategoryRegistry();
    await initBrandRegistry();
  });

  final flex = sampleCard('flex', 'Freedom Flex', lastFour: '1234');
  final sapphire = sampleCard('sap', 'Sapphire Preferred', lastFour: '5678');
  final altitude = sampleCard('alt', 'Altitude Go', provider: 'U.S. Bank');
  final cashPlus = sampleCard('cp', 'Cash+', provider: 'U.S. Bank');
  final wallet = {
    for (final c in [flex, sapphire, altitude]) c.cardId: c,
  };
  final ranking = [
    ranked(sapphire, 3.8, kind: RewardKind.points),
    ranked(altitude, 3.2),
    ranked(flex, 3),
  ];

  test('on \$20: the offer and its card against the usual best', () {
    final c = adviseOffers(
      [
        onCards(sampleOffer('Harvest Bowl'), [flex]),
      ],
      ranking,
      wallet,
    ).single.comparison!;
    expect(c.amount, 20);
    expect(c.cardName, 'Freedom Flex');
    expect(c.withOffer, closeTo(2.60, 0.001));
    expect(c.bestName, 'Sapphire Preferred');
    expect(c.best, closeTo(0.76, 0.001));
  });

  test('a higher minimum sets the amount, a maximum holds', () {
    final both = adviseOffers(
      [
        onCards(sampleOffer('A', isPercent: false, value: 10, minSpend: 50), [
          flex,
        ]),
        onCards(sampleOffer('B', value: 50, maxBack: 4), [flex]),
      ],
      ranking,
      wallet,
    );
    expect(both.first.comparison!.amount, 50);
    expect(both.first.comparison!.withOffer, closeTo(11.5, 0.001));
    expect(both.last.comparison!.withOffer, closeTo(4.6, 0.001));
  });

  test('on the best card itself there is nothing to compare with', () {
    final c = adviseOffers(
      [
        onCards(sampleOffer('A'), [flex, sapphire]),
      ],
      ranking,
      wallet,
    ).single.comparison!;
    expect(
      (c.cardName, c.bestName, c.best),
      ('Sapphire Preferred', null, null),
    );
  });

  test('U.S. Bank: only with one card of that bank', () {
    final offer = [onCards(sampleOffer('A', bank: OfferBank.usBank), const [])];
    expect(
      adviseOffers(offer, ranking, wallet).single.comparison!.cardName,
      'Altitude Go',
    );
    final two = {...wallet, 'cp': cashPlus};
    expect(
      adviseOffers(offer, [
        ...ranking,
        ranked(cashPlus, 1),
      ], two).single.comparison,
      isNull,
    );
  });

  test('no comparison when a value would be a guess', () {
    final offer = [
      onCards(sampleOffer('A'), [flex]),
    ];
    OfferComparison? with_(List<CategoryRewardRanking> r) =>
        adviseOffers(offer, r, wallet).single.comparison;
    expect(with_([ranked(sapphire, 3.8)]), isNull, reason: 'card not ranked');
    expect(
      with_([ranked(sapphire, 0, kind: RewardKind.other), ranked(flex, 3)]),
      isNull,
      reason: 'the best has no known value',
    );
    expect(
      with_([ranked(sapphire, 1, noForeignFee: true), ranked(flex, 3)]),
      isNull,
    );
    expect(with_(const []), isNull);
  });

  test('a card the store refuses is not offered', () {
    final r = [ranked(altitude, 2), ranked(flex, 3, refused: 'Visa only')];
    expect(
      adviseOffers(
        [
          onCards(sampleOffer('A'), [flex]),
        ],
        r,
        wallet,
      ),
      isEmpty,
    );
    final left = adviseOffers(
      [
        onCards(sampleOffer('A'), [flex, sapphire]),
      ],
      r,
      wallet,
    ).single;
    expect(left.cards.map((c) => c.name), ['Sapphire Preferred']);
  });

  test("a bank's offer is left out where the store refuses all its cards", () {
    final o = [onCards(sampleOffer('A', bank: OfferBank.usBank), [])];
    final only = {'altitude': altitude};
    List<StoreOffer> at(String? refused) =>
        adviseOffers(o, [ranked(altitude, 2, refused: refused)], only);
    expect(at('Visa only'), isEmpty);
    expect(at(null), hasLength(1));
  });

  test('a store row names only what works by walking in', () {
    OfferWithCards? named(OfferWithCards o) => OfferIndex([o]).inStoreAt(
      wallet: wallet,
      storeName: 'Harvest Bowl',
      category: RewardCategory.dining,
    );
    OfferWithCards bowl(OfferChannel channel, {bool subscription = false}) =>
        onCards(
          sampleOffer(
            'Harvest Bowl',
            channel: channel,
            subscription: subscription,
          ),
          [flex],
        );
    expect(named(bowl(OfferChannel.inStore)), isNotNull);
    expect(named(bowl(OfferChannel.both)), isNotNull);
    expect(named(bowl(OfferChannel.online)), isNull);
    expect(named(bowl(OfferChannel.unknown)), isNull);
    expect(named(bowl(OfferChannel.inStore, subscription: true)), isNull);
  });

  test('a store row and an alert name only cards the store takes', () {
    final master = sampleCard('m', 'Mastercard One', network: 'Mastercard');
    final visa = sampleCard('v', 'Visa One', network: 'Visa Signature');
    final usBank = sampleCard(
      'u',
      'Altitude Go',
      provider: 'U.S. Bank',
      network: 'Mastercard',
    );
    OfferWithCards? at(String store, OfferWithCards o, List<CardSummary> all) =>
        OfferIndex([o]).inStoreAt(
          wallet: {for (final c in all) c.cardId: c},
          storeName: store,
          category: RewardCategory.wholesale,
        );
    final costco = sampleOffer('Costco', category: 'WHOLESALE');
    expect(at('Costco Wholesale', onCards(costco, [master]), [master]), isNull);
    expect(
      at('Costco Wholesale', onCards(costco, [master, visa]), [
        master,
        visa,
      ])!.usable.map((c) => c.card!.walletCardId),
      ['v'],
    );
    // The bank's one list for every eligible card.
    final anyCard = sampleOffer('Costco', bank: OfferBank.usBank);
    expect(at('Costco', onCards(anyCard, []), [usBank]), isNull);
    expect(at('Costco', onCards(anyCard, []), [usBank, visa]), isNull);
    // No rule about the store, or an unknown network, rules nothing out.
    expect(
      at('Starbucks', onCards(sampleOffer('Starbucks'), [master]), [master]),
      isNotNull,
    );
    expect(at('Costco', onCards(costco, [flex]), [flex]), isNotNull);
  });

  test('what an alert says about an offer', () {
    String says(OfferWithCards o, {String? best}) =>
        offerAlertText(o, wallet, bestCardId: best);
    final o = onCards(sampleOffer('A'), [flex]);
    expect(says(o), '10% back, up to \$5, on Freedom Flex ••1234');
    expect(says(o, best: 'sap'), says(o));
    expect(says(o, best: 'flex'), '10% back, up to \$5, on the same card');
    BankOffer ten({double? min, OfferChannel channel = OfferChannel.both}) =>
        sampleOffer(
          'A',
          value: 10,
          isPercent: false,
          minSpend: min,
          channel: channel,
        );
    expect(
      says(onCards(ten(), [flex, sapphire])),
      '\$10 back on Freedom Flex ••1234 or 1 more card',
    );
    expect(
      says(onCards(ten(min: 50), [flex])),
      '\$10 back when you spend \$50, on Freedom Flex ••1234',
    );
    expect(
      says(onCards(ten(channel: OfferChannel.pump), [flex]), best: 'flex'),
      '\$10 back at the pump on the same card',
    );
    expect(
      says(onCards(sampleOffer('A', bank: OfferBank.usBank), []), best: 'alt'),
      '10% back, up to \$5, on an eligible U.S. Bank card',
    );
  });

  test('an alert says how often an offer works, when the bank does', () {
    String says(int? uses, {bool percent = true}) => offerAlertText(
      onCards(sampleOffer('A', maxUses: uses, isPercent: percent), [flex]),
      wallet,
      bestCardId: 'flex',
    );
    expect(says(null), '10% back, up to \$5, on the same card');
    expect(says(1), '10% back, up to \$5, works once, on the same card');
    expect(says(3), '10% back, up to \$5, up to 3 times, on the same card');
    expect(says(1, percent: false), '\$10 back, works once, on the same card');
  });

  test('of several cards with the offer, the best one there is named', () {
    final o = onCards(sampleOffer('A'), [flex, sapphire]);
    String says(List<String> order) =>
        offerAlertText(o, wallet, bestCardId: 'alt', cardOrder: order);
    expect(
      says(['alt', 'sap', 'flex']),
      '10% back, up to \$5, on Sapphire Preferred ••5678 or 1 more card',
    );
    // Not known: as the bank lists them. One that isn't ranked comes last.
    expect(says(const []), contains('on Freedom Flex'));
    expect(says(['alt']), contains('on Freedom Flex'));
    expect(says(['sap']), contains('on Sapphire Preferred'));
    expect(adviseOffers([o], ranking, wallet).single.cards.map((c) => c.name), [
      'Sapphire Preferred',
      'Freedom Flex',
    ]);
  });

  group('the purchase from which another card earns more', () {
    double? from(
      BankOffer o, {
      double card = 1,
      double best = 5,
      RewardKind kind = RewardKind.cash,
    }) => adviseOffers(
      [
        onCards(o, [flex]),
      ],
      [ranked(sapphire, best, kind: kind), ranked(flex, card)],
      wallet,
    ).single.comparison?.bestFrom;
    BankOffer back(double dollars, {double? min}) =>
        sampleOffer('A', isPercent: false, value: dollars, minSpend: min);

    test('is where the lead of the other card eats up the most back', () {
      // \$4 most, 4 cents a dollar behind.
      expect(from(sampleOffer('A', maxBack: 4)), 100);
      expect(from(back(3)), 75);
      expect(from(back(2.9)), 75, reason: 'to the nearest \$5');
      expect(from(back(3, min: 75)), 75);
      // What the page says holds on both sides of it.
      final o = sampleOffer('A', maxBack: 4);
      double withOffer(double on) => o.backOn(on)! + on * 0.01;
      expect(withOffer(95), greaterThan(95 * 0.05));
      expect(withOffer(105), lessThan(105 * 0.05));
    });

    test('is not said where it would be wrong or says nothing', () {
      expect(from(sampleOffer('A', maxBack: null)), isNull, reason: 'no end');
      expect(from(back(3, min: 80)), isNull, reason: 'under the minimum');
      expect(
        from(back(3.08, min: 76)),
        isNull,
        reason: 'about \$75 is under the minimum too',
      );
      expect(from(back(21)), isNull, reason: 'over \$500');
      expect(from(back(0.05)), isNull, reason: 'at once');
      expect(from(back(3), card: 5), isNull, reason: 'the same rate');
      expect(
        from(sampleOffer('A', value: 3, maxBack: 4)),
        isNull,
        reason: 'the other card earns more at any amount',
      );
      expect(from(back(3), kind: RewardKind.other), isNull);
      final same = adviseOffers(
        [
          onCards(back(3), [sapphire]),
        ],
        ranking,
        wallet,
      ).single.comparison!;
      expect(same.bestFrom, isNull, reason: 'the offer is on the best card');
    });
  });

  group('an offer for a whole kind of store', () {
    BankOffer kind(String name, {OfferChannel channel = OfferChannel.both}) =>
        sampleOffer(
          name,
          bank: OfferBank.usBank,
          category: 'Shopping',
          channel: channel,
        );
    List<String> shown(List<BankOffer> offers, RewardCategory at) => [
      for (final o in OfferIndex([
        for (final o in offers) onCards(o, [altitude]),
      ]).forKind(at))
        o.offer.store,
    ];

    test('is found for its own kinds only', () {
      final all = [
        kind('Dining'),
        kind('Grocery'),
        kind('Home Improvement'),
        kind('Travel'),
      ];
      expect(shown(all, RewardCategory.dining), ['Dining']);
      expect(shown(all, RewardCategory.coffee), ['Dining']);
      expect(shown(all, RewardCategory.grocery), ['Grocery']);
      expect(shown(all, RewardCategory.homeImprovement), ['Home Improvement']);
      for (final other in RewardCategory.values.toSet().difference({
        RewardCategory.dining,
        RewardCategory.coffee,
        RewardCategory.grocery,
        RewardCategory.homeImprovement,
      })) {
        expect(shown(all, other), isEmpty, reason: other.name);
      }
    });

    test('is not a store whose name has the word, nor one for online', () {
      expect(
        shown([
          kind('Dining Room Supply'),
          kind('Grocery Outlet'),
          kind('Dining', channel: OfferChannel.online),
          sampleOffer('Dining'), // A Chase offer is always one store's.
        ], RewardCategory.dining),
        isEmpty,
      );
      expect(
        OfferIndex([
          onCards(kind('Dining'), [altitude], state: OfferState.used),
        ]).forKind(RewardCategory.dining),
        isEmpty,
      );
    });

    test('is never named in a store list or an alert', () {
      final index = OfferIndex([onCards(kind('Dining'), const [])]);
      expect(
        index.inStoreAt(
          wallet: wallet,
          storeName: 'Harvest Bowl',
          category: RewardCategory.dining,
        ),
        isNull,
      );
      expect(
        index.at(storeName: 'Harvest Bowl', category: RewardCategory.dining),
        isEmpty,
      );
    });

    test("is marked as such, after the store's own", () {
      final dining = onCards(kind('Dining'), [altitude]);
      final own = onCards(sampleOffer('Harvest Bowl'), [flex]);
      final advice = adviseOffers([own], ranking, wallet, forKind: [dining]);
      expect(advice.map((a) => a.forKind), [false, true]);
      expect(advice.last.comparison!.cardName, 'Altitude Go');
    });
  });

  test('an offer that is used or not added is not named', () {
    for (final state in [
      OfferState.used,
      OfferState.available,
      OfferState.failed,
    ]) {
      final index = OfferIndex([
        onCards(sampleOffer('Starbucks'), [flex], state: state),
      ]);
      expect(index.at(storeName: 'Starbucks'), isEmpty, reason: '$state');
    }
  });

  test('on one card: used there, still open on another', () {
    final o = OfferWithCards(sampleOffer('A'), [
      ...onCards(sampleOffer('A'), [flex], state: OfferState.used).cards,
      ...onCards(sampleOffer('A'), [sapphire]).cards,
    ]);
    expect(o.isUsed, isFalse);
    expect(o.on('flex')!.isUsed, isTrue);
    expect(o.on('sap')!.isUsed, isFalse);
    expect(o.on('alt'), isNull);
  });
}
