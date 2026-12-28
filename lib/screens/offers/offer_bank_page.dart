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
import 'offer_texts.dart';
import 'offer_widgets.dart';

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
    final logins = [
      for (final c
          in ref.watch(offerConnectionsProvider).value ??
              const <OfferConnection>[])
        if (c.bank == bank && c.isConnected) c.login,
    ];
    final cards = ref.watch(offerLoginCardsProvider).value ?? const {};
    final wallet = ref.watch(offerWalletProvider);
    return Scaffold(
      backgroundColor: AppColors.background,
      appBar: AppBar(title: Text('${bank.label} offers')),
      body: OfferList(
        offers,
        padding: const EdgeInsets.fromLTRB(20, 8, 20, 40),
        top: [
          OfferBankRow(bank, opensPage: false),
          OfferCardsLeftOver(bank),
          const SizedBox(height: 14),
        ],
        bottom: [
          if (logins.isNotEmpty) ...[
            const SizedBox(height: 16),
            const WeeklyReminder(),
            const SizedBox(height: 8),
            if (ref.watch(offersSupportedProvider).value ?? false)
              TextButton.icon(
                onPressed: () => addOfferLogin(context, ref, bank),
                icon: const Icon(LucideIcons.plus, size: 18),
                label: Text('Add another ${bank.label} login'),
              ),
            for (final (login, name) in [
              if (logins.length == 1)
                (logins.single, '${bank.label} offers')
              else
                for (final (i, name) in loginNames(
                  logins,
                  cards,
                  wallet,
                ).indexed)
                  (logins[i], name),
            ])
              TextButton.icon(
                onPressed: () => _confirmDisconnect(context, login, name),
                icon: const Icon(LucideIcons.unlink, size: 18),
                label: Text('Disconnect $name'),
                style: TextButton.styleFrom(foregroundColor: AppColors.red),
              ),
          ],
        ],
      ),
    );
  }

  Future<void> _confirmDisconnect(
    BuildContext context,
    OfferLogin login,
    String name,
  ) async {
    final container = ProviderScope.containerOf(context, listen: false);
    final navigator = Navigator.of(context);
    final messenger = ScaffoldMessenger.of(context);
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: AppColors.sheet,
        title: Text('Disconnect $name?'),
        content: Text(
          'This erases this ${bank.label} sign-in and its saved offers from this '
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
      await disconnectOffers(container, login);
      navigator.pop();
      messenger.showSnackBar(SnackBar(content: Text('Disconnected $name')));
    } catch (e, st) {
      Log.e('offers', 'disconnect failed', e, st);
      messenger.showSnackBar(
        SnackBar(content: Text("Couldn't disconnect. Try again.")),
      );
    }
  }
}
