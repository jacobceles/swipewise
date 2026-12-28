import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../../offers/offer_models.dart';
import '../../offers/offer_providers.dart';
import '../../theme/app_theme.dart';
import '../../util/logger.dart';
import 'offer_bank_row.dart';
import 'offer_list.dart';
import 'offer_sync_screen.dart';

/// One bank's offers, from its row on Cards.
class OfferBankPage extends ConsumerWidget {
  const OfferBankPage(this.bank, {super.key});

  final OfferBank bank;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final offers = [
      for (final o in ref.watch(offersProvider).value ?? <OfferWithCards>[])
        if (o.offer.bank == bank) o,
    ];
    final connection = ref.watch(offerConnectionsProvider).value?[bank];
    return Scaffold(
      backgroundColor: AppColors.background,
      appBar: AppBar(title: Text('${bank.label} offers')),
      body: OfferList(
        offers,
        padding: const EdgeInsets.fromLTRB(20, 8, 20, 40),
        top: [OfferBankRow(bank, opensPage: false), const SizedBox(height: 14)],
        bottom: [
          if (connection?.isConnected ?? false) ...[
            const SizedBox(height: 16),
            const WeeklyReminder(),
            const SizedBox(height: 8),
            TextButton.icon(
              onPressed: () => _confirmDisconnect(context),
              icon: const Icon(LucideIcons.unlink, size: 18),
              label: Text('Disconnect ${bank.label} offers'),
              style: TextButton.styleFrom(foregroundColor: AppColors.red),
            ),
          ],
        ],
      ),
    );
  }

  Future<void> _confirmDisconnect(BuildContext context) async {
    final container = ProviderScope.containerOf(context, listen: false);
    final navigator = Navigator.of(context);
    final messenger = ScaffoldMessenger.of(context);
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: AppColors.sheet,
        title: Text('Disconnect ${bank.label} offers?'),
        content: Text(
          'This erases your ${bank.label} sign-in and saved offers from this '
          'phone. Your cards stay in SwipeWise, and offers already added stay '
          'on them at ${bank.label}.',
          style: AppText.bodyMd(),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('Cancel'),
          ),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            style: TextButton.styleFrom(foregroundColor: AppColors.red),
            child: const Text('Disconnect'),
          ),
        ],
      ),
    );
    if (confirmed != true) return;
    try {
      await disconnectOffers(container, bank);
      navigator.pop();
      messenger.showSnackBar(
        SnackBar(content: Text('Disconnected ${bank.label} offers')),
      );
    } catch (e, st) {
      Log.e('offers', 'disconnect failed', e, st);
      messenger.showSnackBar(
        SnackBar(content: Text("Couldn't disconnect. Try again.")),
      );
    }
  }
}
