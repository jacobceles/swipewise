import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../../offers/offer_models.dart';
import '../../offers/offer_providers.dart';
import '../../offers/offer_settings.dart';
import '../../theme/app_theme.dart';
import 'offer_bank_page.dart';
import 'offer_sync_screen.dart';
import 'offer_texts.dart';
import 'offer_widgets.dart';

/// The one row a bank's offers have: connect it, then its state and Sync.
class OfferBankRow extends ConsumerWidget {
  const OfferBankRow(
    this.bank, {
    super.key,
    this.opensPage = true,
    this.named = false,
  });

  final OfferBank bank;

  /// False on the bank's own page.
  final bool opensPage;

  /// Where nothing around the row says which bank it is.
  final bool named;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final connections = ref.watch(offerConnectionsProvider).value;
    final supported = ref.watch(offersSupportedProvider).value ?? false;
    final offers = ref.watch(offersProvider).value ?? const [];
    final saved = offers.where((o) => o.offer.bank == bank && !o.isUsed).length;
    // On a phone that can't open a bank, only what a backup brought.
    if (connections == null || (!supported && saved == 0)) {
      return const SizedBox.shrink();
    }
    final connection = connections[bank];
    final text = bankRowText(
      bank,
      connection,
      saved: saved,
      settings:
          (ref.watch(offerSettingsProvider).value ??
          OfferSettings.bundled)[bank],
      now: DateTime.now(),
    );
    final connected = connection?.isConnected ?? false;
    void sync() => connected
        ? openOfferSync(context, bank)
        : showConnectOffers(context, bank);
    final button = supported ? text.button : null;
    return OfferBox(
      onTap: connected || saved > 0
          ? opensPage
                ? () => Navigator.of(context).push(
                    MaterialPageRoute<void>(
                      builder: (_) => OfferBankPage(bank),
                    ),
                  )
                : null
          : button == null
          ? null
          : sync,
      child: Row(
        children: [
          Icon(
            text.icon,
            size: 18,
            color: text.warn ? AppColors.amber : AppColors.offer,
          ),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  named && !text.title.contains(bank.label)
                      ? '${bank.label}: ${text.title}'
                      : text.title,
                  style: AppText.bodyMd().copyWith(fontWeight: FontWeight.w600),
                ),
                if (text.body.isNotEmpty)
                  Text(text.body, style: AppText.bodySm()),
              ],
            ),
          ),
          if (button != null) ...[
            const SizedBox(width: 8),
            _RowButton(button, quiet: button == 'Sync', onTap: sync),
          ],
        ],
      ),
    );
  }
}

class _RowButton extends StatelessWidget {
  const _RowButton(this.label, {required this.quiet, required this.onTap});

  final String label;
  final bool quiet;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    const padding = EdgeInsets.symmetric(horizontal: 14);
    const size = Size(0, 34);
    final text = Text(label);
    return quiet
        ? OutlinedButton(
            onPressed: onTap,
            style: OutlinedButton.styleFrom(
              padding: padding,
              minimumSize: size,
              shape: const StadiumBorder(),
              textStyle: AppText.bodySm().copyWith(fontWeight: FontWeight.w600),
            ),
            child: text,
          )
        : ElevatedButton(
            onPressed: onTap,
            style: ElevatedButton.styleFrom(
              padding: padding,
              minimumSize: size,
              shape: const StadiumBorder(),
              textStyle: AppText.bodySm().copyWith(fontWeight: FontWeight.w600),
            ),
            child: text,
          );
  }
}

Future<void> openOfferSync(BuildContext context, OfferBank bank) =>
    Navigator.of(context)
        .push(MaterialPageRoute<void>(builder: (_) => OfferSyncScreen(bank)));

/// What people must know before the first sync, said once.
Future<void> showConnectOffers(BuildContext context, OfferBank bank) async {
  final go = await showModalBottomSheet<bool>(
    context: context,
    isScrollControlled: true,
    backgroundColor: AppColors.sheet,
    showDragHandle: true,
    builder: (ctx) => SafeArea(
      child: SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(20, 0, 20, 12),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text('Get your ${bank.label} offers', style: AppText.titleLg()),
            const SizedBox(height: 8),
            Text(
              'SwipeWise adds every offer to your cards, then reminds you at '
              'the store.',
              style: AppText.bodyMd(),
            ),
            const SizedBox(height: 20),
            _Point(
              LucideIcons.lock,
              "You sign in on ${bank.label}'s own site",
              'SwipeWise never saves your password.',
            ),
            const _Point(
              LucideIcons.tag,
              'Every offer is added',
              "Now, and each time you sync. Added offers can't be removed.",
            ),
            const _Point(
              LucideIcons.shieldCheck,
              'Your bank sign-in stays on this phone',
              'Offers are backed up only if you turn on wallet backup.',
            ),
            const SizedBox(height: 8),
            ElevatedButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: Text('Continue to ${bank.label}'),
            ),
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('Not now'),
            ),
          ],
        ),
      ),
    ),
  );
  if (go == true && context.mounted) await openOfferSync(context, bank);
}

class _Point extends StatelessWidget {
  const _Point(this.icon, this.title, this.body);

  final IconData icon;
  final String title;
  final String body;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(bottom: 14),
    child: Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Icon(icon, size: 20, color: AppColors.primary),
        const SizedBox(width: 12),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                title,
                style: AppText.bodyMd().copyWith(fontWeight: FontWeight.w600),
              ),
              Text(body, style: AppText.bodySm()),
            ],
          ),
        ),
      ],
    ),
  );
}
