part of 'cards_screen.dart';

class _MiniStat extends StatelessWidget {
  const _MiniStat({
    required this.label,
    required this.value,
    this.valueColor,
    this.onEdit,
    this.placeholder = false,
  });

  final String label;
  final String value;
  final Color? valueColor;
  final VoidCallback? onEdit;

  /// [value] is a prompt ("Add limit"), not a figure: body font, muted.
  final bool placeholder;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return GestureDetector(
      onTap: onEdit,
      behavior: HitTestBehavior.opaque,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
        decoration: BoxDecoration(
          color: palette.secondary,
          borderRadius: BorderRadius.circular(kRadiusS),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Expanded(child: Text(label, style: AppText.labelSm())),
                if (onEdit != null)
                  Icon(LucideIcons.pencil, size: 11, color: palette.muted),
              ],
            ),
            const SizedBox(height: 2),
            Text(
              value,
              style: placeholder
                  ? AppText.bodySm(color: palette.muted)
                  : AppText.monoMd(
                      color: valueColor ?? AppColors.foreground,
                    ).copyWith(fontWeight: FontWeight.w600),
            ),
          ],
        ),
      ),
    );
  }
}

class _CardRow extends ConsumerWidget {
  const _CardRow({required this.card, this.hideUtilization = false});
  final CardSummary card;
  // True for orphan-bank rows: the utilization bar would mislead since
  // the balance/limit data is stale; the wireframe omits it.
  final bool hideUtilization;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    final util = card.utilization;
    final utilColor = util == null
        ? palette.muted
        : (util < 0.30
              ? palette.green
              : (util < 0.70 ? palette.amber : palette.red));
    final available =
        card.creditAvailable ??
        (card.creditLimit != null ? card.creditLimit! - card.balance : null);
    final showIdentify = IdentifyCardBanner.shouldShowFor(card);
    final isPro = ref.watch(proEntitlementProvider);

    final rowContainer = Container(
      decoration: BoxDecoration(
        color: AppColors.card,
        borderRadius: BorderRadius.circular(kRadiusM),
        border: Border.all(
          color: showIdentify ? palette.amber : palette.border,
        ),
      ),
      clipBehavior: Clip.antiAlias,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          InkWell(
            onTap: () => _openCardDetails(context, ref, card),
            child: Padding(
              padding: const EdgeInsets.fromLTRB(14, 14, 14, 10),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.center,
                children: [
                  _CardArt(card: card),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            Flexible(
                              child: Text(
                                card.displayName,
                                style: AppText.titleMd().copyWith(fontSize: 15),
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                              ),
                            ),
                            const SizedBox(width: 6),
                            GestureDetector(
                              behavior: HitTestBehavior.opaque,
                              onTap: () =>
                                  showCardProductPicker(context, ref, card),
                              child: Icon(
                                LucideIcons.pencil,
                                size: 14,
                                color: palette.muted,
                              ),
                            ),
                            if (card.isDormant()) ...[
                              const SizedBox(width: 6),
                              Container(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 6,
                                  vertical: 2,
                                ),
                                decoration: BoxDecoration(
                                  color: palette.amberBg,
                                  borderRadius: BorderRadius.circular(
                                    kRadiusXs,
                                  ),
                                ),
                                child: Text(
                                  'unused 90d+',
                                  style: AppText.labelSm(
                                    color: palette.amber,
                                  ).copyWith(letterSpacing: 0, fontSize: 10),
                                ),
                              ),
                            ],
                          ],
                        ),
                        const SizedBox(height: 2),
                        _CardDigits(card: card),
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ),
          Padding(
            padding: const EdgeInsets.fromLTRB(14, 0, 14, 14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                if (!isPro)
                  // Free: the limit the user typed and the due date, side by
                  // side. No Used/Available without bank data.
                  IntrinsicHeight(
                    child: Row(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Expanded(
                          child: _MiniStat(
                            label: 'Limit',
                            value: card.creditLimit == null
                                ? 'Add limit'
                                : _money(card.creditLimit),
                            placeholder: card.creditLimit == null,
                            onEdit: card.isCreditCard
                                ? () => _editLimit(context, ref, card)
                                : null,
                          ),
                        ),
                        if (card.isCreditCard) ...[
                          const SizedBox(width: 8),
                          Expanded(child: _DueDateLine(card: card, pill: true)),
                        ],
                      ],
                    ),
                  )
                else
                  Row(
                    children: [
                      Expanded(
                        child: _MiniStat(
                          label: 'Used',
                          value: _money(card.balance),
                        ),
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: _MiniStat(
                          label: 'Limit',
                          value: _money(card.creditLimit),
                          onEdit: card.isCreditCard
                              ? () => _editLimit(context, ref, card)
                              : null,
                        ),
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: _MiniStat(
                          label: 'Available',
                          value: _money(available),
                          valueColor: palette.green,
                        ),
                      ),
                    ],
                  ),
                if (isPro && util != null && !hideUtilization) ...[
                  const SizedBox(height: 10),
                  ClipRRect(
                    borderRadius: BorderRadius.circular(3),
                    child: LinearProgressIndicator(
                      value: util,
                      minHeight: 6,
                      backgroundColor: palette.secondary,
                      valueColor: AlwaysStoppedAnimation<Color>(utilColor),
                    ),
                  ),
                ],
                if (isPro && card.isCreditCard) ...[
                  const SizedBox(height: 10),
                  _DueDateLine(card: card),
                ],
                if (showIdentify) ...[
                  const SizedBox(height: 10),
                  IdentifyCardBanner(card: card),
                ],
              ],
            ),
          ),
        ],
      ),
    );

    return rowContainer;
  }
}

/// "•••• 1234", and for a card with versions which one it is.
class _CardDigits extends StatelessWidget {
  const _CardDigits({required this.card});
  final CardSummary card;

  @override
  Widget build(BuildContext context) => Text.rich(
    TextSpan(
      text: '•••• ${card.lastFour ?? '----'}',
      style: AppText.monoXs(),
      children: [
        if (card.versionNote != null)
          TextSpan(
            text: ' · ${card.versionNote}',
            style: AppText.bodySm(color: AppPalette.of(context).muted),
          ),
      ],
    ),
  );
}

class _CardArt extends StatelessWidget {
  const _CardArt({required this.card});
  final CardSummary card;

  @override
  Widget build(BuildContext context) {
    final colors = _gradientFor(card.name);
    // Art preference order:
    //   1. `imageUrl` — the seed catalog's matched card image, only
    //      ever populated for identified credit-card products.
    //   2. `institutionLogo` — the bank's logo from Sophtron, populated
    //      for every Sophtron-sourced card (credit *and* debit). This
    //      is the only way debit accounts can show anything bank-
    //      specific: the seed catalog is credit-card-only, so debit
    //      accounts can never have an `imageUrl`. Falling through to
    //      the logo gives the row a recognisable identity instead of
    //      the generic gradient.
    //   3. The hashed gradient fallback for everything else (manual
    //      cards, unidentified credits with no logo).
    final art = card.imageUrl?.trim().isNotEmpty == true
        ? card.imageUrl
        : (card.institutionLogo?.trim().isNotEmpty == true
              ? card.institutionLogo
              : null);
    return Container(
      width: 56,
      height: 36,
      decoration: BoxDecoration(
        gradient: LinearGradient(
          begin: Alignment.topLeft,
          end: Alignment.bottomRight,
          colors: colors,
        ),
        borderRadius: BorderRadius.circular(6),
        image: art != null
            ? DecorationImage(
                image: CachedNetworkImageProvider(art),
                fit: BoxFit.cover,
              )
            : null,
      ),
    );
  }

  static List<Color> _gradientFor(String name) {
    final h = name.hashCode.abs();
    final palette = [
      [const Color(0xFF1A3A6E), const Color(0xFF0A1A3A)],
      [const Color(0xFF8B6914), const Color(0xFF4A3508)],
      [const Color(0xFF6B1A1A), const Color(0xFF2A0808)],
      [const Color(0xFF1F4F2A), const Color(0xFF0A2A14)],
      [const Color(0xFF3D2E12), const Color(0xFF1A1208)],
    ];
    return palette[h % palette.length];
  }
}
