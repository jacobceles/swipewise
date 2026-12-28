import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../../offers/offer_advice.dart';
import '../../offers/offer_models.dart';
import '../../offers/offer_providers.dart';
import '../../providers/auth_provider.dart';
import '../../providers/data_providers.dart';
import '../../theme/app_theme.dart';
import '../../widgets/card_art_thumb.dart';
import 'offer_texts.dart';
import 'offer_widgets.dart';

Future<void> showOfferDetails(BuildContext context, OfferWithCards offer) =>
    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      backgroundColor: AppColors.sheet,
      showDragHandle: true,
      builder: (_) => _OfferDetails(offer),
    );

class _OfferDetails extends ConsumerStatefulWidget {
  const _OfferDetails(this.opened);

  final OfferWithCards opened;

  @override
  ConsumerState<_OfferDetails> createState() => _OfferDetailsState();
}

class _OfferDetailsState extends ConsumerState<_OfferDetails> {
  bool _termsOpen = false;

  /// The saved state now: "Mark as used" changes it while the sheet is open.
  OfferWithCards get _offer {
    final opened = widget.opened.offer;
    return ref
            .watch(offersProvider)
            .value
            ?.where(
              (o) => o.offer.bank == opened.bank && o.offer.id == opened.id,
            )
            .firstOrNull ??
        widget.opened;
  }

  Future<void> _setUsed(OfferWithCards o, {required bool used}) async {
    final userId = ref.read(authProvider).userId;
    if (userId == null) return;
    await ref
        .read(offerRepositoryProvider)
        .setUsedByUser(userId, o.offer, used: used);
    if (mounted) ref.read(offerGenerationProvider.notifier).bump();
  }

  @override
  Widget build(BuildContext context) {
    final o = _offer;
    final offer = o.offer;
    final now = DateTime.now();
    final wallet = ref.watch(offerWalletProvider);
    final cards = o.cardsToUse(wallet);
    final use = o.cards
        .map((c) => c.status)
        .where((s) => s.lastUsedOn != null)
        .firstOrNull;
    final markedByUser = o.cards.any((c) => c.status.usedByUser);
    final state = o.isUsed
        ? 'Used'
        : o.usable.isNotEmpty
        ? 'Added'
        : 'Not added';
    final facts = [
      (
        'Where',
        offer.channel == OfferChannel.unknown
            ? 'Not clear. Check the terms'
            : channelText(offer),
      ),
      (
        'Minimum',
        offer.minSpend == null ? 'None' : offerMoney(offer.minSpend!),
      ),
      if (offer.maxUses != null)
        ('Works', offer.maxUses == 1 ? 'Once' : 'Up to ${offer.maxUses} times'),
      if (endsInFull(offer, now) case final ends?) ('Ends', ends),
      ('Pay', 'The store directly'),
      if (use != null)
        (
          'Last used',
          [
            use.lastUsedOn!,
            if (use.lastUsedAmount != null) offerMoney(use.lastUsedAmount!),
          ].join(' · '),
        ),
    ];
    return SafeArea(
      child: ConstrainedBox(
        constraints: BoxConstraints(
          maxHeight: MediaQuery.sizeOf(context).height * 0.85,
        ),
        child: SingleChildScrollView(
          padding: const EdgeInsets.fromLTRB(20, 0, 20, 20),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              Row(
                children: [
                  OfferIcon(offer),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(offer.store, style: AppText.titleLg()),
                        const SizedBox(height: 2),
                        Text(
                          '${offer.bank.label} offer',
                          style: AppText.bodySm(),
                        ),
                      ],
                    ),
                  ),
                  const SizedBox(width: 8),
                  OfferTag(state, warn: state == 'Not added'),
                ],
              ),
              const SizedBox(height: 16),
              Text(
                offer.rewardText,
                style: AppText.titleLg(color: AppColors.offer)
                    .copyWith(fontSize: 24, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 14),
              _Box([
                for (final (name, value) in facts)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 4),
                    child: Row(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Expanded(
                          child: Text(
                            name,
                            style: AppText.bodyMd(color: AppColors.mutedFg),
                          ),
                        ),
                        const SizedBox(width: 12),
                        Expanded(
                          flex: 2,
                          child: Text(
                            value,
                            textAlign: TextAlign.end,
                            style: AppText.bodyMd(),
                          ),
                        ),
                      ],
                    ),
                  ),
              ]),
              const SizedBox(height: 18),
              if (o.coversAllCards || cards.isNotEmpty) ...[
                Text(
                  cards.length > 1 ? 'PAY WITH ONE OF THESE' : 'PAY WITH',
                  style: AppText.labelSm(),
                ),
                const SizedBox(height: 8),
                _Box([
                  if (o.eligibleUnclear)
                    Text(
                      '${o.coversAllCards ? '${cardsText(o, wallet)}. ' : ''}'
                      '${offer.bank.label} doesn’t say which cards are '
                      'eligible.',
                      style: AppText.bodyMd(),
                    ),
                  for (final c in cards)
                    Padding(
                      padding: const EdgeInsets.symmetric(vertical: 5),
                      child: Row(
                        children: [
                          if (wallet[c.walletCardId] case final card?) ...[
                            CardArtThumb(card: card),
                            const SizedBox(width: 12),
                          ],
                          Expanded(
                            child: Text(cardText(c), style: AppText.bodyMd()),
                          ),
                          if (c.walletCardId != null) _Earns(c.walletCardId!),
                        ],
                      ),
                    ),
                ]),
                const SizedBox(height: 8),
              ],
              if (offer.terms == null)
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 12),
                  child: Text(
                    'Sign in to ${offer.bank.label} to see the full terms.',
                    style: AppText.bodySm(),
                  ),
                )
              else ...[
                InkWell(
                  onTap: () => setState(() => _termsOpen = !_termsOpen),
                  child: Padding(
                    padding: const EdgeInsets.symmetric(vertical: 14),
                    child: Row(
                      children: [
                        Expanded(
                          child: Text(
                            'Full terms from ${offer.bank.label}',
                            style: AppText.titleMd().copyWith(fontSize: 14),
                          ),
                        ),
                        Icon(
                          _termsOpen
                              ? LucideIcons.chevronUp
                              : LucideIcons.chevronDown,
                          size: 20,
                          color: AppColors.mutedFg,
                        ),
                      ],
                    ),
                  ),
                ),
                if (_termsOpen) Text(offer.terms!, style: AppText.bodySm()),
              ],
              // The bank says so itself at the next sync.
              if (markedByUser || o.usable.isNotEmpty) ...[
                const Divider(color: AppColors.border),
                TextButton(
                  onPressed: () => _setUsed(o, used: !markedByUser),
                  child: Text(
                    markedByUser
                        ? 'Not used after all? Put it back'
                        : 'Already used it? Mark as used',
                    style: AppText.bodySm().copyWith(fontSize: 13),
                  ),
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }
}

/// "Earns 1.5%": the card's everyday rate, on top of the offer.
class _Earns extends ConsumerWidget {
  const _Earns(this.cardId);

  final String cardId;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final base =
        (ref.watch(cardRewardsByCardProvider(cardId)).value ?? const [])
            .where((r) => r.isBaseline)
            .firstOrNull;
    final rate = base?.amount;
    if (rate == null) return const SizedBox.shrink();
    final n = rate % 1 == 0 ? rate.toStringAsFixed(0) : rate.toStringAsFixed(1);
    return OfferTag('Earns $n${base!.currency == 'USD' ? '%' : 'x'}');
  }
}

class _Box extends StatelessWidget {
  const _Box(this.children);

  final List<Widget> children;

  @override
  Widget build(BuildContext context) => Container(
    padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
    decoration: BoxDecoration(
      color: AppColors.card,
      borderRadius: BorderRadius.circular(kRadiusM),
      border: Border.all(color: AppColors.border),
    ),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: children,
    ),
  );
}
