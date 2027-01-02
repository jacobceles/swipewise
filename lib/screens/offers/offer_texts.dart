import 'package:intl/intl.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../../models/card.dart';
import '../../offers/offer_advice.dart';
import '../../offers/offer_bank_view.dart';
import '../../offers/offer_models.dart';
import '../../offers/offer_run.dart';
import '../../offers/offer_settings.dart';
import '../../theme/app_theme.dart';

/// Every sentence about offers that depends on their state, in one place.

String count(int n, String one, [String? many]) =>
    '$n ${n == 1 ? one : many ?? '${one}s'}';

/// What tapping the message's button does.
enum OfferAction {
  seeOffers('See my offers'),
  goOn('Continue'),
  signIn('Sign in'),
  again('Try again');

  const OfferAction(this.label);
  final String label;
}

enum OfferTone { good, info, warn }

typedef OfferMessage = ({
  IconData icon,
  OfferTone tone,
  String title,
  String? body,
  OfferAction? action,
});

/// The last page of a sync, one message per way it can end.
OfferMessage syncMessage(OfferBank bank, OfferRunResult r) {
  final name = bank.label;
  final progress = '${r.added} of ${r.total} added.';
  final some = r.total > 0;
  return switch (r.outcome) {
    // Offers were read, but adding is switched off or the bank kept none.
    OfferSyncOutcome.done when r.ready == 0 => (
      icon: LucideIcons.pause,
      tone: OfferTone.warn,
      title: 'Adding offers is paused',
      body: "You can see $name's offers here. Add them at $name for now.",
      action: OfferAction.seeOffers,
    ),
    OfferSyncOutcome.done => (
      icon: LucideIcons.check,
      tone: OfferTone.good,
      title: '${count(r.ready, 'offer')} ready',
      body: some
          ? bank == OfferBank.usBank
                ? 'Added at $name.'
                : 'Added to ${count(r.cards, '$name card')}.'
          : 'They were already on your cards.',
      action: OfferAction.seeOffers,
    ),
    OfferSyncOutcome.nothingNew => (
      icon: LucideIcons.check,
      tone: OfferTone.good,
      title: "You're up to date",
      body: 'No new offers.',
      action: OfferAction.seeOffers,
    ),
    OfferSyncOutcome.noOffers => (
      icon: LucideIcons.info,
      tone: OfferTone.info,
      title: 'No offers right now',
      body: '$name has no offers for your cards right now.',
      action: null,
    ),
    OfferSyncOutcome.noEligibleCards => (
      icon: LucideIcons.info,
      tone: OfferTone.info,
      title: 'No eligible cards',
      body: "There's no eligible credit card on this $name login.",
      action: null,
    ),
    OfferSyncOutcome.someFailed => (
      icon: LucideIcons.triangleAlert,
      tone: OfferTone.warn,
      // Offers, each counted once. The page lists the failed ones below.
      title: r.ready == 0
          ? "Couldn't add your offers"
          : '${count(r.ready, 'offer')} ready',
      body: "We'll try the rest again at the next sync.",
      action: OfferAction.seeOffers,
    ),
    OfferSyncOutcome.stopped => (
      icon: LucideIcons.pause,
      tone: OfferTone.warn,
      title: 'Stopped',
      body: some ? progress : null,
      action: OfferAction.goOn,
    ),
    OfferSyncOutcome.interrupted => (
      icon: LucideIcons.triangleAlert,
      tone: OfferTone.warn,
      title: "We didn't finish",
      body: some ? progress : null,
      action: OfferAction.goOn,
    ),
    OfferSyncOutcome.repeatedErrors => (
      icon: LucideIcons.triangleAlert,
      tone: OfferTone.warn,
      title: 'Stopped after repeated errors',
      body: '${r.added} added, ${r.total - r.added} left. Try again later.',
      action: OfferAction.again,
    ),
    OfferSyncOutcome.offline => (
      icon: LucideIcons.cloudOff,
      tone: OfferTone.warn,
      title: "You're offline",
      body: some ? progress : null,
      action: OfferAction.again,
    ),
    OfferSyncOutcome.signInNeeded => (
      icon: LucideIcons.lock,
      tone: OfferTone.warn,
      title: 'Not updated',
      body: 'Sign in to $name to continue.',
      action: OfferAction.signIn,
    ),
    OfferSyncOutcome.unreadable => (
      icon: LucideIcons.triangleAlert,
      tone: OfferTone.warn,
      title: "Couldn't update $name",
      body: r.ready > 0 ? 'Your saved offers are still here.' : null,
      action: OfferAction.again,
    ),
    OfferSyncOutcome.kept => (
      icon: LucideIcons.check,
      tone: OfferTone.info,
      title: 'Nothing changed',
      body: 'Your saved offers are still here.',
      action: null,
    ),
    OfferSyncOutcome.turnedOff => (
      icon: LucideIcons.pause,
      tone: OfferTone.warn,
      title: 'Syncing is paused',
      body: "$name changed its site, and we're fixing it.",
      action: null,
    ),
    OfferSyncOutcome.needsUpdate => (
      icon: LucideIcons.arrowUpCircle,
      tone: OfferTone.warn,
      title: 'Update SwipeWise',
      body: 'This version can no longer read $name offers.',
      action: null,
    ),
  };
}

/// How far finding the offers is, and that it hasn't changed anything yet.
String findingText(OfferBank bank, OfferRun? run) {
  if (run == null || run.cards.isEmpty) return 'Opening ${bank.label}';
  final cards = run.cards.length;
  final found = count(run.found, 'offer');
  if (run.isAdding) return cards > 1 ? '$found on $cards cards' : found;
  final soFar = [
    if (cards > 1) 'Card ${run.current + 1} of $cards',
    if (run.found > 0) '$found so far',
  ].join(' · ');
  return [if (soFar.isNotEmpty) soFar, 'Nothing is added yet'].join('\n');
}

String _addedSoFar(OfferRun run) => '${run.added} of ${run.total} added';

/// The notification of a sync that goes on without the app on screen.
OfferSyncNote syncNote(OfferRun run) => (
  title: 'Syncing ${run.bank.label} offers',
  body: run.offline
      ? "You're offline. We'll continue when you're back."
      : run.isAdding
      ? _addedSoFar(run)
      : 'Finding your offers',
  done: run.added,
  total: run.isAdding ? run.total : 0,
  cutOff: run.isAdding
      ? 'Open SwipeWise to continue. ${_addedSoFar(run)}.'
      : null,
);

/// The notification of a sync that stands still until the app is back.
({String title, String body}) pausedNote(OfferRun run) => (
  title: 'Adding offers is paused',
  body: 'Tap to continue. ${_addedSoFar(run)}.',
);

typedef OfferRowText = ({
  IconData icon,
  bool warn,
  String title,
  String body,

  /// Null = nothing to do but look.
  String? button,
});

/// A bank's row on the Cards screen.
OfferRowText bankRowText(
  OfferBank bank,
  OfferConnection? c, {
  required int saved,
  required OfferBankSettings settings,
  required DateTime now,

  /// Which login it is, where the bank has more than one.
  String? login,
}) {
  final offers = count(saved, 'offer');
  final synced = c?.lastSyncedAt == null
      ? null
      : 'Synced ${daysAgo(c!.lastSyncedAt!, now)}';
  if (!settings.read) {
    return (
      icon: LucideIcons.pause,
      warn: true,
      title: 'Syncing is paused',
      body: [
        "${bank.label} changed its site, and we're working on it.",
        if (saved > 0) 'Your $saved saved offers still work.',
      ].join(' '),
      button: null,
    );
  }
  if (c == null || !c.isConnected) {
    return (
      icon: LucideIcons.tag,
      warn: false,
      title: 'Get ${bank.label} offers',
      body: 'Added for you, free',
      button: 'Connect',
    );
  }
  if (c.needsSignIn || c.lastOutcome == OfferSyncOutcome.signInNeeded) {
    return (
      icon: LucideIcons.lock,
      warn: true,
      title: 'Sign in to update offers',
      body: [?login, '$saved saved', ?synced].join(' · '),
      button: 'Sign in',
    );
  }
  if (c.lastOutcome?.canContinue ?? false) {
    final total = c.totalCount ?? 0;
    return (
      icon: LucideIcons.triangleAlert,
      warn: true,
      title: "We didn't finish",
      body: [
        ?login,
        total > 0 ? '${c.addedCount ?? 0} of $total added' : offers,
      ].join(' · '),
      button: 'Continue',
    );
  }
  if (c.lastOutcome == OfferSyncOutcome.unreadable) {
    return (
      icon: LucideIcons.triangleAlert,
      warn: true,
      title: "Couldn't update ${bank.label}",
      body: [?login, '$saved saved', ?synced].join(' · '),
      button: 'Try again',
    );
  }
  return (
    icon: LucideIcons.tag,
    warn: false,
    title: saved == 0 ? 'No offers right now' : offers,
    body: [?login, ?synced].join(' · '),
    button: 'Sync',
  );
}

/// A login by its cards, as in "Altitude Connect" or "Freedom Flex + 2 more".
/// Null when none of them is known.
String? loginCardsText(
  List<OfferBankCard> cards,
  Map<String, CardSummary> wallet,
) {
  final names = [
    for (final c in cards)
      if (wallet[c.walletCardId] case final card?) card.displayName,
  ];
  return switch (names.length) {
    0 => null,
    1 => names.single,
    _ => '${names.first} + ${names.length - 1} more',
  };
}

/// What to call each of a bank's [logins]: by its cards, else by its place.
List<String> loginNames(
  List<OfferLogin> logins,
  Map<OfferLogin, List<OfferBankCard>> cards,
  Map<String, CardSummary> wallet,
) => [
  for (final (i, login) in logins.indexed)
    loginCardsText(cards[login] ?? const [], wallet) ?? 'Login ${i + 1}',
];

/// The line about offers that weren't added, over the list of them.
String failedTitle(List<FailedOffer> failed) =>
    failed.every((f) => f.onOthers > 0)
    ? '${count(failed.length, 'offer')} not on every card'
    : "${failed.length} couldn't be added";

/// "Not on Prime Visa. Added on 3 other cards."
String? failedText(FailedOffer f) {
  if (f.notOn.isEmpty) return null;
  final others = f.onOthers == 0
      ? ''
      : ' Added on ${count(f.onOthers, 'other card')}.';
  return 'Not on ${f.notOn.join(', ')}.$others';
}

/// "today", "yesterday", "6 days ago", by the calendar.
String daysAgo(DateTime then, DateTime now) {
  final a = then.toLocal(), b = now.toLocal();
  final days = DateTime.utc(
    b.year,
    b.month,
    b.day,
  ).difference(DateTime.utc(a.year, a.month, a.day)).inDays;
  return days <= 0
      ? 'today'
      : days == 1
      ? 'yesterday'
      : '$days days ago';
}

/// "2 days" for the last three days, then "Jan 31" or "Dec 2030". Null without
/// an end.
String? endsText(BankOffer o, DateTime now) {
  final day = _lastDay(o);
  if (day == null) return null;
  final left = day
      .difference(DateTime.utc(now.year, now.month, now.day))
      .inDays;
  if (left <= 0) return 'Last day';
  if (left <= 3) return count(left, 'day');
  // Without its year, a day that far off reads as this year's.
  return DateFormat(left > 300 ? 'MMM y' : 'MMM d').format(day);
}

/// "February 10", with the year when it isn't this one.
String? endsInFull(BankOffer o, DateTime now) {
  final day = _lastDay(o);
  if (day == null) return null;
  return DateFormat(day.year == now.year ? 'MMMM d' : 'MMMM d, y').format(day);
}

bool endsSoon(BankOffer o, DateTime now) {
  final day = _lastDay(o);
  return day != null &&
      day.difference(DateTime.utc(now.year, now.month, now.day)).inDays <= 7;
}

DateTime? _lastDay(BankOffer o) =>
    o.endsOn == null ? null : DateTime.tryParse('${o.endsOn}T00:00:00Z');

String channelText(BankOffer o) => switch (o.channel) {
  OfferChannel.inStore => 'In store',
  OfferChannel.online => 'Online only',
  OfferChannel.both => 'In store and online',
  OfferChannel.pump => 'Pay at the pump',
  OfferChannel.unknown => 'Check terms',
};

String cardText(OfferCard c) =>
    c.lastFour == null ? c.name : '${c.name} ••${c.lastFour}';

/// "Freedom Flex ••1234 + 2 more", or the bank's own wording for a list that
/// doesn't say which cards.
String cardsText(OfferWithCards o, Map<String, CardSummary> wallet) {
  if (o.coversAllCards) return 'Any eligible ${o.offer.bank.label} card';
  final cards = o.cardsToUse(wallet);
  if (cards.isEmpty) return 'Not added';
  return cards.length == 1
      ? cardText(cards.first)
      : '${cardText(cards.first)} + ${cards.length - 1} more';
}

/// "Freedom Flex ••1234, Sapphire ••5678 or Slate ••9012".
String payWithText(StoreOffer o) {
  if (o.offer.eligibleUnclear) {
    return 'an eligible ${o.offer.offer.bank.label} card';
  }
  final names = o.cards.map(cardText).toList();
  if (names.length < 2) return names.join();
  return '${names.sublist(0, names.length - 1).join(', ')} or ${names.last}';
}

/// "Works once", for a place of its own.
String? usesLine(BankOffer o) {
  final uses = o.usesText;
  return uses == null ? null : uses[0].toUpperCase() + uses.substring(1);
}

/// The one line under a store: "10% back on Freedom Flex", "$10 back if you
/// spend $50". [cardOrder] as for `offerAlertText`.
String storeLine(
  OfferWithCards o,
  Map<String, CardSummary> wallet, {
  List<String> cardOrder = const [],
}) {
  final offer = o.offer;
  final reward = offer.isPercent
      ? offer.rewardText.split(',').first
      : offer.rewardText;
  if (offer.channel == OfferChannel.pump) {
    return '$reward at the pump, ${offer.bank.label}';
  }
  if (offer.minSpend != null) {
    return '$reward if you spend ${offerMoney(offer.minSpend!)}';
  }
  final cards = o.cardsToUse(wallet, order: cardOrder);
  return cards.isEmpty || o.eligibleUnclear
      ? '$reward, ${offer.bank.label}'
      : '$reward on ${cards.first.name}';
}

Color toneColor(OfferTone tone) => switch (tone) {
  OfferTone.good => AppColors.offer,
  OfferTone.info => AppColors.offer,
  OfferTone.warn => AppColors.amber,
};
