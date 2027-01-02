/// The banks whose offers the app can read. The [id] is stored, never shown.
enum OfferBank {
  chase('chase', 'Chase'),
  usBank('usbank', 'U.S. Bank');

  const OfferBank(this.id, this.label);

  final String id;
  final String label;

  /// The one site the offers are on.
  String get host => _hosts[this]!;

  static const _hosts = {
    chase: 'secure.chase.com',
    usBank: 'onlinebanking.usbank.com',
  };

  /// Where the script runs (`OfferSite.scriptArea` in `OfferBankPlugin.kt`).
  bool hasScriptAt(String host, String place) =>
      host == _hosts[this] &&
      place.startsWith(switch (this) {
        chase => '/web/auth/dashboard#/dashboard/',
        usBank => '/digital/servicing/dominjection/',
      });

  /// Past the sign-in, on whatever page.
  bool isSignedInAt(String host, String place) =>
      host == _hosts[this] &&
      place.startsWith(switch (this) {
        chase => '/web/auth/dashboard#/dashboard/',
        usBank => '/digital/servicing/',
      });

  static OfferBank? byId(String? id) {
    for (final bank in values) {
      if (bank.id == id) return bank;
    }
    return null;
  }

  /// The bank a wallet card or catalog issuer belongs to, by [name].
  static OfferBank? forIssuer(String? name) {
    final plain = (name ?? '').toLowerCase().replaceAll(RegExp('[^a-z]'), '');
    if (plain.startsWith('chase') || plain.startsWith('jpmorganchase')) {
      return chase;
    }
    if (plain.startsWith('usbank')) return usBank;
    return null;
  }
}

/// One sign-in at a bank. Someone can have two, like a personal and a business
/// one, each with its own cards and list. The [id] is stored as
/// `connection_id`: the bank's own for the first, the bank's and a random end
/// for any other.
class OfferLogin {
  const OfferLogin._(this.bank, this.id);
  OfferLogin.first(OfferBank bank) : this._(bank, bank.id);
  OfferLogin.other(OfferBank bank, String end)
    : this._(bank, '${bank.id}:$end');

  final OfferBank bank;
  final String id;

  static OfferLogin? byId(String? id) {
    final bank = OfferBank.byId(id?.split(':').first);
    return bank == null ? null : OfferLogin._(bank, id!);
  }

  @override
  bool operator ==(Object other) => other is OfferLogin && other.id == id;

  @override
  int get hashCode => id.hashCode;
}

/// Where an offer can be used, as its terms say. [unknown] when they don't, or
/// when the bank's own field and its terms disagree.
enum OfferChannel { inStore, online, both, pump, unknown }

/// `used` = nothing left. An offer with uses left stays `added`.
enum OfferState { available, added, failed, used }

/// The `bank_card_id` of a status that covers every eligible card of a login:
/// U.S. Bank has one list and doesn't say which cards it is for. Which wallet
/// cards are on the login, the person says once: each is an [OfferBankCard]
/// with this and the wallet card's id as its id.
const String kAllBankCards = '*';

class BankOffer {
  const BankOffer({
    required this.bank,
    required this.id,
    required this.store,
    required this.isPercent,
    required this.value,
    this.category,
    this.maxBack,
    this.minSpend,
    this.maxUses,
    this.startsAt,
    this.endsAt,
    this.endsOn,
    this.channel = OfferChannel.unknown,
    this.subscription = false,
    this.terms,
  });

  final OfferBank bank;
  final String id;
  final String store;

  /// [value] is a percentage of the purchase, else dollars back.
  final bool isPercent;
  final double value;
  final String? category;
  final double? maxBack;
  final double? minSpend;

  /// Null when unlimited until [maxBack], or not stated.
  final int? maxUses;
  final DateTime? startsAt;
  final DateTime? endsAt;

  /// The last day as the bank says it, `yyyy-MM-dd`, whatever zone the phone
  /// is in.
  final String? endsOn;
  final OfferChannel channel;

  /// Subscriptions and memberships: never named on arrival at a store.
  final bool subscription;

  /// Null after a restore: the terms are not backed up.
  final String? terms;

  /// Its terms say that it works in person: what naming it at a store needs.
  bool get worksInStore =>
      !subscription &&
      channel != OfferChannel.online &&
      channel != OfferChannel.unknown;

  bool isCurrentAt(DateTime now) =>
      (startsAt == null || !now.isBefore(startsAt!)) &&
      (endsAt == null || now.isBefore(endsAt!));

  /// "10% back, up to $5" or "$10 back".
  String get rewardText {
    if (!isPercent) return '${offerMoney(value)} back';
    final percent = value == value.roundToDouble()
        ? value.toStringAsFixed(0)
        : value.toString();
    final cap = maxBack == null ? '' : ', up to ${offerMoney(maxBack!)}';
    return '$percent% back$cap';
  }

  /// "works once", "up to 3 times"; null when the bank doesn't say.
  String? get usesText => switch (maxUses) {
    null => null,
    1 => 'works once',
    final n => 'up to $n times',
  };

  /// Dollars back on one purchase of [amount], or null below the minimum.
  double? backOn(double amount) {
    if (minSpend != null && amount < minSpend!) return null;
    if (!isPercent) return value;
    final raw = amount * value / 100;
    return maxBack != null && raw > maxBack! ? maxBack : raw;
  }
}

/// `$5`, `$7.50`.
String offerMoney(double v) =>
    '\$${v == v.roundToDouble() ? v.toStringAsFixed(0) : v.toStringAsFixed(2)}';

/// A card as the bank lists it, and the wallet card it was matched to.
class OfferBankCard {
  const OfferBankCard({
    required this.bank,
    required this.id,
    required this.label,
    this.lastFour,
    this.walletCardId,
    this.matchedBy,
  });

  final OfferBank bank;

  /// A hash of the bank's own id. Two cards can share their last four digits.
  final String id;
  final String label;
  final String? lastFour;
  final String? walletCardId;

  /// `auto`, `user`, or `skipped`; null = not decided yet.
  final String? matchedBy;

  OfferBankCard matched(String? cardId, String? by) => OfferBankCard(
    bank: bank,
    id: id,
    label: label,
    lastFour: lastFour,
    walletCardId: cardId,
    matchedBy: by,
  );
}

/// What one offer is on one bank card (or on [kAllBankCards]).
class OfferStatus {
  const OfferStatus({
    required this.login,
    required this.offerId,
    required this.bankCardId,
    required this.state,
    this.usedByUser = false,
    this.usesCount,
    this.lastUsedOn,
    this.lastUsedAmount,
  });

  final OfferLogin login;
  final String offerId;
  final String bankCardId;
  final OfferState state;

  /// The user said so before the bank did.
  final bool usedByUser;
  final int? usesCount;
  final String? lastUsedOn;
  final double? lastUsedAmount;

  bool get isUsable => state == OfferState.added && !usedByUser;
  bool get isUsed => state == OfferState.used || usedByUser;
}

/// How the last sync of a bank ended. Stored by name.
enum OfferSyncOutcome {
  done,
  nothingNew,
  noOffers,
  noEligibleCards,
  someFailed,
  stopped,
  interrupted,
  repeatedErrors,
  offline,
  signInNeeded,
  unreadable,

  /// The list looked wrong, and the person kept the saved one.
  kept,

  /// Switched off from our server while the bank's page is broken for us.
  turnedOff,
  needsUpdate;

  /// The rest can be picked up where it ended.
  bool get canContinue => switch (this) {
    stopped || interrupted || repeatedErrors || offline || signInNeeded => true,
    _ => false,
  };
}

class OfferConnection {
  const OfferConnection({
    required this.login,
    this.profile,
    this.connectedAt,
    this.disconnectedAt,
    this.lastSyncedAt,
    this.lastOutcome,
    this.addedCount,
    this.totalCount,
  });

  final OfferLogin login;
  OfferBank get bank => login.bank;

  /// The WebView profile holding this phone's sign-in. Null after a restore.
  final String? profile;
  final DateTime? connectedAt;
  final DateTime? disconnectedAt;
  final DateTime? lastSyncedAt;
  final OfferSyncOutcome? lastOutcome;

  /// Progress of the last run: "52 of 96 added".
  final int? addedCount;
  final int? totalCount;

  bool get isConnected => connectedAt != null && disconnectedAt == null;
  bool get needsSignIn => isConnected && profile == null;
}

/// An offer with its status on each of the bank's cards.
class OfferWithCards {
  const OfferWithCards(this.offer, this.cards);

  final BankOffer offer;
  final List<({OfferStatus status, OfferBankCard? card})> cards;

  bool get isUsed => cards.isNotEmpty && cards.every((c) => c.status.isUsed);

  /// A list for every eligible card, on a login whose cards nobody named.
  bool get coversAllCards =>
      cards.any((c) => c.status.bankCardId == kAllBankCards && c.card == null);

  /// The bank has one list for several of these cards, or for one that isn't
  /// in the wallet: it doesn't say which cards are eligible.
  bool get eligibleUnclear {
    final seen = <OfferLogin>{};
    return cards.any(
      (c) =>
          c.status.bankCardId == kAllBankCards &&
          (c.card?.walletCardId == null || !seen.add(c.status.login)),
    );
  }

  bool isOf(OfferLogin login) => cards.any((c) => c.status.login == login);

  /// The same offer for one wallet card, or null when it isn't added to it nor
  /// used on it. A list for every eligible card counts for each of them.
  OfferWithCards? on(String walletCardId) {
    final here = [
      for (final c in cards)
        if ((c.status.isUsable || c.status.isUsed) &&
            (c.status.bankCardId == kAllBankCards && c.card == null ||
                c.card?.walletCardId == walletCardId))
          c,
    ];
    return here.isEmpty ? null : OfferWithCards(offer, here);
  }

  Iterable<({OfferStatus status, OfferBankCard? card})> get usable =>
      cards.where((c) => c.status.isUsable);

  /// Changes with anything an arrival alert says about it, but for how often it
  /// works. A new form of this key would hide every offer from alerts after an
  /// update, until the app is opened.
  String get alertKey => [
    offer.bank.id,
    offer.id,
    offer.store,
    offer.rewardText,
    offer.minSpend,
    offer.channel.name,
    offer.endsAt,
    for (final c in usable) c.card?.walletCardId,
  ].join('/');
}
