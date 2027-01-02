import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../../models/card.dart';
import '../../offers/offer_models.dart';
import '../../providers/data_providers.dart';
import '../../theme/app_theme.dart';
import '../../util/category_icons.dart';
import 'offer_details_sheet.dart';
import 'offer_texts.dart';

/// The wallet's cards by id, for offers' card names.
final offerWalletProvider = Provider<Map<String, CardSummary>>((ref) {
  final cards = ref.watch(cardsProvider).value ?? const <CardSummary>[];
  return {for (final c in cards) c.cardId: c};
});

/// The bordered box every row about offers sits in.
class OfferBox extends StatelessWidget {
  const OfferBox({super.key, required this.child, this.onTap, this.border});

  final Widget child;
  final VoidCallback? onTap;
  final Color? border;

  @override
  Widget build(BuildContext context) => Material(
    color: AppColors.card,
    shape: RoundedRectangleBorder(
      borderRadius: BorderRadius.circular(kRadiusM),
      side: BorderSide(color: border ?? AppColors.border),
    ),
    clipBehavior: Clip.antiAlias,
    child: InkWell(
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
        child: child,
      ),
    ),
  );
}

class OfferTag extends StatelessWidget {
  const OfferTag(this.text, {super.key, this.warn = false});

  final String text;
  final bool warn;

  @override
  Widget build(BuildContext context) => Container(
    padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
    decoration: BoxDecoration(
      color: warn ? AppColors.amberBg : AppColors.secondary,
      borderRadius: BorderRadius.circular(kRadiusPill),
    ),
    child: Text(
      text,
      style: AppText.bodySm(
        color: warn ? AppColors.amber : AppColors.foreground,
      ).copyWith(fontSize: 11, fontWeight: FontWeight.w600),
    ),
  );
}

class OfferIcon extends StatelessWidget {
  const OfferIcon(this.offer, {super.key});

  final BankOffer offer;

  @override
  Widget build(BuildContext context) {
    final kind = offer.channel == OfferChannel.pump ? 'gas' : _kind;
    final colors = colorsForCategory(kind, iconId: kind);
    return Container(
      width: 40,
      height: 40,
      alignment: Alignment.center,
      decoration: BoxDecoration(color: colors.bgColor, shape: BoxShape.circle),
      child: Icon(iconForCategory(kind), size: 18, color: colors.iconColor),
    );
  }

  String get _kind {
    final said = (offer.category ?? '').toLowerCase();
    if (said.contains('food') || said.contains('dining')) return 'dining';
    if (said.contains('grocer')) return 'grocery';
    if (said.contains('gas')) return 'gas';
    if (said.contains('travel')) return 'travel';
    if (said.contains('entertain')) return 'entertainment';
    if (said.contains('pet')) return 'pets';
    if (said.contains('health') || said.contains('beauty')) return 'drugStores';
    return 'onlineShopping';
  }
}

/// The one line about an offer under a store: "10% back on Freedom Flex".
class OfferLine extends ConsumerWidget {
  const OfferLine(this.offer, {super.key, this.cardOrder = const []});

  final OfferWithCards offer;

  /// The best cards at the store, best first.
  final List<String> cardOrder;

  @override
  Widget build(BuildContext context, WidgetRef ref) => Row(
    children: [
      const Icon(LucideIcons.tag, size: 13, color: AppColors.offer),
      const SizedBox(width: 5),
      Expanded(
        child: Text(
          storeLine(
            offer,
            ref.watch(offerWalletProvider),
            cardOrder: cardOrder,
          ),
          style: AppText.bodySm(color: AppColors.offer)
              .copyWith(fontSize: 12, fontWeight: FontWeight.w600),
        ),
      ),
    ],
  );
}

/// One offer in a list. [onCard] leaves the card's name out, for a list that
/// is about one card.
class OfferRow extends ConsumerWidget {
  const OfferRow(this.offer, {super.key, this.onCard = false});

  final OfferWithCards offer;
  final bool onCard;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final o = offer.offer;
    final now = DateTime.now();
    final ends = endsText(o, now);
    final min = o.minSpend;
    final uses = usesLine(o);
    final under = [
      if (!onCard) cardsText(offer, ref.watch(offerWalletProvider)),
      ?uses,
      if (onCard && uses == null && min == null) 'No minimum',
    ].join(' · ');
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Material(
        color: AppColors.card,
        borderRadius: BorderRadius.circular(kRadiusM),
        child: InkWell(
          borderRadius: BorderRadius.circular(kRadiusM),
          onTap: () => showOfferDetails(context, offer),
          child: Container(
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(kRadiusM),
              border: Border.all(color: AppColors.border),
            ),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                OfferIcon(o),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        crossAxisAlignment: CrossAxisAlignment.baseline,
                        textBaseline: TextBaseline.alphabetic,
                        children: [
                          Expanded(
                            child: Text(
                              o.store,
                              style: AppText.titleMd().copyWith(fontSize: 14),
                              maxLines: 2,
                              overflow: TextOverflow.ellipsis,
                            ),
                          ),
                          if (ends != null) ...[
                            const SizedBox(width: 8),
                            Text(
                              ends,
                              style: AppText.monoXs(
                                color: endsSoon(o, now)
                                    ? AppColors.amber
                                    : AppColors.mutedFg,
                              ),
                            ),
                          ],
                        ],
                      ),
                      const SizedBox(height: 2),
                      Text(
                        o.rewardText,
                        style: AppText.bodyMd(color: AppColors.offer)
                            .copyWith(fontWeight: FontWeight.w600),
                      ),
                      const SizedBox(height: 4),
                      Wrap(
                        spacing: 8,
                        runSpacing: 4,
                        crossAxisAlignment: WrapCrossAlignment.center,
                        children: [
                          if (min != null)
                            OfferTag('Spend ${offerMoney(min)} or more'),
                          OfferTag(
                            channelText(o),
                            warn: o.channel == OfferChannel.unknown,
                          ),
                          if (under.isNotEmpty)
                            Text(under, style: AppText.bodySm()),
                        ],
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// "Used · 2", closed until tapped.
class UsedOffers extends StatefulWidget {
  const UsedOffers(this.offers, {super.key, this.onCard = false});

  final List<OfferWithCards> offers;
  final bool onCard;

  @override
  State<UsedOffers> createState() => _UsedOffersState();
}

class _UsedOffersState extends State<UsedOffers> {
  bool _open = false;

  @override
  Widget build(BuildContext context) {
    if (widget.offers.isEmpty) return const SizedBox.shrink();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        InkWell(
          onTap: () => setState(() => _open = !_open),
          child: Padding(
            padding: const EdgeInsets.symmetric(vertical: 14, horizontal: 2),
            child: Row(
              children: [
                Expanded(
                  child: Text(
                    'Used · ${widget.offers.length}',
                    style: AppText.titleMd().copyWith(fontSize: 14),
                  ),
                ),
                Icon(
                  _open ? LucideIcons.chevronUp : LucideIcons.chevronDown,
                  size: 20,
                  color: AppColors.mutedFg,
                ),
              ],
            ),
          ),
        ),
        if (_open)
          for (final o in widget.offers)
            Opacity(opacity: 0.6, child: OfferRow(o, onCard: widget.onCard)),
      ],
    );
  }
}
