import 'package:swipewise/models/card.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/offers/offer_models.dart';

/// Made-up offers and cards for the tests.

BankOffer sampleOffer(
  String store, {
  OfferBank bank = OfferBank.chase,
  double value = 10,
  bool isPercent = true,
  double? maxBack = 5,
  double? minSpend,
  int? maxUses,
  String? category = 'FOOD',
  String? endsOn = '2099-01-31',
  OfferChannel channel = OfferChannel.inStore,
  bool subscription = false,
  String? terms = 'All the terms.',
}) => BankOffer(
  bank: bank,
  id: store,
  store: store,
  isPercent: isPercent,
  value: value,
  maxBack: isPercent ? maxBack : null,
  minSpend: minSpend,
  maxUses: maxUses,
  category: category,
  endsOn: endsOn,
  endsAt: endsOn == null ? null : DateTime.parse('${endsOn}T23:59:59'),
  channel: channel,
  subscription: subscription,
  terms: terms,
);

/// [offer] on each of [cards]; U.S. Bank's one list when there are none.
OfferWithCards onCards(
  BankOffer offer,
  List<CardSummary> cards, {
  OfferState state = OfferState.added,
}) {
  OfferStatus status(String id) => OfferStatus(
    login: OfferLogin.first(offer.bank),
    offerId: offer.id,
    bankCardId: id,
    state: state,
  );
  return OfferWithCards(offer, [
    if (cards.isEmpty) (status: status(kAllBankCards), card: null),
    for (final c in cards)
      (
        status: status('bank-${c.cardId}'),
        card: OfferBankCard(
          bank: offer.bank,
          id: 'bank-${c.cardId}',
          label: c.name,
          lastFour: c.lastFour,
          walletCardId: c.cardId,
          matchedBy: 'auto',
        ),
      ),
  ]);
}

CardSummary sampleCard(
  String id,
  String name, {
  String provider = 'Chase',
  String? lastFour,
  String? network,
}) => CardSummary(
  cardId: id,
  source: 'manual',
  provider: provider,
  name: name,
  lastFour: lastFour,
  network: network,
  institutionId: 'manual:${provider.toLowerCase()}',
  accountType: 'Credit_Card',
  txCount: 0,
  balance: 0,
);

CategoryRewardRanking ranked(
  CardSummary card,
  double cents, {
  RewardKind kind = RewardKind.cash,
  String? refused,
  bool noForeignFee = false,
}) => CategoryRewardRanking(
  cardId: card.cardId,
  cardName: card.displayName,
  lastFour: card.lastFour,
  rate: cents,
  earnedRecently: 0,
  isBest: false,
  kind: kind,
  effectiveCentsPerDollar: cents,
  currency: kind == RewardKind.cash ? 'USD' : null,
  notAcceptedReason: refused,
  noForeignFee: noForeignFee,
);
