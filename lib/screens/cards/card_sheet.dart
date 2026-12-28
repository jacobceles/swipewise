part of 'cards_screen.dart';

void _openCardDetails(BuildContext context, WidgetRef ref, CardSummary card) {
  showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: AppPalette.of(context).sheet,
    // Pass the cardId, not the snapshot, so the sheet re-reads from
    // `cardsProvider` and refreshes in place when the user identifies
    // or renames the card via the in-sheet pencil — otherwise the
    // header keeps showing the pre-identification name until the user
    // dismisses and re-opens the sheet.
    builder: (_) => _CardDetailsSheet(cardId: card.cardId),
  );
}

Future<void> _editLimit(
  BuildContext context,
  WidgetRef ref,
  CardSummary card,
) async {
  final palette = AppPalette.of(context);
  final saved = await showModalBottomSheet<bool>(
    context: context,
    isScrollControlled: true,
    backgroundColor: palette.sheet,
    builder: (_) => _EditCreditLimitSheet(card: card),
  );
  if (saved == true) {
    ref.invalidate(cardsProvider);
    if (context.mounted) {
      ScaffoldMessenger.of(context)
          .showSnackBar(const SnackBar(content: Text('Limit updated')));
    }
  }
}

/// Wireframe `iXeJr` - modal card sheet with its tabs (Rewards/Credits/
/// Benefits, and Offers for a bank that has them) and an optional Delete button for manual cards.
///
/// Keyed on `cardId` rather than a [CardSummary] snapshot so the sheet
/// re-renders when the user identifies / renames / re-attaches the
/// card via the in-sheet pencil. The snapshot approach left the
/// header showing the pre-identification name until the user
/// dismissed and re-opened the sheet.
class _CardDetailsSheet extends ConsumerWidget {
  const _CardDetailsSheet({required this.cardId});
  final String cardId;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    final cardsAsync = ref.watch(cardsProvider);
    final cards = cardsAsync.value ?? const <CardSummary>[];
    final idx = cards.indexWhere((c) => c.cardId == cardId);
    if (idx < 0) {
      // Card disappeared while the sheet was open (rare: an in-flight
      // sync dropped its institution). Close the sheet rather than leave a
      // blank modal — but only once the list has actually loaded, so a
      // refresh in progress doesn't read as "gone".
      if (cardsAsync.hasValue && !cardsAsync.isLoading) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (context.mounted) Navigator.of(context).maybePop();
        });
      }
      return const SizedBox.shrink();
    }
    final card = cards[idx];
    final perksAsync = ref.watch(cardPerksProvider(card.cardId));
    void retryPerks() => ref.invalidate(cardPerksProvider(card.cardId));
    final rewardsAsync = ref.watch(cardRewardsByCardProvider(card.cardId));
    final perks = perksAsync.value ?? const <CardPerk>[];
    final rewards = rewardsAsync.value ?? const <WalletRewardRow>[];
    final rotating = ref.watch(cardRotatingScheduleProvider(card.cardId)).value;
    final credits = perks.where((p) => p.isCredit).toList();
    final benefits = perks.where((p) => p.isBenefit).toList();
    final bonusGroups = _bonusGroupsFor(ref, card.cardId);
    final available =
        card.creditAvailable ??
        (card.creditLimit != null ? card.creditLimit! - card.balance : null);

    final offerBank = card.isCreditCard && ref.watch(offersShownProvider)
        ? OfferBank.forIssuer(card.provider)
        : null;
    final offers = [
      for (final o in ref.watch(offersProvider).value ?? <OfferWithCards>[])
        if (o.offer.bank == offerBank) ?o.on(card.cardId),
    ];
    final largeText = MediaQuery.textScalerOf(context).scale(10) > 11;
    final scrolls = largeText || offerBank != null;

    return DefaultTabController(
      length: offerBank == null ? 3 : 4,
      child: Padding(
        padding: EdgeInsets.only(
          bottom: MediaQuery.of(context).viewInsets.bottom,
        ),
        child: Container(
          constraints: BoxConstraints(
            maxHeight: MediaQuery.of(context).size.height * 0.85,
          ),
          padding: const EdgeInsets.fromLTRB(20, 8, 20, 16),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                crossAxisAlignment: CrossAxisAlignment.center,
                children: [
                  Expanded(
                    child: Text(
                      card.displayName,
                      style: AppText.titleLg(),
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                  // Universal rename - opens the Card Product Picker so
                  // the user can re-identify (preferred path: keeps
                  // rewards/perks attached). Manual freeform rename is
                  // still reachable from the picker's fallback link when
                  // the bank has no seed catalog entries.
                  IconButton(
                    icon: Icon(
                      LucideIcons.pencil,
                      size: 16,
                      color: palette.muted,
                    ),
                    onPressed: () => showCardProductPicker(context, ref, card),
                    tooltip: card.isExplicitlyIdentified
                        ? 'Re-identify card'
                        : 'Identify card',
                    visualDensity: VisualDensity.compact,
                  ),
                  if (card.versionNote == null) ...[
                    const SizedBox(width: 4),
                    _CardDigits(card: card),
                  ],
                ],
              ),
              if (card.versionNote != null) _CardDigits(card: card),
              if (IdentifyCardBanner.shouldShowFor(card)) ...[
                const SizedBox(height: 12),
                IdentifyCardBanner(card: card),
              ],
              const SizedBox(height: 16),
              if (ref.watch(proEntitlementProvider))
                _StatStrip(
                  balance: card.balance,
                  limit: card.creditLimit,
                  available: available,
                )
              else
                _LimitRow(card: card),
              const SizedBox(height: 12),
              TabBar(
                // Large text needs more than a third of the sheet per tab.
                isScrollable: scrolls,
                tabAlignment: scrolls ? TabAlignment.start : null,
                labelPadding: EdgeInsets.symmetric(
                  horizontal: offerBank == null ? 4 : 8,
                ),
                labelColor: AppColors.foreground,
                unselectedLabelColor: palette.muted,
                indicatorColor: AppColors.primary,
                indicatorSize: TabBarIndicatorSize.label,
                labelStyle: AppText.bodyMd().copyWith(
                  fontWeight: FontWeight.w600,
                ),
                unselectedLabelStyle: AppText.bodyMd(),
                tabs: [
                  _TabLabel(
                    label: 'Rewards',
                    count:
                        rewards.length + (rotating?.current?.rows.length ?? 0),
                  ),
                  _TabLabel(label: 'Credits', count: credits.length),
                  _TabLabel(label: 'Benefits', count: benefits.length),
                  if (offerBank != null)
                    _TabLabel(
                      label: 'Offers',
                      count: offers.where((o) => !o.isUsed).length,
                    ),
                ],
              ),
              Flexible(
                child: TabBarView(
                  children: [
                    _RewardsTab(
                      rewards: rewards,
                      rotating: rotating,
                      async: rewardsAsync,
                      card: card,
                      bonusGroups: bonusGroups,
                    ),
                    _CreditsTab(
                      credits: credits,
                      async: perksAsync,
                      onRetry: retryPerks,
                    ),
                    _BenefitsTab(
                      benefits: benefits,
                      async: perksAsync,
                      onRetry: retryPerks,
                    ),
                    if (offerBank != null)
                      _OffersTab(offerBank, offers, card.cardId),
                  ],
                ),
              ),
              if (card.source == 'manual') ...[
                const SizedBox(height: 8),
                TextButton.icon(
                  onPressed: () => _confirmDelete(context, ref, card),
                  icon: const Icon(LucideIcons.trash2, size: 18),
                  label: const Text('Delete card'),
                  style: TextButton.styleFrom(foregroundColor: palette.red),
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }
}

Future<void> _confirmDelete(
  BuildContext context,
  WidgetRef ref,
  CardSummary card,
) async {
  final palette = AppPalette.of(context);
  final messenger = ScaffoldMessenger.of(context);
  final confirmed = await showDialog<bool>(
    context: context,
    builder: (ctx) => AlertDialog(
      backgroundColor: palette.sheet,
      title: const Text('Delete card?'),
      content: Text(
        // No "synced transactions are not affected" tail: free has no synced
        // transactions to reassure anyone about, and in Pro the sentence was
        // answering a question the dialog doesn't raise.
        'This removes "${card.displayName}${card.lastFour != null ? ' ••${card.lastFour}' : ''}" from your cards.',
        style: AppText.bodyMd(),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx, false),
          child: const Text('Cancel'),
        ),
        TextButton(
          onPressed: () => Navigator.pop(ctx, true),
          style: TextButton.styleFrom(foregroundColor: palette.red),
          child: const Text('Delete'),
        ),
      ],
    ),
  );
  if (confirmed != true) return;
  final userId = ref.read(authProvider).userId;
  if (userId == null) return;
  try {
    await ref
        .read(dataRepositoryProvider)
        .deleteManualCard(userId, card.cardId);
  } catch (e, st) {
    Log.e('cards-screen', 'card delete failed for ${card.cardId}', e, st);
    messenger.showSnackBar(
      SnackBar(
        content: Text("Couldn't remove ${card.displayName}. Try again."),
      ),
    );
    return;
  }
  ref.invalidate(cardsProvider);
  if (context.mounted) Navigator.pop(context);
}

/// Removes every card in a manual group — the equivalent of Disconnect for a
/// bank the user typed in rather than linked.
///
/// Deliberately loops [deleteManualCard] rather than reusing the institution
/// -scoped wipe that Disconnect uses. That wipe exists to be re-run by a sync
/// which immediately re-inserts the same cards, so it spares `card_overrides`
/// on purpose; here nothing is coming back, and the per-card path is what the
/// user already gets from the card sheet. Same end state, one primitive.
Future<void> _confirmDeleteManualGroup(
  BuildContext context,
  WidgetRef ref,
  String label,
  List<CardSummary> cards,
) async {
  final palette = AppPalette.of(context);
  final messenger = ScaffoldMessenger.of(context);
  final n = cards.length;
  final confirmed = await showDialog<bool>(
    context: context,
    builder: (ctx) => AlertDialog(
      backgroundColor: palette.sheet,
      title: Text('Delete $label?'),
      content: Text(
        n == 1
            ? 'This removes the 1 card you added under $label.'
            : 'This removes all $n cards you added under $label.',
        style: AppText.bodyMd(),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx, false),
          child: const Text('Cancel'),
        ),
        TextButton(
          onPressed: () => Navigator.pop(ctx, true),
          style: TextButton.styleFrom(foregroundColor: palette.red),
          child: const Text('Delete'),
        ),
      ],
    ),
  );
  if (confirmed != true) return;
  final userId = ref.read(authProvider).userId;
  if (userId == null) return;
  final repo = ref.read(dataRepositoryProvider);
  try {
    for (final c in cards) {
      await repo.deleteManualCard(userId, c.cardId);
    }
    ref.invalidate(cardsProvider);
    messenger.showSnackBar(
      SnackBar(content: Text(n == 1 ? 'Removed $label' : 'Removed $n cards')),
    );
  } catch (e, st) {
    Log.e('cards-screen', 'manual group delete failed for $label', e, st);
    messenger.showSnackBar(
      SnackBar(content: Text("Couldn't remove $label. Try again.")),
    );
  }
}

/// Free tier's stand-in for [_StatStrip]: only the limit the user typed.
class _LimitRow extends ConsumerWidget {
  const _LimitRow({required this.card});
  final CardSummary card;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    final limit = card.creditLimit;
    final editable = card.isCreditCard;
    return GestureDetector(
      onTap: editable ? () => _editLimit(context, ref, card) : null,
      behavior: HitTestBehavior.opaque,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 14),
        decoration: BoxDecoration(
          color: palette.secondary,
          borderRadius: BorderRadius.circular(kRadiusM),
        ),
        child: Row(
          children: [
            Text('Credit limit', style: AppText.labelSm()),
            const Spacer(),
            Text(
              limit == null ? 'Add limit' : _money(limit),
              style: limit == null
                  ? AppText.bodySm(color: palette.muted)
                  : AppText.monoMd(color: AppColors.foreground)
                        .copyWith(fontSize: 15, fontWeight: FontWeight.w700),
            ),
            if (editable) ...[
              const SizedBox(width: 8),
              Icon(LucideIcons.pencil, size: 13, color: palette.muted),
            ],
          ],
        ),
      ),
    );
  }
}

class _StatStrip extends StatelessWidget {
  const _StatStrip({
    required this.balance,
    required this.limit,
    required this.available,
  });

  final double balance;
  final double? limit;
  final double? available;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return Container(
      padding: const EdgeInsets.symmetric(vertical: 12),
      decoration: BoxDecoration(
        color: palette.secondary,
        borderRadius: BorderRadius.circular(kRadiusM),
      ),
      child: Row(
        children: [
          _statCell(context, 'Used', _money(balance)),
          _divider(palette),
          _statCell(context, 'Limit', _money(limit)),
          _divider(palette),
          _statCell(
            context,
            'Available',
            _money(available),
            color: palette.green,
          ),
        ],
      ),
    );
  }

  Widget _statCell(
    BuildContext context,
    String label,
    String value, {
    Color? color,
  }) {
    return Expanded(
      child: Column(
        children: [
          Text(label, style: AppText.labelSm()),
          const SizedBox(height: 2),
          FittedBox(
            fit: BoxFit.scaleDown,
            child: Text(
              value,
              style: AppText.monoMd(color: color ?? AppColors.foreground)
                  .copyWith(fontSize: 15, fontWeight: FontWeight.w700),
            ),
          ),
        ],
      ),
    );
  }

  Widget _divider(AppPalette palette) =>
      Container(width: 1, height: 32, color: palette.border);
}

/// Wireframe `XnuHS` - small modal for editing a manual card's credit limit.
class _EditCreditLimitSheet extends ConsumerStatefulWidget {
  const _EditCreditLimitSheet({required this.card});
  final CardSummary card;

  @override
  ConsumerState<_EditCreditLimitSheet> createState() =>
      _EditCreditLimitSheetState();
}

class _EditCreditLimitSheetState extends ConsumerState<_EditCreditLimitSheet> {
  late final TextEditingController _ctrl = TextEditingController(
    text: widget.card.creditLimit == null
        ? ''
        : widget.card.creditLimit!.toStringAsFixed(0),
  );
  bool _saving = false;

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  double? get _parsed => double.tryParse(_ctrl.text.replaceAll(',', ''));

  bool get _canSave {
    final p = _parsed;
    if (p == null || p <= 0) return false;
    return p != widget.card.creditLimit;
  }

  Future<void> _save() async {
    final value = _parsed;
    if (value == null) return;
    final userId = ref.read(authProvider).userId;
    if (userId == null) return;
    setState(() => _saving = true);
    try {
      await ref
          .read(dataRepositoryProvider)
          .updateManualCreditLimit(
            userId,
            widget.card.cardId,
            limit: value,
            name: widget.card.name,
            lastFour: widget.card.lastFour,
            provider: widget.card.provider,
            accountType: widget.card.accountType,
          );
      if (mounted) Navigator.pop(context, true);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: EdgeInsets.only(
        bottom: MediaQuery.of(context).viewInsets.bottom,
      ),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(20, 8, 20, 32),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text('Edit credit limit', style: AppText.titleLg()),
            const SizedBox(height: 16),
            TextField(
              controller: _ctrl,
              autofocus: true,
              keyboardType: const TextInputType.numberWithOptions(
                decimal: false,
              ),
              inputFormatters: [
                FilteringTextInputFormatter.allow(RegExp(r'[\d,]')),
              ],
              onChanged: (_) => setState(() {}),
              style: AppText.monoLg().copyWith(fontSize: 32),
              decoration: const InputDecoration(
                prefixText: '\$ ',
                prefixStyle: TextStyle(fontSize: 28),
                hintText: '0',
              ),
            ),
            const SizedBox(height: 16),
            SizedBox(
              height: 52,
              child: ElevatedButton(
                onPressed: !_canSave || _saving ? null : _save,
                child: _saving
                    ? const SizedBox(
                        width: 22,
                        height: 22,
                        child: CircularProgressIndicator(
                          strokeWidth: 2.5,
                          color: AppColors.onPrimary,
                        ),
                      )
                    : const Text('Save'),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// Wireframe `cD1A9` — the per-card due-date line.
///
/// Two states by design: a set date shows how soon it falls (amber when it's
/// close), and an unset one is a quiet "Add due date" affordance — **not** an
/// error. Most cards will never have one, because banks don't supply a due date
/// and the user has to type it.
class _DueDateLine extends ConsumerWidget {
  const _DueDateLine({required this.card, this.pill = false});
  final CardSummary card;

  /// Free tier: a tile beside the Limit tile instead of a centred line.
  final bool pill;

  static String ordinal(int day) {
    if (day >= 11 && day <= 13) return '${day}th';
    return switch (day % 10) {
      1 => '${day}st',
      2 => '${day}nd',
      3 => '${day}rd',
      _ => '${day}th',
    };
  }

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    final dueDay = card.dueDay;

    // Wireframe: a calendar icon then the text, left-aligned on its own line.
    Widget line(List<InlineSpan> spans, Color iconColor) {
      final row = Row(
        // Centered on its own line under the card's stats.
        mainAxisAlignment: pill
            ? MainAxisAlignment.start
            : MainAxisAlignment.center,
        children: [
          Icon(LucideIcons.calendar, size: 13, color: iconColor),
          const SizedBox(width: 6),
          Flexible(
            child: Text.rich(
              TextSpan(
                style: AppText.bodySm(color: palette.muted),
                children: spans,
              ),
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
            ),
          ),
        ],
      );
      if (pill) {
        return GestureDetector(
          onTap: () => showDueDateSheet(context, ref, card),
          behavior: HitTestBehavior.opaque,
          child: Container(
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
            alignment: Alignment.centerLeft,
            decoration: BoxDecoration(
              color: palette.secondary,
              borderRadius: BorderRadius.circular(kRadiusS),
            ),
            child: row,
          ),
        );
      }
      return InkWell(
        onTap: () => showDueDateSheet(context, ref, card),
        child: Padding(
          padding: const EdgeInsets.symmetric(vertical: 4),
          child: row,
        ),
      );
    }

    if (dueDay == null) {
      return line([const TextSpan(text: 'Add due date')], palette.muted);
    }
    final days = PaymentReminderService.daysUntilDue(dueDay, DateTime.now());
    // The urgency clause is ALWAYS accent-coloured — it is the part the eye is
    // meant to catch. Only the date itself stays in the body colour.
    return line([
      TextSpan(text: 'Due ${ordinal(dueDay)}', style: AppText.bodySm()),
      TextSpan(
        text: days == 0 ? ' · today' : ' · in $days day${days == 1 ? '' : 's'}',
        style: AppText.bodySm(color: AppColors.primary),
      ),
    ], palette.muted);
  }
}
