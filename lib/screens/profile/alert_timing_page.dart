import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../../nearby/geofence_channel.dart';
import '../../providers/auth_provider.dart';
import '../../providers/data_providers.dart';
import '../../providers/nearby_providers.dart';
import '../../theme/app_theme.dart';
import '../../util/logger.dart';
import 'profile_ui.dart';
import 'store_filter_sheet.dart';

/// Automatic arrival timing and the stores that never send an alert.
class AlertTimingPage extends ConsumerStatefulWidget {
  const AlertTimingPage({super.key});

  @override
  ConsumerState<AlertTimingPage> createState() => _AlertTimingPageState();
}

class _AlertTimingPageState extends ConsumerState<AlertTimingPage> {
  Future<void> _unmute(String merchantId) async {
    final messenger = ScaffoldMessenger.of(context);
    final userId = ref.read(sessionProvider).userId;
    if (userId == null) return;
    var saved = false;
    try {
      saved = await ref
          .read(dataRepositoryProvider)
          .unmuteMerchant(userId, merchantId);
    } catch (e, st) {
      Log.e('alert-timing', 'unmute failed for $merchantId', e, st);
    }
    if (!saved) {
      messenger.showSnackBar(
        const SnackBar(content: Text("Couldn't unmute. Try again.")),
      );
      return;
    }
    ref.invalidate(mutedMerchantsListProvider);
    ref.invalidate(mutedMerchantIdsProvider);
    // ignore: unawaited_futures
    GeofenceChannel.updateOption(
      userId: userId,
      merchantId: merchantId,
      muted: false,
    ).catchError(
      (Object e) => Log.w('alert-timing', 'unmute update failed', e),
    );
  }

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final muted = ref.watch(mutedMerchantsListProvider);

    return SettingsPage(
      title: 'Store alerts & muted stores',
      children: [
        const GroupCaption(
          'Alert timing adjusts automatically to nearby store density and motion. Android may deliver alerts later.',
        ),
        const SizedBox(height: kGroupGap),
        const SectionHeader('Muted stores'),
        muted.when(
          loading: () => const Padding(
            padding: EdgeInsets.symmetric(vertical: 24),
            child: Center(child: CircularProgressIndicator()),
          ),
          error: (_, _) => const GroupCaption("Couldn't load muted stores."),
          data: (rows) => SettingsGroup(
            children: rows.isEmpty
                ? [SettingsRow(icon: LucideIcons.bellOff, title: 'None muted')]
                : [
                    for (final row in rows)
                      SettingsRow(
                        iconTile: IconTile(
                          LucideIcons.bellOff,
                          color: palette.muted,
                        ),
                        title: (row['name'] as String?) ?? 'Unknown store',
                        trailing: LinkAction(
                          label: 'Unmute',
                          onTap: () => _unmute(row['merchant_id'] as String),
                        ),
                      ),
                  ],
          ),
        ),
        const GroupCaption(
          'No alerts from these. Mute a store from the Stores list.',
        ),
        const SizedBox(height: kGroupGap),
        Material(
          color: Colors.transparent,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(kGroupRadius),
            side: BorderSide(color: palette.border),
          ),
          clipBehavior: Clip.antiAlias,
          child: SettingsRow(
            iconTile: IconTile(
              LucideIcons.slidersHorizontal,
              color: palette.muted,
              background: Colors.transparent,
            ),
            title: 'Kinds of places · set in Advisor',
            subtitle: 'Only kinds turned on there can alert you.',
            chevron: true,
            onTap: () => showProfileSheet(context, const StoreFilterSheet()),
          ),
        ),
      ],
    );
  }
}
