import 'package:material_ui/material_ui.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:geolocator/geolocator.dart';
import 'package:go_router/go_router.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';

import '../../models/insights.dart';
import '../../nearby/geofence_channel.dart';
import '../../nearby/location_service.dart';
import '../../nearby/merchant.dart';
import '../../nearby/merchant_search_provider.dart';
import '../../nearby/nearby_permission_gate.dart';
import '../../offers/offer_providers.dart';
import '../../providers/auth_provider.dart';
import '../../providers/data_providers.dart';
import '../../providers/nearby_providers.dart';
import '../../providers/settings_provider.dart';
import '../../theme/app_theme.dart';
import '../../util/category_icons.dart';
import '../offers/offer_widgets.dart';
import '../reward_ranking_sheet.dart';
import '../../util/logger.dart';
import '../../util/units.dart';

/// Lives inside Advisor → Stores tab. Renders a list of nearby merchants
/// with their best reward card / rate, or a state card explaining why
/// the list is empty.
class NearbyStoresView extends ConsumerStatefulWidget {
  const NearbyStoresView({super.key});

  @override
  ConsumerState<NearbyStoresView> createState() => _NearbyStoresViewState();
}

class _NearbyStoresViewState extends ConsumerState<NearbyStoresView>
    with WidgetsBindingObserver {
  /// Tracks a genuine background trip so we only refresh on a real
  /// background→foreground return, not on transient `inactive⇄resumed`
  /// focus flicker. See [didChangeAppLifecycleState].
  bool _wasBackgrounded = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    // `inactive` fires for *transient* focus loss — a system dialog, the
    // app-switcher peek, or the geolocator plugin attaching to the activity
    // during a one-shot fix — and is immediately followed by `resumed`.
    // Invalidating the nearby providers on every `resumed` turned that
    // flicker into a feedback storm: each invalidation re-ran
    // `nearbyMerchantsProvider`, whose `getCurrentPosition` call flipped the
    // activity focus again, ~30x/sec, so the location fix never completed and
    // the tab never loaded. Only refresh after a REAL background trip
    // (`paused`), which is also when the user may have changed permission in
    // system settings — the case this refresh exists for.
    if (state == AppLifecycleState.paused) {
      _wasBackgrounded = true;
    } else if (state == AppLifecycleState.resumed && _wasBackgrounded) {
      _wasBackgrounded = false;
      ref.invalidate(locationPermissionProvider);
      ref.invalidate(reliabilityGrantsProvider);
      ref.invalidate(hereProvider);
      ref.read(foundStoresProvider.notifier).refresh();
    }
  }

  @override
  Widget build(BuildContext context) {
    final enabled = ref.watch(nearbyEnabledProvider);
    if (!enabled) {
      return const _StateCard(
        icon: LucideIcons.mapPinOff,
        title: 'Nearby stores turned off',
        subtitle: 'Turn it on in Profile to see stores near you.',
      );
    }
    final permAsync = ref.watch(locationPermissionProvider);
    final async = ref.watch(nearbyMerchantsProvider);
    // The merchants provider deliberately returns `const []` until the
    // up-front permission gate finishes - which lands as `hasValue=true,
    // value=[]` and used to render the "No nearby stores found" empty
    // card. We surface the gate state separately so the view can show a
    // loader until both the gate is done AND the provider has produced
    // real (non-synthetic-empty) data.
    final gateDone = ref.watch(permissionGateCompleteProvider);

    // One nudge at a time, most fundamental first: without background
    // location nothing fires at all, so the reliability banner waits its
    // turn instead of stacking a second card.
    final needsBgBanner = permAsync.maybeWhen(
      data: (p) => isAtLeastWhileInUse(p) && !isAlwaysAllowed(p),
      orElse: () => false,
    );
    final hasBackground = permAsync.maybeWhen(
      data: isAlwaysAllowed,
      orElse: () => false,
    );
    // No cards, no alerts to make reliable (and nothing asked yet).
    final hasCards = ref.watch(cardsProvider).value?.isNotEmpty ?? false;
    final needsReliabilityBanner =
        hasCards &&
        hasBackground &&
        ref
            .watch(reliabilityGrantsProvider)
            .maybeWhen(data: (granted) => !granted, orElse: () => false);

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (needsBgBanner) const _BackgroundPermissionBanner(),
        if (needsReliabilityBanner) const _ReliabilityBanner(),
        _buildBody(async, gateDone: gateDone),
      ],
    );
  }

  Widget _buildBody(
    AsyncValue<StoreList<NearbyMerchantWithReward>> async, {
    required bool gateDone,
  }) {
    // Pre-gate the data check: while the permission gate hasn't flipped
    // yet, or while an in-flight refresh is replacing an empty result,
    // show the loader instead of the "no stores found" empty card.
    // Without this, the user lands on the tab during the brief window
    // where `nearbyMerchantsProvider` already settled to `[]` from the
    // pre-gate run and stays on the empty-state card until they pull to
    // refresh.
    final merchants = ref.watch(storesToShowProvider);
    final showLoader =
        !gateDone ||
        (async.isLoading && (merchants == null || merchants.isEmpty));
    final before = async.value?.stores ?? const [];
    if (gateDone && before.isNotEmpty && ref.watch(hereProvider).isRefreshing) {
      // For the moment it takes to read where the phone is now: neither what may
      // be another city's stores nor a spinner, and the page keeps its place.
      return Visibility(
        visible: false,
        maintainState: true,
        maintainAnimation: true,
        maintainSize: true,
        child: _storeList(before),
      );
    }
    if (showLoader) {
      final saved = gateDone ? ref.watch(savedStoresProvider).value : null;
      if (saved != null) return _storeList(saved);
      return const Padding(
        padding: EdgeInsets.symmetric(vertical: 32),
        child: Center(child: CircularProgressIndicator()),
      );
    }
    if (merchants != null) {
      if (merchants.isEmpty && ref.read(cardsProvider).value?.isEmpty == true) {
        return _StateCard(
          icon: LucideIcons.walletCards,
          title: 'Add a card to see stores',
          subtitle:
              'Stores near you are ranked by the cards you own. Add one from '
              'the Cards tab.',
          action: 'Add cards',
          onAction: () => context.push('/add-cards'),
        );
      }
      if (merchants.isEmpty) {
        return const _StateCard(
          icon: LucideIcons.mapPinOff,
          title: 'No nearby stores found',
          subtitle: "We couldn't find stores near you. Check back later.",
        );
      }
      return _storeList(merchants);
    }
    if (async.hasError) {
      final e = async.error!;
      return _StateCard(
        icon: _iconForError(e),
        title: _titleForError(e),
        subtitle: _subtitleForError(e),
        // The list never asks on its own (setup does, with an explanation);
        // here the user asks for it.
        action: switch (e) {
          LocationDenied(:final permanent) =>
            permanent ? 'Open settings' : 'Allow location',
          LocationServiceDisabled() => 'Open settings',
          _ => 'Retry',
        },
        onAction: switch (e) {
          LocationDenied() => _allowLocation,
          LocationServiceDisabled() => () async {
            await Geolocator.openLocationSettings();
            if (mounted) {
              ref.invalidate(locationPermissionProvider);
              ref.read(foundStoresProvider.notifier).refresh();
            }
          },
          _ => _retry,
        },
      );
    }
    return const Padding(
      padding: EdgeInsets.symmetric(vertical: 32),
      child: Center(child: CircularProgressIndicator()),
    );
  }

  Widget _storeList(List<NearbyMerchantWithReward> stores) =>
      Column(children: [for (final m in stores) _StoreRow(merchant: m)]);

  /// Asked for by the user, so past the circuit breaker, like a pull.
  Future<void> _retry() async {
    await ref.read(merchantSearchProvider).resetCircuitBreaker();
    if (mounted) ref.read(foundStoresProvider.notifier).refresh();
  }

  Future<void> _allowLocation() async {
    await NearbyPermissionGate.allowForegroundLocation(context);
    if (!mounted) return;
    ref.invalidate(locationPermissionProvider);
    ref.read(foundStoresProvider.notifier).refresh();
  }

  IconData _iconForError(Object e) {
    if (e is LocationDenied || e is LocationServiceDisabled) {
      return LucideIcons.mapPinOff;
    }
    if (e is PlacesProxyNotConfigured) return LucideIcons.keyRound;
    if (e is MerchantSearchUnavailable) return LucideIcons.cloudOff;
    return LucideIcons.triangleAlert;
  }

  String _titleForError(Object e) {
    if (e is LocationDenied) return 'Allow location';
    if (e is LocationServiceDisabled) return 'Location services off';
    return 'Could not load nearby stores';
  }

  String _subtitleForError(Object e) {
    if (e is LocationDenied) {
      return 'To show stores around you and the best card for each.';
    }
    if (e is LocationServiceDisabled) {
      return 'Turn on location services to see stores near you.';
    }
    return 'Check your connection and try again.';
  }
}

class _BackgroundPermissionBanner extends ConsumerWidget {
  const _BackgroundPermissionBanner();

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    return Container(
      margin: const EdgeInsets.only(bottom: 12),
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      decoration: BoxDecoration(
        color: palette.amberBg,
        borderRadius: BorderRadius.circular(kRadiusS),
        border: Border.all(color: palette.amber.withValues(alpha: 0.3)),
      ),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.center,
        children: [
          Icon(LucideIcons.bell, size: 18, color: palette.amber),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  'Allow location all the time',
                  style: AppText.titleMd().copyWith(fontSize: 13),
                ),
                const SizedBox(height: 2),
                Text(
                  'So you get an alert when you walk into a store, even with the app closed.',
                  style: AppText.bodySm().copyWith(fontSize: 11),
                ),
              ],
            ),
          ),
          const SizedBox(width: 8),
          TextButton(
            onPressed: () async {
              await NearbyPermissionGate.askLocationAlways(context);
              // Refresh status so the banner hides immediately on
              // Android 10's in-app grant path. The Android 11+
              // path goes through Settings, and the parent view's
              // WidgetsBindingObserver re-invalidates on resume —
              // this explicit invalidate covers the in-app dialog
              // case where the app never loses foreground.
              if (context.mounted) {
                ref.invalidate(locationPermissionProvider);
              }
            },
            style: TextButton.styleFrom(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
              minimumSize: Size.zero,
              tapTargetSize: MaterialTapTargetSize.shrinkWrap,
              foregroundColor: AppColors.primary,
            ),
            child: Text(
              'Open',
              style: AppText.titleMd(color: AppColors.primary)
                  .copyWith(fontSize: 12),
            ),
          ),
        ],
      ),
    );
  }
}

/// Detect-and-nudge for the two background-reliability grants (exact alarms
/// + unrestricted battery), mirroring [_BackgroundPermissionBanner]. Shows
/// whenever either grant is missing; pressing "Open" is the opt-in, so no
/// extra explainer modal (same reasoning as the background-location nudge).
class _ReliabilityBanner extends ConsumerWidget {
  const _ReliabilityBanner();

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    return Container(
      margin: const EdgeInsets.only(bottom: 12),
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      decoration: BoxDecoration(
        color: palette.amberBg,
        borderRadius: BorderRadius.circular(kRadiusS),
        border: Border.all(color: palette.amber.withValues(alpha: 0.3)),
      ),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.center,
        children: [
          Icon(LucideIcons.batteryCharging, size: 18, color: palette.amber),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  'Make store alerts reliable',
                  style: AppText.titleMd().copyWith(fontSize: 13),
                ),
                const SizedBox(height: 2),
                Text(
                  '"Alarms & reminders" lets alerts come on time (it sets no '
                  'alarms). "Unrestricted" battery stops Android pausing '
                  'alerts. Neither noticeably affects battery life.',
                  style: AppText.bodySm().copyWith(fontSize: 11),
                ),
              ],
            ),
          ),
          const SizedBox(width: 8),
          TextButton(
            onPressed: () async {
              await NearbyPermissionGate.requestReliability(context);
              // Both paths bounce through Settings, so the parent view's
              // resume hook re-invalidates; this explicit invalidate covers
              // a tap that opened nothing (the grant was already in place).
              if (context.mounted) {
                ref.invalidate(reliabilityGrantsProvider);
              }
            },
            style: TextButton.styleFrom(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
              minimumSize: Size.zero,
              tapTargetSize: MaterialTapTargetSize.shrinkWrap,
              foregroundColor: AppColors.primary,
            ),
            child: Text(
              'Open',
              style: AppText.titleMd(color: AppColors.primary)
                  .copyWith(fontSize: 12),
            ),
          ),
        ],
      ),
    );
  }
}

class _StoreRow extends ConsumerWidget {
  const _StoreRow({required this.merchant});
  final NearbyMerchantWithReward merchant;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    final bestLine = _bestCardLine(merchant);
    final label = merchant.resolvedLabel;
    final isMuted = ref
        .watch(mutedMerchantIdsProvider)
        .maybeWhen(
          data: (ids) => ids.contains(merchant.merchant.id),
          orElse: () => false,
        );

    final offers = ref.watch(offerIndexProvider);
    final offer = offers.isEmpty
        ? null
        : offers.inStoreAt(
            wallet: ref.watch(offerWalletProvider),
            storeName: merchant.name,
            category: merchant.resolvedCategory,
          );
    final iconData = iconForCategory(merchant.category);
    final colors = colorsForCategory(
      merchant.category,
      iconId: merchant.category,
    );

    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Material(
        color: AppColors.card,
        borderRadius: BorderRadius.circular(kRadiusM),
        child: InkWell(
          borderRadius: BorderRadius.circular(kRadiusM),
          onTap: label == null || label.isEmpty
              ? null
              : () => merchant.resolvedCategory != null
                    ? showRewardRankingSheet(
                        context,
                        category: merchant.resolvedCategory!,
                        primary: RewardRankingPrimary.brand,
                        merchantName: merchant.name,
                      )
                    : showRewardRankingSheetForLabel(
                        context,
                        label: label,
                        primary: RewardRankingPrimary.brand,
                        merchantName: merchant.name,
                      ),
          child: Container(
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(kRadiusM),
              border: Border.all(color: palette.border),
            ),
            child: Row(
              children: [
                Container(
                  width: 40,
                  height: 40,
                  alignment: Alignment.center,
                  decoration: BoxDecoration(
                    color: colors.bgColor,
                    shape: BoxShape.circle,
                  ),
                  child: Icon(iconData, size: 18, color: colors.iconColor),
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Expanded(
                            child: Text(
                              merchant.name,
                              style: AppText.titleMd().copyWith(fontSize: 14),
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                            ),
                          ),
                          const SizedBox(width: 8),
                          Text(
                            formatDistanceMi(merchant.distanceMi),
                            style: AppText.monoXs().copyWith(fontSize: 11),
                          ),
                        ],
                      ),
                      const SizedBox(height: 2),
                      Text(
                        bestLine,
                        style: AppText.bodySm(
                          color: AppColors.primary,
                        ).copyWith(fontSize: 12, fontWeight: FontWeight.w600),
                      ),
                      if (offer != null) ...[
                        const SizedBox(height: 3),
                        OfferLine(offer, cardOrder: merchant.cardOrder),
                      ],
                      if (merchant.isTemporarilyClosed) ...[
                        const SizedBox(height: 2),
                        Text(
                          'Temporarily closed',
                          style: AppText.bodySm(
                            color: palette.amber,
                          ).copyWith(fontSize: 11, fontWeight: FontWeight.w600),
                        ),
                      ],
                    ],
                  ),
                ),
                const SizedBox(width: 4),
                IconButton(
                  visualDensity: VisualDensity.compact,
                  iconSize: 18,
                  color: isMuted ? AppColors.primary : AppColors.foreground,
                  icon: Icon(isMuted ? LucideIcons.bellOff : LucideIcons.bell),
                  tooltip: isMuted ? 'Unmute alerts' : 'Mute alerts',
                  onPressed: () => _toggleMute(context, ref, isMuted),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Future<void> _toggleMute(
    BuildContext context,
    WidgetRef ref,
    bool currentlyMuted,
  ) async {
    final messenger = ScaffoldMessenger.of(context);
    final repo = ref.read(dataRepositoryProvider);
    final placeId = merchant.merchant.id;
    final userId = ref.read(sessionProvider).userId;
    if (userId == null) return;
    var saved = false;
    try {
      saved = currentlyMuted
          ? await repo.unmuteMerchant(userId, placeId)
          : await repo.muteMerchant(userId, placeId, merchant.name);
    } catch (e, st) {
      Log.e('nearby', 'mute change failed', e, st);
    }
    if (!saved) {
      messenger.showSnackBar(
        SnackBar(
          content: Text(
            currentlyMuted
                ? "Couldn't unmute. Try again."
                : "Couldn't mute. Try again.",
          ),
        ),
      );
      return;
    }
    ref.invalidate(mutedMerchantIdsProvider);
    // Committed above, so native updates the registered fences in place: no
    // search, fix or re-registration.
    // ignore: unawaited_futures
    GeofenceChannel.updateOption(
      userId: userId,
      merchantId: placeId,
      muted: !currentlyMuted,
    ).catchError((Object e) => Log.w('nearby', 'mute update failed', e));
    messenger.showSnackBar(
      SnackBar(
        content: Text(
          currentlyMuted
              ? 'Alerts on for ${merchant.name}'
              : 'Alerts muted for ${merchant.name}',
        ),
      ),
    );
  }

  String _bestCardLine(NearbyMerchantWithReward m) {
    if (m.bestCardName == null || m.bestCardName!.isEmpty) {
      return m.noCardReason ?? 'No matched card';
    }
    final rate = m.bestRate ?? 0;
    final r = rate % 1 == 0 ? rate.toInt().toString() : rate.toStringAsFixed(1);
    final unit = m.bestCurrency == null || m.bestCurrency == 'USD' ? '%' : 'x';
    final base =
        unratedLine(m.bestCardName!, m.bestRate, m.bestCost) ??
        'Best: ${m.bestCardName} · $r$unit';
    if (m.bestCost == null &&
        m.matchedBrand != null &&
        m.matchedBrand!.isNotEmpty) {
      return '$base · ${m.matchedBrand} bonus';
    }
    return base;
  }
}

class _StateCard extends StatelessWidget {
  const _StateCard({
    required this.icon,
    required this.title,
    required this.subtitle,
    this.action,
    this.onAction,
  });
  final IconData icon;
  final String title;
  final String subtitle;
  final String? action;
  final VoidCallback? onAction;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 32),
      decoration: BoxDecoration(
        color: AppColors.card,
        borderRadius: BorderRadius.circular(kRadiusM),
        border: Border.all(color: palette.border),
      ),
      child: Column(
        children: [
          Container(
            width: 48,
            height: 48,
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: palette.secondary,
              borderRadius: BorderRadius.circular(kRadiusM),
            ),
            child: Icon(icon, size: 24, color: palette.muted),
          ),
          const SizedBox(height: 12),
          Text(title, textAlign: TextAlign.center, style: AppText.titleMd()),
          if (subtitle.isNotEmpty) ...[
            const SizedBox(height: 4),
            Text(
              subtitle,
              textAlign: TextAlign.center,
              style: AppText.bodySm(),
            ),
          ],
          if (action != null) ...[
            const SizedBox(height: 16),
            ElevatedButton(onPressed: onAction, child: Text(action!)),
          ],
        ],
      ),
    );
  }
}
