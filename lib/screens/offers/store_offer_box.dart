import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../../offers/offer_advice.dart';
import '../../offers/offer_models.dart';
import '../../theme/app_theme.dart';
import 'offer_details_sheet.dart';
import 'offer_texts.dart';

/// "Offer here" on a store's page, with what it comes to against the usual
/// best card.
class StoreOfferBox extends StatelessWidget {
  const StoreOfferBox(this.advice, {super.key});

  final StoreOffer advice;

  @override
  Widget build(BuildContext context) {
    final offer = advice.offer.offer;
    final comparison = advice.comparison;
    final ends = endsText(offer, DateTime.now());
    final where = switch (offer.channel) {
      OfferChannel.inStore || OfferChannel.both => null,
      _ => '${channelText(offer)}. ',
    };
    final min = offer.minSpend;
    return Padding(
      padding: const EdgeInsets.only(bottom: 10),
      child: Material(
        color: AppColors.offerSurface,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(kRadiusM),
          side: const BorderSide(color: AppColors.offerBorder),
        ),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: () => showOfferDetails(context, advice.offer),
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Row(
                  children: [
                    const Icon(
                      LucideIcons.tag,
                      size: 14,
                      color: AppColors.offer,
                    ),
                    const SizedBox(width: 6),
                    Expanded(
                      child: Text(
                        advice.forKind ? '${offer.store} offer' : 'Offer here',
                        style: AppText.bodySm(color: AppColors.offer)
                            .copyWith(fontWeight: FontWeight.w600),
                      ),
                    ),
                    if (ends != null)
                      Text(
                        ends == 'Last day' ? ends : 'Ends $ends',
                        style: AppText.monoXs(color: AppColors.offerMuted),
                      ),
                  ],
                ),
                const SizedBox(height: 5),
                Text(
                  min == null
                      ? offer.rewardText
                      : '${offer.rewardText} if you spend ${offerMoney(min)}',
                  style: AppText.titleMd().copyWith(fontSize: 15),
                ),
                const SizedBox(height: 2),
                Text(
                  '${where ?? ''}Only if you pay with ${payWithText(advice)}',
                  style: AppText.bodySm(color: AppColors.offerMuted),
                ),
                if (usesLine(offer) case final uses?)
                  Text(
                    uses,
                    style: AppText.bodySm(color: AppColors.offerMuted),
                  ),
                if (advice.forKind)
                  Text(
                    'Should count here. Check the terms.',
                    style: AppText.bodySm(color: AppColors.offerMuted),
                  ),
                if (comparison != null) ...[
                  const Padding(
                    padding: EdgeInsets.symmetric(vertical: 8),
                    child: Divider(height: 1, color: AppColors.offerBorder),
                  ),
                  Text(
                    'If you spend ${offerMoney(comparison.amount)}, you get '
                    'about',
                    style: AppText.bodySm(color: AppColors.offerMuted),
                  ),
                  const SizedBox(height: 3),
                  _Line('${comparison.cardName} + offer', comparison.withOffer),
                  if (comparison.best case final best?)
                    _Line(comparison.bestName!, best),
                  if (comparison.bestFrom case final from?) ...[
                    const SizedBox(height: 4),
                    Text(
                      'Above about ${offerMoney(from)}, '
                      '${comparison.bestName} earns more',
                      style: AppText.bodySm(color: AppColors.offerMuted),
                    ),
                  ],
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _Line extends StatelessWidget {
  const _Line(this.name, this.dollars);

  final String name;
  final double dollars;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(top: 2),
    child: Row(
      children: [
        Expanded(
          child: Text(name, style: AppText.bodyMd().copyWith(fontSize: 13)),
        ),
        const SizedBox(width: 12),
        Text(
          '\$${dollars.toStringAsFixed(2)}',
          style: AppText.bodyMd().copyWith(
            fontSize: 13,
            fontWeight: FontWeight.w700,
          ),
        ),
      ],
    ),
  );
}
