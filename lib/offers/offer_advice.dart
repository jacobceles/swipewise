import '../api/reward_category_mapper.dart';
import '../models/card.dart';
import '../models/insights.dart';
import '../models/reward_category.dart';
import 'offer_matcher.dart';
import 'offer_models.dart';

/// The offers of a wallet, ready to be asked "what is there at this store?".
///
/// Sure or nothing: an offer named at the wrong store is worse than one left
/// in the list. "Hyatt Las Vegas Hotels" is not every Hyatt. So either the
/// offer's whole name is a brand's and the store is that brand, or the names
/// are the same and the bank's category fits the place.
class OfferIndex {
  OfferIndex(this.all, [OfferMatcher? matcher])
    : _matcher = matcher ?? OfferMatcher() {
    for (final o in all) {
      if (o.usable.isEmpty) continue;
      final brand = _matcher.wholeBrand(o.offer.store);
      if (brand != null) {
        (_byBrand[brand] ??= []).add(o);
      } else {
        (_byName[OfferMatcher.key(o.offer.store)] ??= []).add(o);
      }
    }
  }

  static final empty = OfferIndex(const []);

  final List<OfferWithCards> all;
  final OfferMatcher _matcher;
  final _byBrand = <String, List<OfferWithCards>>{};
  final _byName = <String, List<OfferWithCards>>{};

  bool get isEmpty => _byBrand.isEmpty && _byName.isEmpty;

  /// Usable offers that are surely for this store, soonest end first.
  List<OfferWithCards> at({
    String? storeName,
    String? brandId,
    RewardCategory? category,
  }) {
    if (isEmpty) return const [];
    final brand =
        brandId ?? (storeName == null ? null : _matcher.brandOf(storeName));
    return [
      ...?_byBrand[brand],
      if (storeName != null && category != null)
        for (final o in _byName[OfferMatcher.key(storeName)] ?? const [])
          if (OfferMatcher.agrees(o.offer.category, category)) o,
    ];
  }

  /// Usable offers for every store of this kind ("Dining"), soonest end first.
  /// Only a store's page shows them: how the network files a store is the
  /// bank's word, so they should count there, not surely.
  List<OfferWithCards> forKind(RewardCategory category) => [
    for (final o in all)
      if (o.usable.isNotEmpty &&
          o.offer.worksInStore &&
          OfferMatcher.isForKind(o.offer, category))
        o,
  ];

  /// The [OfferWithCards.alertKey] of an offer [inStoreAt] returned, which may
  /// have left cards out.
  String alertKeyOf(OfferWithCards found) =>
      all.firstWhere((o) => identical(o.offer, found.offer)).alertKey;

  /// The one to name in a line under a store: usable by walking in, and only
  /// on the cards of [wallet] that the store takes.
  OfferWithCards? inStoreAt({
    required Map<String, CardSummary> wallet,
    String? storeName,
    String? brandId,
    RewardCategory? category,
  }) {
    if (isEmpty) return null;
    final brand =
        brandId ?? (storeName == null ? null : _matcher.brandOf(storeName));
    final taken = brand == null ? null : brandAcceptedNetworks(brand, 'US');
    bool takes(CardSummary? card) {
      final network = normalizeCardNetwork(card?.network);
      return taken == null ||
          taken.isEmpty ||
          network == null ||
          taken.contains(network);
    }

    for (final o in at(
      storeName: storeName,
      brandId: brand,
      category: category,
    )) {
      if (!o.offer.worksInStore) continue;
      if (o.coversAllCards) {
        final cards = wallet.values.where(
          (c) =>
              c.isCreditCard && OfferBank.forIssuer(c.provider) == o.offer.bank,
        );
        if (cards.isEmpty || cards.any(takes)) return o;
        continue;
      }
      if (o.eligibleUnclear) {
        // Whole, or it would name one card as the sure one.
        if (o.usable.any((c) => takes(wallet[c.card?.walletCardId]))) return o;
        continue;
      }
      final cards = [
        for (final c in o.usable)
          if (takes(wallet[c.card?.walletCardId])) c,
      ];
      if (cards.isNotEmpty) return OfferWithCards(o.offer, cards);
    }
    return null;
  }
}

/// What an arrival alert says after "Offer: ", as in "10% back, up to $5, on
/// Freedom Flex ••1234". [bestCardId] is the card the alert names already;
/// [cardOrder] the best cards there, to name the best one that has the offer.
String offerAlertText(
  OfferWithCards o,
  Map<String, CardSummary> wallet, {
  String? bestCardId,
  List<String> cardOrder = const [],
}) {
  final offer = o.offer;
  final min = offer.minSpend;
  final what = [
    offer.rewardText,
    if (offer.channel == OfferChannel.pump) 'at the pump',
    if (min != null) 'when you spend ${offerMoney(min)}',
  ].join(' ');
  final uses = offer.usesText;
  final cards = o.cardsToUse(wallet, order: cardOrder);
  final String on;
  if (o.eligibleUnclear) {
    on = 'on an eligible ${offer.bank.label} card';
  } else if (bestCardId != null &&
      cards.any((c) => c.walletCardId == bestCardId)) {
    on = 'on the same card';
  } else if (cards.isEmpty) {
    on = 'on your ${offer.bank.label} card';
  } else {
    final first = cards.first;
    final digits = first.lastFour == null ? '' : ' ••${first.lastFour}';
    final more = cards.length - 1;
    on =
        'on ${first.name}$digits'
        '${more == 0 ? '' : ' or $more more ${more == 1 ? 'card' : 'cards'}'}';
  }
  return what.contains(',') || min != null || uses != null
      ? [what, ?uses, on].join(', ')
      : '$what $on';
}

/// A wallet or bank card an offer can be used with.
typedef OfferCard = ({String name, String? lastFour, String? walletCardId});

extension OfferCardNames on OfferWithCards {
  /// The cards to pay with, by their name in the wallet when matched. Empty
  /// for a list that covers every eligible card. Those of [order] first, in it.
  List<OfferCard> cardsToUse(
    Map<String, CardSummary> wallet, {
    List<String> order = const [],
  }) {
    // One card can be on two logins.
    final seen = <String>{};
    final cards = <OfferCard>[
      for (final c in usable)
        if (c.card case final card?
            when card.walletCardId == null || seen.add(card.walletCardId!))
          (
            name: wallet[card.walletCardId]?.displayName ?? card.label,
            lastFour: card.lastFour ?? wallet[card.walletCardId]?.lastFour,
            walletCardId: wallet[card.walletCardId]?.cardId,
          ),
    ];
    return [
      for (final id in order) ...cards.where((c) => c.walletCardId == id),
      ...cards.where((c) => !order.contains(c.walletCardId)),
    ];
  }
}

/// "If you spend $20, you get about": the offer's card against the usual best.
class OfferComparison {
  const OfferComparison({
    required this.amount,
    required this.cardName,
    required this.withOffer,
    this.bestName,
    this.best,
    this.bestFrom,
  });

  final double amount;
  final String cardName;
  final double withOffer;

  /// Null when the offer is on the best card itself, or no card is best here.
  final String? bestName;
  final double? best;

  /// About the purchase from which [bestName] earns more than the offer's card
  /// with the offer, whose money back has an end. Null when that doesn't
  /// happen, or only at an amount that says nothing.
  final double? bestFrom;
}

/// Nobody weighs cards for the last dollar of a purchase this big.
const _bigPurchase = 500.0;

double? _bestFrom(BankOffer o, double cardCents, double bestCents) {
  final ahead = (bestCents - cardCents) / 100;
  final most = o.isPercent ? o.maxBack : o.value;
  // Behind by more than the offer's own percentage: it never catches up.
  if (ahead <= 0 || most == null || o.isPercent && o.value / 100 <= ahead) {
    return null;
  }
  final even = most / ahead;
  final least = o.minSpend ?? 0;
  if (even > _bigPurchase || even < least) return null;
  final round = (even / 5).round() * 5.0;
  return round == 0 || round < least ? null : round;
}

/// One offer on a store's page.
class StoreOffer {
  const StoreOffer(
    this.offer,
    this.cards,
    this.comparison, {
    this.forKind = false,
  });

  final OfferWithCards offer;
  final List<OfferCard> cards;

  /// Null when any part of it would be a guess.
  final OfferComparison? comparison;

  /// For every store of this kind ([OfferIndex.forKind]), not this one by name.
  final bool forKind;
}

/// [offers] against the store's [ranking]: without the cards the store
/// refuses, and with the comparison where every value in it is known.
///
/// The ranking itself never changes: an offer works once or a few times, the
/// best card every time.
List<StoreOffer> adviseOffers(
  List<OfferWithCards> offers,
  List<CategoryRewardRanking> ranking,
  Map<String, CardSummary> wallet, {
  List<OfferWithCards> forKind = const [],
}) {
  final byCard = {for (final r in ranking) r.cardId: r};
  final best = ranking.firstOrNull;
  final bestIsKnown =
      best != null &&
      best.kind != RewardKind.other &&
      best.notAcceptedReason == null &&
      !best.noForeignFee &&
      costAfterFees(best.kind, best.effectiveCentsPerDollar) == null;
  final out = <StoreOffer>[];
  final order = [for (final r in ranking) r.cardId];
  for (final o in {...offers, ...forKind}) {
    var cards = o.cardsToUse(wallet, order: order);
    if (cards.isNotEmpty) {
      cards = [
        for (final c in cards)
          if (byCard[c.walletCardId]?.notAcceptedReason == null) c,
      ];
      if (cards.isEmpty) continue;
    }
    // One list for all eligible cards, and the bank doesn't say which those
    // are: only with a single card of that bank is it surely this one.
    final payWith = o.coversAllCards
        ? [
            for (final c in wallet.values)
              if (c.isCreditCard &&
                  OfferBank.forIssuer(c.provider) == o.offer.bank)
                c.cardId,
          ]
        : [for (final c in cards) ?c.walletCardId];
    if (o.coversAllCards &&
        payWith.isNotEmpty &&
        payWith.every((id) => byCard[id]?.notAcceptedReason != null)) {
      continue;
    }
    final known =
        [
          if (!o.eligibleUnclear || o.coversAllCards && payWith.length == 1)
            for (final id in payWith)
              if (byCard[id] case final r?
                  when r.kind != RewardKind.other &&
                      r.notAcceptedReason == null)
                r,
        ]..sort(
          (a, b) =>
              b.effectiveCentsPerDollar.compareTo(a.effectiveCentsPerDollar),
        );
    OfferComparison? comparison;
    if (known.firstOrNull case final card? when bestIsKnown) {
      final min = o.offer.minSpend ?? 0;
      final amount = min > 20 ? min : 20.0;
      double reward(CategoryRewardRanking r) =>
          amount * r.effectiveCentsPerDollar / 100;
      final same = card.cardId == best.cardId;
      comparison = OfferComparison(
        amount: amount,
        cardName: card.cardName ?? 'Card',
        withOffer: o.offer.backOn(amount)! + reward(card),
        bestName: same ? null : best.cardName ?? 'Card',
        best: same ? null : reward(best),
        bestFrom: same
            ? null
            : _bestFrom(
                o.offer,
                card.effectiveCentsPerDollar,
                best.effectiveCentsPerDollar,
              ),
      );
    }
    out.add(StoreOffer(o, cards, comparison, forKind: forKind.contains(o)));
  }
  return out;
}
