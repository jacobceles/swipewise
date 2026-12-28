import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../nearby/geofence_channel.dart';
import '../offers/offer_models.dart';
import '../offers/offer_providers.dart';
import 'auth_provider.dart';
import 'bank_sync_provider.dart';
import 'data_providers.dart';
import 'entitlement_provider.dart';
import 'nearby_providers.dart';
import 'popular_banks_cache_provider.dart';
import 'settings_provider.dart';

/// Side effects the running app owns. Each is a `Provider<void>` the root
/// widget watches to keep alive; the work happens in `ref.listen` callbacks,
/// so it runs on the relevant input transitions only — never because a widget
/// rebuilt.

/// The signed-in user's id while they have Pro, else null. Only changes on a
/// user switch or a Pro flip, so listeners fire on exactly those transitions.
final _proUserIdProvider = Provider<String?>((ref) {
  if (!ref.watch(proEntitlementProvider)) return null;
  return ref.watch(authProvider.select((s) => s.userId));
});

/// Primes the popular-banks logo cache so the Add Bank picker renders logos
/// the first time it opens: once each time a Pro user becomes current (cold
/// start, re-login, upgrade), and after each successful sync to pick up
/// aggregator-side rebrands. Pro only: a non-Pro user cannot open the picker.
final popularBanksAutoRefreshProvider = Provider<void>((ref) {
  void refresh() =>
      unawaited(ref.read(popularBanksCacheProvider.notifier).refresh());

  ref.listen<String?>(_proUserIdProvider, (prev, next) {
    if (next != null && next != prev) refresh();
  }, fireImmediately: true);
  ref.listen<AsyncValue<BankSyncState>>(bankSyncProvider, (prev, next) {
    if (bankSyncJustSucceeded(prev, next) && ref.read(proEntitlementProvider)) {
      refresh();
    }
  });
});

/// Inputs that should trigger a geofence re-register.
typedef NearbyBootstrapInputs = ({
  String? userId,
  bool enabled,
  int radius,
  List<String> cardOrder,
  Set<String> placeTypeIds,
  bool hasCards,
  String? offers,
});

final nearbyBootstrapInputsProvider = Provider<NearbyBootstrapInputs>((ref) {
  final auth = ref.watch(authProvider);
  return (
    // The first card turns fences on (and the last one removed turns them
    // off): GeofenceManager registers nothing for an empty wallet.
    hasCards: ref.watch(cardsProvider).value?.isNotEmpty ?? false,
    userId: auth.userId,
    enabled: ref.watch(nearbyEnabledProvider),
    radius: ref.watch(nearbyRadiusProvider),
    cardOrder: ref.watch(cardPreferenceOrderProvider).value ?? const [],
    placeTypeIds: ref.watch(nearbyPlaceTypesProvider),
    offers: ref.watch(_alertOffersProvider),
  );
});

/// The offers an alert may name, one [OfferWithCards.alertKey] a line; null
/// until they are read. A sync, "Mark as used" or a disconnect changes it.
final _alertOffersProvider = Provider<String?>(
  (ref) => ref
      .watch(offersProvider)
      .value
      ?.where((o) => o.offer.worksInStore && o.usable.isNotEmpty)
      .map((o) => o.alertKey)
      .join('\n'),
);

String _signature(NearbyBootstrapInputs i) =>
    '${i.userId}|${i.enabled}|${i.radius}|${i.cardOrder.join(',')}|${i.placeTypeIds.join(',')}|${i.hasCards}|${i.offers ?? ''}';

/// Re-registers native geofences when auth or nearby settings change, and
/// after a successful sync (so dwell notifications use the fresh best card
/// per merchant).
///
/// The signature dedupe stops re-firing on every disk-load recompute during
/// boot (the record holds collections, so it never compares equal). Gated on
/// [permissionGateCompleteProvider] so the manager's location read doesn't
/// race the up-front permission gate on first launch. Both triggers share one
/// debounce: on sync end they fire within ms of each other, and without it we
/// double-fetch Places and double-write the native channel.
final geofenceBootstrapProvider = Provider<void>((ref) {
  Timer? debounce;
  String? lastSig;
  (String, String)? sentOffers;
  ref.onDispose(() => debounce?.cancel());

  void schedule(NearbyBootstrapInputs inputs, String trigger) {
    debounce?.cancel();
    debounce = Timer(const Duration(milliseconds: 750), () {
      ref
          .read(geofenceManagerProvider)
          .ensureRegistered(
            userId: inputs.userId!,
            enabled: inputs.enabled,
            radiusMi: inputs.radius,
            cardPreferenceOrder: inputs.cardOrder,
            categoryIds: inputs.placeTypeIds,
            trigger: trigger,
          );
    });
  }

  void onInputs() {
    final inputs = ref.read(nearbyBootstrapInputsProvider);
    // At once and by itself: registering needs a place and may need a search,
    // and an alert must not name an offer that was used meanwhile.
    if ((inputs.userId, inputs.offers) case (final user?, final offers?)
        when (user, offers) != sentOffers) {
      sentOffers = (user, offers);
      unawaited(
        GeofenceChannel.currentOffers(
          userId: user,
          keys: [
            for (final k in offers.split('\n'))
              if (k.isNotEmpty) k,
          ],
        ),
      );
    }
    if (!ref.read(permissionGateCompleteProvider) || inputs.userId == null) {
      return;
    }
    final sig = _signature(inputs);
    if (sig == lastSig) return;
    lastSig = sig;
    schedule(inputs, 'app');
  }

  ref.listen(nearbyBootstrapInputsProvider, (_, _) => onInputs());
  ref.listen(permissionGateCompleteProvider, (_, _) => onInputs());
  onInputs();

  ref.listen<AsyncValue<BankSyncState>>(bankSyncProvider, (prev, next) {
    if (!bankSyncJustSucceeded(prev, next)) return;
    final fresh = ref.read(nearbyBootstrapInputsProvider);
    if (fresh.userId == null || !fresh.enabled) return;
    schedule(fresh, 'sync');
  });
});
