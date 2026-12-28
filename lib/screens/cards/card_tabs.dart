part of 'cards_screen.dart';

class _TabLabel extends StatelessWidget {
  const _TabLabel({required this.label, required this.count});
  final String label;
  final int count;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return Tab(
      // Only for what the tab bar leaves too narrow, like a three-digit count.
      child: FittedBox(
        fit: BoxFit.scaleDown,
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(label),
            const SizedBox(width: 6),
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 1),
              decoration: BoxDecoration(
                color: palette.secondary,
                borderRadius: BorderRadius.circular(kRadiusPill),
              ),
              child: Text(
                '$count',
                style: AppText.monoXs(color: palette.muted)
                    .copyWith(fontSize: 11, fontWeight: FontWeight.w600),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _RewardsTab extends ConsumerWidget {
  const _RewardsTab({
    required this.rewards,
    required this.rotating,
    required this.async,
    required this.card,
    required this.bonusGroups,
  });
  final List<WalletRewardRow> rewards;
  // The live and next rotating quarters (Freedom Flex, Discover it); null for
  // every card without a rotating bonus, which then renders exactly as before.
  final RotatingSchedule? rotating;
  final AsyncValue async;
  final CardSummary card;
  // N17: the card's selectable-bonus groups, if it has any (~13 of 410
  // cards do). Empty for everything else, in which case no row renders.
  final List<_BonusGroupDisplay> bonusGroups;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    // Locked-rewards empty state: when a card needs identification, the
    // generic "no rewards yet" copy is misleading - rewards are
    // unavailable because we don't know the product. Surface that
    // directly with a CTA to the picker so the empty tab is also an
    // entry point to the Identify flow.
    // Deliberately NOT "…yet". 69 of 410 catalogued cards carry no earn rules at all, and for
    // 68 of them that is correct rather than missing: BankAmericard, the secured and prepaid
    // cards, and the balance-transfer products genuinely have no rewards programme. "yet"
    // promised data that is never coming and made 17% of the catalog read as half-built.
    // It does not say "this card earns nothing" either, because one card (synchrony's Venmo)
    // really is an extraction gap, and asserting absence there would be wrong.
    final empty = IdentifyCardBanner.shouldShowFor(card)
        ? _LockedRewardsEmpty(card: card)
        : const _TabEmpty(
            icon: LucideIcons.gift,
            message: 'No rewards listed for this card',
          );
    final palette = AppPalette.of(context);
    final current = rotating?.current;
    final next = rotating?.next;
    return _TabSlot(
      onRetry: () => ref.invalidate(cardRewardsByCardProvider(card.cardId)),
      async: async,
      empty: empty,
      child: Column(
        children: [
          if (bonusGroups.isNotEmpty)
            for (final g in bonusGroups) ...[
              _BonusSelectionRow(card: card, display: g),
              Divider(height: 1, color: AppPalette.of(context).border),
            ],
          Expanded(
            child: ListView(
              padding: const EdgeInsets.only(bottom: 12),
              children: [
                if (current != null) ...[
                  _RewardSectionHead(
                    label: 'THIS QUARTER · Q${current.quarter} ${current.year}',
                    dates: _quarterDates(current),
                  ),
                  for (final (i, r) in current.rows.indexed) ...[
                    if (i > 0) Divider(height: 1, color: palette.border),
                    _RewardRateRow(row: r),
                  ],
                  const SizedBox(height: 4),
                  _RotatingNote(
                    quarter: current,
                    schedule: rotating!,
                    baseline: rewards.where((r) => r.isBaseline).firstOrNull,
                  ),
                ],
                if (next != null) ...[
                  _RewardSectionHead(
                    label: 'NEXT · Q${next.quarter} ${next.year}',
                    dates: _quarterDates(next),
                  ),
                  _NextQuarterPreview(
                    quarter: next,
                    requiresActivation: rotating!.requiresActivation,
                  ),
                ],
                if (current != null || next != null) ...[
                  Divider(height: 1, color: palette.border),
                  const _RewardSectionHead(label: 'EVERY DAY'),
                ] else
                  const SizedBox(height: 12),
                for (final (i, r) in rewards.indexed) ...[
                  if (i > 0) Divider(height: 1, color: palette.border),
                  _RewardRateRow(row: r),
                ],
                if (ref.watch(cardProductProvider(card.cardId)).value
                    case final product?)
                  _ForeignFeeLine(product: product),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

/// "Foreign transaction fee · None / 3% / Not known" — what the card costs
/// abroad, which ranking only applies outside the card's own country. A US
/// dollar card from Canada says where: "abroad" isn't clear there.
class _ForeignFeeLine extends StatelessWidget {
  const _ForeignFeeLine({required this.product});
  final CardProduct product;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final fee = foreignFeeAt(product, null);
    final pct = fee?.toStringAsFixed(fee.truncateToDouble() == fee ? 0 : 1);
    final value = fee == null
        ? 'Not known'
        : fee == 0
        ? 'None'
        : isUsDollarCardFromCanada(product)
        ? 'US: none · elsewhere: about $pct%'
        : '$pct%';
    return Padding(
      padding: const EdgeInsets.only(top: 16),
      // The value moves below the label when both don't fit on one line.
      child: Wrap(
        alignment: WrapAlignment.spaceBetween,
        spacing: 8,
        children: [
          Text(
            'Foreign transaction fee',
            style: AppText.bodySm(color: palette.muted),
          ),
          Text(value, style: AppText.bodySm(color: palette.muted)),
        ],
      ),
    );
  }
}

String _quarterDates(RotatingQuarter q) =>
    '${DateFormat('MMM d').format(q.start)} – ${DateFormat('MMM d').format(q.end)}';

/// A Rewards-tab section heading: label left, an optional date range right.
/// Wireframe `SGyfz`.
class _RewardSectionHead extends StatelessWidget {
  const _RewardSectionHead({required this.label, this.dates});
  final String label;
  final String? dates;

  @override
  Widget build(BuildContext context) {
    final muted = AppPalette.of(context).muted;
    return Padding(
      padding: const EdgeInsets.only(top: 16, bottom: 4),
      child: Row(
        children: [
          Text(label, style: AppText.labelSm(color: muted)),
          const Spacer(),
          if (dates != null)
            Text(
              dates!,
              style: AppText.labelSm(color: muted)
                  .copyWith(fontWeight: FontWeight.w400, letterSpacing: 0),
            ),
        ],
      ),
    );
  }
}

class _RewardRateRow extends StatelessWidget {
  const _RewardRateRow({required this.row});
  final WalletRewardRow row;

  @override
  Widget build(BuildContext context) {
    final r = row;
    final label = r.label;
    // `is_baseline = 1` is the explicit catch-all marker now; the legacy
    // substring on the label stays as a defensive fallback.
    final isCatchAll =
        r.isBaseline ||
        label.toLowerCase().contains('everywhere') ||
        label.toLowerCase().contains('other');
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 12),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(label, style: AppText.bodyMd()),
                // "top N spend categories" earns reach only a subset of the
                // listed categories — show the caveat so the rates don't read
                // as earned on everything at once.
                if (r.earnConstraint != null)
                  Padding(
                    padding: const EdgeInsets.only(top: 2),
                    child: Text(
                      r.earnConstraint!,
                      style: AppText.bodySm(
                        color: AppPalette.of(context).muted,
                      ),
                    ),
                  ),
              ],
            ),
          ),
          Text(
            _formatRate(r.amount ?? 0, r.currency ?? '%'),
            style: AppText.monoMd(
              color: isCatchAll
                  ? AppColors.foreground
                  : AppPalette.of(context).green,
            ).copyWith(fontWeight: FontWeight.w600),
          ),
        ],
      ),
    );
  }
}

/// The live quarter's fine print: the spend cap and, for an issuer that makes
/// you opt in, that activation happens at the bank. Informational only — the
/// app can't see activation and keeps ranking at the bonus rate. Wireframe
/// `m3SCmA`.
class _RotatingNote extends StatelessWidget {
  const _RotatingNote({
    required this.quarter,
    required this.schedule,
    required this.baseline,
  });
  final RotatingQuarter quarter;
  final RotatingSchedule schedule;
  final WalletRewardRow? baseline;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final cap = quarter.capSpendUsd;
    final rate = quarter.rows.first;
    final parts = [
      if (cap != null)
        '${_formatRate(rate.amount ?? 0, rate.currency ?? '%')} on the first '
            '${NumberFormat.simpleCurrency(decimalDigits: 0).format(cap)}'
            '${quarter.rows.length > 1 ? ' in combined purchases' : ''} each quarter'
            '${baseline == null ? '' : ', then ${_formatRate(baseline!.amount ?? 0, baseline!.currency ?? '%')}'}.',
      if (schedule.requiresActivation)
        '${schedule.issuerName} needs you to activate the bonus each quarter '
            '— we\'ll remind you when a new one starts.',
    ];
    if (parts.isEmpty) return const SizedBox.shrink();
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      decoration: BoxDecoration(
        color: palette.secondary,
        borderRadius: BorderRadius.circular(kRadiusS),
      ),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Padding(
            padding: const EdgeInsets.only(top: 1),
            child: Icon(LucideIcons.info, size: 14, color: palette.muted),
          ),
          const SizedBox(width: 10),
          Expanded(
            child: Text(
              parts.join(' '),
              style: AppText.bodySm(color: palette.muted),
            ),
          ),
        ],
      ),
    );
  }
}

/// The announced-ahead quarter, kept visibly grey so it can't read as earning
/// today. Wireframe `wio9b`.
class _NextQuarterPreview extends StatelessWidget {
  const _NextQuarterPreview({
    required this.quarter,
    required this.requiresActivation,
  });
  final RotatingQuarter quarter;
  final bool requiresActivation;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final rate = quarter.rows.first;
    final starts = DateFormat('MMM d').format(quarter.start);
    return Padding(
      padding: const EdgeInsets.only(top: 8, bottom: 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Wrap(
                  spacing: 8,
                  runSpacing: 6,
                  children: [
                    for (final r in quarter.rows)
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 10,
                          vertical: 4,
                        ),
                        decoration: BoxDecoration(
                          border: Border.all(color: palette.border),
                          borderRadius: BorderRadius.circular(kRadiusPill),
                        ),
                        child: Text(
                          r.label,
                          style: AppText.bodySm(color: palette.muted),
                        ),
                      ),
                  ],
                ),
              ),
              const SizedBox(width: 8),
              Text(
                _formatRate(rate.amount ?? 0, rate.currency ?? '%'),
                style: AppText.monoMd(color: palette.muted)
                    .copyWith(fontWeight: FontWeight.w600),
              ),
            ],
          ),
          const SizedBox(height: 6),
          Text(
            requiresActivation
                ? 'Starts $starts — we\'ll remind you to activate then.'
                : 'Starts $starts.',
            style: AppText.bodySm(color: palette.muted),
          ),
        ],
      ),
    );
  }
}

/// N17: the card's selectable-bonus rows for the Rewards tab, derived from
/// its linked product's groups + their member reward rules. A group carries
/// no rate or candidate list of its own (`groupId`/`choose`/`mode`/`period`
/// only) — those come from `reward_rules` filtered by
/// `rule.selectionGroup == group.groupId`. Empty for the ~397 of 410 cards
/// with no selection group at all, which is the common case.
List<_BonusGroupDisplay> _bonusGroupsFor(WidgetRef ref, String cardId) {
  final links = ref.watch(cardLinksProvider).value ?? const <LinkedCard>[];
  String? productId;
  for (final l in links) {
    if (l.cardId == cardId) {
      productId = l.cardProductId;
      break;
    }
  }
  if (productId == null) return const [];
  final groups =
      ref.watch(bonusSelectionGroupsProvider(productId)).value ??
      const <BonusSelectionGroup>[];
  if (groups.isEmpty) return const [];
  final snapshot = ref.watch(catalogSnapshotProvider).value;
  final chosen =
      ref.watch(bonusSelectionsProvider).value ??
      const <String, Set<RewardCategory>>{};
  final rules = snapshot?.rulesByProduct[productId] ?? const <RewardRule>[];
  final out = <_BonusGroupDisplay>[];
  for (final g in groups) {
    final members = rules.where((r) => r.selectionGroup == g.groupId).toList();
    // Defensive: a group whose member rules didn't come through (shouldn't
    // happen with a sound catalog) has no rate or options to show, so it's
    // skipped rather than rendered blank.
    if (members.isEmpty) continue;
    out.add(
      _BonusGroupDisplay(
        group: g,
        rate: members.first.rate,
        currency:
            snapshot
                ?.pointSystems[members.first.pointSystemId]
                ?.currencyLabel ??
            'USD',
        candidateCount: members.length,
        chosen: chosen[g.groupId] ?? const <RewardCategory>{},
      ),
    );
  }
  return out;
}

/// One selectable-bonus group's Rewards-tab display data.
class _BonusGroupDisplay {
  const _BonusGroupDisplay({
    required this.group,
    required this.rate,
    required this.currency,
    required this.candidateCount,
    required this.chosen,
  });
  final BonusSelectionGroup group;
  final double rate;
  final String currency;
  final int candidateCount;
  final Set<RewardCategory> chosen;
}

/// "3%" for a USD (cash back) rule, "3x" for a points/miles one.
String _bonusRateText(double rate, String currency) {
  final n = rate.truncateToDouble() == rate
      ? rate.toStringAsFixed(0)
      : rate.toStringAsFixed(1);
  return currency == 'USD' ? '$n%' : '${n}x';
}

/// Subtitle copy once the user has answered a `user_choice` group — a
/// quarter/year group genuinely resets on that cadence, while a monthly
/// group (BoA Customized Cash) can be changed on demand rather than on a
/// fixed reset, hence "change anytime" for `month` and the unset `null`.
String _bonusResetPhrase(String? period) => switch (period) {
  'quarter' => 'resets each quarter',
  'year' => 'resets each year',
  _ => 'change anytime',
};

/// Subtitle copy for an `automatic`/`unknown` group — the issuer decides,
/// on this cadence.
String _bonusCadencePhrase(String? period) => switch (period) {
  'month' => 'each month',
  'quarter' => 'each quarter',
  'year' => 'each year',
  _ => 'each cycle',
};

/// The N17 bonus-category row at the top of the Rewards tab — one per
/// selectable-bonus group the card carries (U.S. Bank Cash+ carries two,
/// independently). Tapping a `user_choice` row, answered or not, opens the
/// full-screen picker; an `automatic`/`unknown` row has no chevron and
/// isn't tappable — the issuer decides, there's nothing to pick.
class _BonusSelectionRow extends ConsumerWidget {
  const _BonusSelectionRow({required this.card, required this.display});
  final CardSummary card;
  final _BonusGroupDisplay display;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    final group = display.group;
    final rateText = _bonusRateText(display.rate, display.currency);
    final plural = group.choose > 1 ? 'categories' : 'category';
    final isUserChoice = group.mode == BonusSelectionMode.userChoice;
    final hasChosen = display.chosen.isNotEmpty;

    final String title;
    final String subtitle;
    final bool tappable;
    if (!isUserChoice) {
      title = '$rateText on your top ${group.choose} $plural';
      subtitle = 'Chosen for you ${_bonusCadencePhrase(group.period)}';
      tappable = false;
    } else if (!hasChosen) {
      title = 'Choose your $rateText $plural';
      subtitle = 'Tap to pick ${group.choose} of ${display.candidateCount}';
      tappable = true;
    } else {
      title = '$rateText $plural';
      final labels = display.chosen.map((c) => c.label).toList()..sort();
      subtitle = '${labels.join(', ')} · ${_bonusResetPhrase(group.period)}';
      tappable = true;
    }

    final row = Padding(
      padding: const EdgeInsets.symmetric(vertical: 12),
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  title,
                  style: AppText.bodyMd(
                    color: !isUserChoice || hasChosen
                        ? null
                        : AppColors.primary,
                  ).copyWith(fontWeight: FontWeight.w600),
                ),
                const SizedBox(height: 2),
                Text(subtitle, style: AppText.bodySm(color: palette.muted)),
              ],
            ),
          ),
          if (tappable)
            Icon(LucideIcons.chevronRight, size: 18, color: palette.muted),
        ],
      ),
    );
    if (!tappable) return row;
    return InkWell(
      onTap: () => _openBonusPicker(context, ref, card),
      child: row,
    );
  }
}

/// Pushes the full-screen picker and, if the user saved, invalidates the
/// selections provider (which cascades into the ranker) and confirms via
/// snackbar — mirroring `_editLimit`'s pop-a-bool-then-react pattern rather
/// than having the picker reach back into providers after it's already gone.
Future<void> _openBonusPicker(
  BuildContext context,
  WidgetRef ref,
  CardSummary card,
) async {
  final saved = await Navigator.of(context).push<bool>(
    MaterialPageRoute(
      builder: (_) => BonusCategoryPickerScreen(cardId: card.cardId),
    ),
  );
  if (saved == true) {
    ref.invalidate(bonusSelectionsProvider);
    if (context.mounted) {
      ScaffoldMessenger.of(context)
          .showSnackBar(const SnackBar(content: Text('Selection saved')));
    }
  }
}

class _OffersTab extends StatelessWidget {
  const _OffersTab(this.bank, this.offers, this.cardId);
  final String cardId;
  final OfferBank bank;
  final List<OfferWithCards> offers;

  @override
  Widget build(BuildContext context) => ListView(
    padding: const EdgeInsets.symmetric(vertical: 12),
    children: [
      for (final o in offers)
        if (!o.isUsed) OfferRow(o, onCard: true),
      UsedOffers([
        for (final o in offers)
          if (o.isUsed) o,
      ], onCard: true),
      if (offers.isEmpty) ...[
        OfferBankRow(bank),
        OfferCardsLeftOver(bank, cardId: cardId),
      ],
    ],
  );
}

class _CreditsTab extends StatelessWidget {
  const _CreditsTab({
    required this.credits,
    required this.async,
    required this.onRetry,
  });
  final List<CardPerk> credits;
  final AsyncValue async;
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) {
    return _TabSlot(
      onRetry: onRetry,
      async: async,
      empty: const _TabEmpty(
        icon: LucideIcons.receipt,
        message: 'No statement credits for this card',
      ),
      child: ListView.separated(
        padding: const EdgeInsets.symmetric(vertical: 12),
        itemCount: credits.length,
        separatorBuilder: (_, _) =>
            Divider(height: 1, color: AppPalette.of(context).border),
        itemBuilder: (_, i) => _CreditRow(perk: credits[i]),
      ),
    );
  }
}

class _CreditRow extends StatelessWidget {
  const _CreditRow({required this.perk});
  final CardPerk perk;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final freq = perk.frequency?.toLowerCase();
    String? freqLabel;
    if (freq == 'monthly') freqLabel = 'Monthly';
    if (freq == 'annual' || freq == 'yearly') freqLabel = 'Annual';
    if (freq == 'every four years') freqLabel = 'Every Four Years';
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 12),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(perk.title ?? 'Statement credit', style: AppText.bodyMd()),
                if (_subline(perk) != null) ...[
                  const SizedBox(height: 4),
                  Text(_subline(perk)!, style: AppText.bodySm()),
                ],
                if (perk.dateRedeemed != null) ...[
                  const SizedBox(height: 2),
                  Text(
                    'Last used ${_formatDate(perk.dateRedeemed)}',
                    style: AppText.bodySm(color: palette.muted)
                        .copyWith(fontStyle: FontStyle.italic),
                  ),
                ],
              ],
            ),
          ),
          if (freqLabel != null)
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
              decoration: BoxDecoration(
                color: palette.greenBg,
                borderRadius: BorderRadius.circular(kRadiusPill),
              ),
              child: Text(
                freqLabel,
                style: AppText.labelSm(color: palette.green)
                    .copyWith(fontSize: 10),
              ),
            ),
        ],
      ),
    );
  }

  static String? _subline(CardPerk p) {
    if (p.dateRedeemed != null && p.redeemedAmount != null) {
      return 'Redeemed ${_formatDate(p.dateRedeemed)} · ${NumberFormat.simpleCurrency().format(p.redeemedAmount)}';
    }
    if (p.calendarMaxYearAmount != null) {
      final freq = p.frequency?.toLowerCase();
      final period = (freq == 'monthly')
          ? 'mo'
          : (freq == 'annual' || freq == 'yearly')
          ? 'yr'
          : (freq == 'every four years' ? '4 yrs' : 'yr');
      return '${NumberFormat.simpleCurrency(decimalDigits: 0).format(p.calendarMaxYearAmount)} / $period';
    }
    if (p.expirationDate != null) {
      return 'Expires ${_formatDate(p.expirationDate)}';
    }
    return p.description;
  }

  static String _formatDate(String? iso) {
    if (iso == null) return '-';
    final dt = DateTime.tryParse(iso);
    if (dt == null) return iso;
    return DateFormat('MMM d, y').format(dt.toLocal());
  }
}

class _BenefitsTab extends StatelessWidget {
  const _BenefitsTab({
    required this.benefits,
    required this.async,
    required this.onRetry,
  });
  final List<CardPerk> benefits;
  final AsyncValue async;
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) {
    return _TabSlot(
      onRetry: onRetry,
      async: async,
      empty: const _TabEmpty(
        icon: LucideIcons.shield,
        message: 'No benefits listed for this card',
      ),
      child: ListView.separated(
        padding: const EdgeInsets.symmetric(vertical: 12),
        itemCount: benefits.length,
        separatorBuilder: (_, _) =>
            Divider(height: 1, color: AppPalette.of(context).border),
        itemBuilder: (_, i) {
          final b = benefits[i];
          return Padding(
            padding: const EdgeInsets.symmetric(vertical: 12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(b.title ?? 'Benefit', style: AppText.bodyMd()),
                if (b.description != null) ...[
                  const SizedBox(height: 4),
                  Text(b.description!, style: AppText.bodySm()),
                ],
              ],
            ),
          );
        },
      ),
    );
  }
}

class _TabSlot extends StatelessWidget {
  const _TabSlot({
    required this.async,
    required this.empty,
    required this.child,
    required this.onRetry,
  });

  final AsyncValue async;
  final VoidCallback onRetry;
  final Widget empty;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    return async.when(
      // Keep the tab while a refreshed catalog is read again.
      skipLoadingOnReload: true,
      data: (data) {
        final isEmpty = data is List && data.isEmpty;
        return isEmpty ? empty : child;
      },
      loading: () => const Center(
        child: Padding(
          padding: EdgeInsets.all(24),
          child: CircularProgressIndicator(),
        ),
      ),
      error: (e, st) {
        Log.e('cards-screen', 'card tab failed to load', e, st);
        return ErrorState(title: 'Could not load this tab', onRetry: onRetry);
      },
    );
  }
}

class _TabEmpty extends StatelessWidget {
  const _TabEmpty({required this.icon, required this.message});
  final IconData icon;
  final String message;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(32),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 36, color: palette.muted.withValues(alpha: 0.5)),
            const SizedBox(height: 8),
            Text(message, style: AppText.bodySm(), textAlign: TextAlign.center),
          ],
        ),
      ),
    );
  }
}

/// Locked-rewards empty state shown on the Rewards tab when the card
/// needs identification. Replaces the generic "no rewards yet" so users
/// understand rewards are unavailable *because the product is unknown*,
/// and lands them in the picker with one tap.
class _LockedRewardsEmpty extends ConsumerWidget {
  const _LockedRewardsEmpty({required this.card});
  final CardSummary card;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(28),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(LucideIcons.lock, size: 32, color: palette.muted),
            const SizedBox(height: 10),
            Text(
              'Rewards unavailable',
              style: AppText.titleMd().copyWith(fontSize: 16),
            ),
            const SizedBox(height: 6),
            Text(
              'Identify this card to see rewards rates, category bonuses, and perks.',
              style: AppText.bodySm(color: palette.muted),
              textAlign: TextAlign.center,
            ),
            const SizedBox(height: 16),
            FilledButton.icon(
              onPressed: () => showCardProductPicker(context, ref, card),
              icon: const Icon(LucideIcons.scanSearch, size: 16),
              label: const Text('Identify card'),
            ),
          ],
        ),
      ),
    );
  }
}
