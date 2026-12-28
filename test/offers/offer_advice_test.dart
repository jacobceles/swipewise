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
