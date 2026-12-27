import 'package:flutter/foundation.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:geolocator/geolocator.dart';
import 'package:permission_handler/permission_handler.dart';
import '../api/reward_category_mapper.dart';
import '../models/reward_category.dart';
import '../nearby/category_label_resolver.dart';
import '../nearby/geofence_channel.dart';
import '../nearby/google_places_provider.dart';
import '../nearby/geofence_manager.dart';
import '../nearby/location_service.dart';
import '../nearby/merchant.dart';
import '../nearby/merchant_search_provider.dart';
import '../nearby/nearby_permission_gate.dart';
import '../nearby/tile_cache.dart';
import 'auth_provider.dart';
import 'data_providers.dart';
import 'settings_provider.dart';

final merchantSearchProvider = Provider<MerchantSearchProvider>(
  (_) => GooglePlacesProvider(),
);

final tileCacheProvider = Provider<TileCache>((_) => TileCache());

/// Every fix it gets also says where the phone is ([hereProvider]).
final locationServiceProvider = Provider<LocationService>(
  (ref) => LocationService(
    onFix: (fix) {
      if (ref.mounted) ref.read(ownFixProvider.notifier).report(fix);
    },
  ),
);

final geofenceManagerProvider = Provider<GeofenceManager>(
  (ref) => GeofenceManager(
    cache: ref.read(tileCacheProvider),
    search: ref.read(merchantSearchProvider),
    location: ref.read(locationServiceProvider),
    repo: ref.read(dataRepositoryProvider),
  ),
);

/// Device-level per-store mute list (Google place ids) for dwell
/// notifications. Watched by the Nearby Stores rows to render the bell
/// toggle; `ref.invalidate` after a mute/unmute to refresh every row.
final mutedMerchantIdsProvider = FutureProvider.autoDispose<Set<String>>(
  (ref) => ref.read(dataRepositoryProvider).queryMutedMerchantIds(),
);

/// Full muted-store rows (newest-first) for the Muted Stores management
/// screen. Invalidate alongside [mutedMerchantIdsProvider] on unmute.
final mutedMerchantsListProvider =
    FutureProvider.autoDispose<List<Map<String, Object?>>>(
      (ref) => ref.read(dataRepositoryProvider).queryMutedMerchants(),
    );

/// Current Android location permission. Re-fetched on demand (e.g. when the
/// user returns from system settings). Use `ref.invalidate` to refresh.
final locationPermissionProvider = FutureProvider<LocationPermission>(
  (ref) async => Geolocator.checkPermission(),
);

/// Whether the two background-reliability grants are in place: exact alarms
/// (deterministic dwell timers) and ignore-battery-optimizations (keeps OEM
/// battery managers from killing the geofence receivers). Drives the nudge
/// banner in the Stores view; re-fetched on demand like
/// [locationPermissionProvider].
final reliabilityGrantsProvider = FutureProvider<bool>((ref) async {
  final alarm = await Permission.scheduleExactAlarm.status;
  return alarm.isGranted &&
      await GeofenceChannel.isIgnoringBatteryOptimizations();
});

/// The phone settings that decide whether, and how well, a store alert
/// arrives. Shown together on Profile so "why didn't I get an alert?" has one
/// answer, instead of banners scattered across Stores and a sub-page.
/// Physical activity is the one without which alerts still arrive, but also
/// from the car: it tells driving past from walking in.
enum AlertCheck { notifications, location, activity, battery, alarms }

/// True when location permission is granted only at approximate ("reduced")
/// accuracy, which cannot trigger ~100 m store geofences.
final locationReducedAccuracyProvider = FutureProvider<bool>((ref) async {
  try {
    final perm = await Geolocator.checkPermission();
    if (perm != LocationPermission.whileInUse &&
        perm != LocationPermission.always) {
      return false;
    }
    return await Geolocator.getLocationAccuracy() ==
        LocationAccuracyStatus.reduced;
  } catch (_) {
    return false;
  }
});

/// Granted state of each [AlertCheck]. Re-fetched on demand (Profile
/// invalidates it when the app resumes from system settings).
final alertChecksProvider = FutureProvider<Map<AlertCheck, bool>>((ref) async {
  final p = await Perms.read();
  return {
    AlertCheck.notifications: p.notifications,
    // "All the time" + precise: geofence transitions only reach the app with both.
    AlertCheck.location: p.always,
    AlertCheck.activity: p.activity,
    AlertCheck.battery: p.battery,
    AlertCheck.alarms: p.alarms,
  };
});

/// Stores and the place they were found for, with distances from there. No
/// place when there was nothing to look for (no cards, stores off).
typedef StoreList<T> = ({PhonePosition? place, List<T> stores});

/// Whether the phone, now [here], has left the [place] a store list is for: by
/// more than a saved list must reach past the phone to count, plus how far off
/// the new position may be. The one rule for looking again and for what may
/// still be shown, whichever way the app learned of the move.
bool leftPlace(PhonePosition place, PhonePosition? here) =>
    here != null &&
    LocationService.newer(here, place) &&
    distanceMeters(place.lat, place.lng, here.lat, here.lng) >
        TileCache.edgeM + here.accuracyM;

/// How old a last-known position [savedStoresProvider] accepts.
const savedStoresMaxAge = Duration(minutes: 5);

/// The saved stores around where the phone just was, shown in place of the
/// loading circle while [nearbyMerchantsProvider] waits for a new location:
/// 6-10 s indoors (Pixel, 2026-12-22). Reads the cache only, never searches.
/// Null when there is nothing to show.
final savedStoresProvider =
    FutureProvider.autoDispose<List<NearbyMerchantWithReward>?>((ref) async {
      final auth = ref.watch(sessionProvider);
      if (auth.userId == null || !ref.watch(nearbyEnabledProvider)) return null;
      final queryKey = nearbyQueryKey(
        ref.watch(nearbyPlaceTypesProvider),
        ref.watch(nearbyRadiusProvider),
      );
      final cache = ref.watch(tileCacheProvider);
      final location = ref.watch(locationServiceProvider);
      if ((await ref.watch(cardsProvider.future)).isEmpty) return null;
      final recent = await location.recent(savedStoresMaxAge);
      if (recent == null || !ref.mounted) return null;
      final own = ref.watch(ownFixProvider);
      final here = own != null && LocationService.newer(own, recent)
          ? own
          : recent;
      final saved = await cache.read(
        lat: here.lat,
        lng: here.lng,
        queryKey: queryKey,
        allowDegraded: true,
      );
      if (saved == null || saved.merchants.isEmpty || !ref.mounted) return null;
      return _withBestCards(ref, auth.userId!, saved.merchants);
    });

/// No automatic retry while location is off or not allowed: it can't fix
/// itself, and each retry re-reads permission every few seconds behind a
/// spinner. The Stores view shows its "Allow location" card instead.
/// Capped at 2 retries so network/search failures surface promptly with a
/// Retry button instead of spinning through 10 backoff attempts.
Duration? _retryUnlessLocationOff(int count, Object error) =>
    count >= 2 || error is LocationDenied || error is LocationServiceDisabled
    ? null
    : ProviderContainer.defaultRetry(count, error);

/// Foreground discovery: one-shot location → tile cache → Google Places on
/// miss. Kept apart from the ranking ([nearbyMerchantsProvider]): invalidate
/// this one to look again; a new country or card order only ranks again.
///
/// Also looks again once the phone [leftPlace], around the position that says
/// so: while something shows or searches the list, else when it next does.
class FoundStoresNotifier extends AsyncNotifier<StoreList<NearbyMerchant>> {
  /// The pull waiting for its answer. It ends with the first build that answers
  /// it, whether by a search, a saved list or an error; a build that something
  /// newer replaced answers nothing, and the next one takes the pull over.
  Object? _pull;

  /// What this list is for; null while waiting for a new location.
  PhonePosition? _place;

  /// The position that said the phone left, until its stores are found.
  PhonePosition? _movedTo;

  /// The list is a saved one because looking for a new one failed.
  bool refreshFailed = false;

  /// A pull: searches though a list is saved for here. Every saved list stays
  /// until that search succeeded.
  void searchAgain() {
    _pull = Object();
    _movedTo = null;
    ref.invalidateSelf();
  }

  @override
  Future<StoreList<NearbyMerchant>> build() async {
    // This build's own: a later build ends it, so a location that comes after
    // that starts no second paid search.
    final ref = this.ref;
    final pull = _pull;
    refreshFailed = false;
    // One too old to search around only says that the old list doesn't count.
    final moved = _movedTo;
    final age = moved == null ? null : LocationService.fixAge(moved.at);
    final inHand = age != null && age <= LocationService.maxLastKnownAge
        ? moved
        : null;
    _place = inHand;
    ref.listen(hereProvider, (_, next) {
      final place = _place, here = next.value;
      if (place == null || !leftPlace(place, here)) return;
      _movedTo = here;
      ref.invalidateSelf();
    });
    try {
      final list = await _find(ref, inHand, again: pull != null);
      if (ref.mounted) _movedTo = null;
      return list;
    } finally {
      if (ref.mounted && identical(_pull, pull)) _pull = null;
    }
  }

  /// The stores around [inHand], or around a new location without one. With
  /// [again] it searches though a list is saved there.
  Future<StoreList<NearbyMerchant>> _find(
    Ref ref,
    PhonePosition? inHand, {
    required bool again,
  }) async {
    const StoreList<NearbyMerchant> none = (place: null, stores: []);
    // Watch the stable `sessionProvider` (identity-only) rather than the raw
    // `authProvider` — the latter emits a new `AuthState` on every transient
    // `isLoading`/`error` flip (audit §F4), which would re-run this whole
    // location+Places pipeline for no reason.
    final auth = ref.watch(sessionProvider);
    if (auth.userId == null) return none;
    if (!ref.watch(nearbyEnabledProvider)) return none;
    // Block until the up-front permission gate has finished. Without this,
    // the Stores tab's Geolocator request races permission_handler's bulk
    // request inside the gate and silently nullifies the other dialogs.
    if (!ref.watch(permissionGateCompleteProvider)) return none;
    // No cards, nothing to rank, and no location asked for on its behalf: the
    // first-run promise to someone who skipped adding cards is that nothing
    // has been asked yet. The Stores view says to add a card instead.
    if ((await ref.watch(cardsProvider.future)).isEmpty) return none;

    final radiusMi = ref.watch(nearbyRadiusProvider);
    final categoryIds = ref.watch(nearbyPlaceTypesProvider);
    if (kDebugMode) {
      // ignore: avoid_print
      print('[nearby] requesting one-shot location…');
    }
    final cache = ref.read(tileCacheProvider);
    final queryKey = nearbyQueryKey(categoryIds, radiusMi);
    // What to show where a search failed: any saved stores within the radius,
    // with their distances from here.
    Future<List<NearbyMerchant>?> savedAround(double lat, double lng) async =>
        (await cache.readFallback(
          lat: lat,
          lng: lng,
          queryKey: queryKey,
          maxDistanceM: radiusMi * 1609.34,
        ))?.merchants;

    final PhonePosition fix;
    if (inHand != null) {
      fix = inHand;
    } else {
      try {
        final (:lat, :lng, :accuracyM) = await ref
            .read(locationServiceProvider)
            .getOneShot();
        // Asked for just now: no position from before it can say otherwise.
        fix = (lat: lat, lng: lng, accuracyM: accuracyM, at: DateTime.now());
      } catch (e) {
        if (e is LocationDenied ||
            e is LocationServiceDisabled ||
            ref.read(ownFixProvider) == null) {
          rethrow;
        }
        // No new position: the list stays unless Android knows of a move.
        final here = (await ref.refresh(hereProvider.future))!;
        if (ref.mounted) _place = here;
        final saved = await savedAround(here.lat, here.lng);
        if (saved == null) rethrow;
        if (ref.mounted) refreshFailed = true;
        return (place: here, stores: saved);
      }
      if (ref.mounted) _place = fix;
    }
    if (kDebugMode) {
      // ignore: avoid_print
      print('[nearby] got fix lat=${fix.lat}, lng=${fix.lng}');
    }

    final cached = await cache.read(
      lat: fix.lat,
      lng: fix.lng,
      queryKey: queryKey,
      allowDegraded: true,
    );
    var raw = cached?.merchants ?? const <NearbyMerchant>[];
    if (cached == null || again) {
      if (kDebugMode) {
        // ignore: avoid_print
        print('[nearby] cache miss, calling Google Places…');
      }
      final search = ref.read(merchantSearchProvider);
      final NearbySearchResult result;
      try {
        result = await search.nearbyCovered(
          lat: fix.lat,
          lng: fix.lng,
          radiusMi: radiusMi,
          categoryIds: categoryIds,
        );
      } catch (_) {
        final saved = cached?.merchants ?? await savedAround(fix.lat, fix.lng);
        if (saved == null) rethrow;
        if (ref.mounted) refreshFailed = true;
        return (place: fix, stores: saved);
      }
      raw = result.merchants;
      if (kDebugMode) {
        // ignore: avoid_print
        print('[nearby] Google Places returned ${raw.length} merchants');
      }
      // A partial reply must not take the place of a complete list.
      if (cached == null || !result.partial) {
        await cache.write(
          userId: auth.userId!,
          lat: fix.lat,
          lng: fix.lng,
          result: result,
          queryKey: queryKey,
        );
      }
    } else if (kDebugMode) {
      // ignore: avoid_print
      print('[nearby] cache hit (${raw.length} merchants)');
    }
    return (place: fix, stores: raw);
  }
}

final foundStoresProvider =
    AsyncNotifierProvider<FoundStoresNotifier, StoreList<NearbyMerchant>>(
      FoundStoresNotifier.new,
      retry: _retryUnlessLocationOff,
    );

/// The stores found, each with the user's best card per resolved category. The
/// search has done its own retries.
final nearbyMerchantsProvider =
    FutureProvider<StoreList<NearbyMerchantWithReward>>((ref) async {
      final auth = ref.watch(sessionProvider);
      final (:place, :stores) = await ref.watch(foundStoresProvider.future);
      return (
        place: place,
        stores: stores.isEmpty
            ? const <NearbyMerchantWithReward>[]
            : await _withBestCards(ref, auth.userId!, stores),
      );
    }, retry: (_, _) => null);

/// The stores to show, null when there are none to show: nothing is saved for
/// here, or the list is another place's, kept until the new one is there. An
/// error still carries the value from before it: that other place's stores, or
/// on a launch the empty list from before the permission gate, which is not
/// "no stores found".
final storesToShowProvider = Provider<List<NearbyMerchantWithReward>?>((ref) {
  final list = ref.watch(nearbyMerchantsProvider);
  if (list.hasError || !list.hasValue) return null;
  final (:place, :stores) = list.requireValue;
  final left = place != null && leftPlace(place, ref.watch(hereProvider).value);
  return left ? null : stores;
});

/// [stores] closest first, each with the user's best card there.
Future<List<NearbyMerchantWithReward>> _withBestCards(
  Ref ref,
  String userId,
  List<NearbyMerchant> stores,
) async {
  final repo = ref.read(dataRepositoryProvider);
  final brandResolver = repo.loadBrandResolver();
  final prefOrder = await ref.watch(cardPreferenceOrderProvider.future);
  // Rank with FX fees, the same answer the Advisor gives.
  final currentCountry = await ref.watch(currentCountryProvider.future);
  final lookup = await repo.queryBestCardByCategory(
    userId,
    cardPreferenceOrder: prefOrder,
    currentCountry: currentCountry,
  );
  final catchAll = await repo.queryBestCatchAllCard(
    userId,
    cardPreferenceOrder: prefOrder,
    currentCountry: currentCountry,
  );

  final sorted = [...stores]
    ..sort((a, b) => a.distanceMi.compareTo(b.distanceMi));
  return sorted.map((m) {
    final label = CategoryLabelResolver.labelFor(
      categoryId: m.placeType,
      categoryName: m.category,
    );
    // The merchant name resolves to a canonical `brand_id` through the SAME
    // BrandResolver the ranking sheet and the geofence notification use, so the
    // badge, sheet and notification agree — e.g. "Costco Gasoline" resolves to
    // `costco-gas` (5%), not the warehouse `costco` (2%).
    final brandId = brandResolver.resolve(m.name);
    // Authoritative: the curated place-type → category map (categories.json
    // googlePlaceTypes). Fall back to the label/name heuristics for any
    // primaryType not yet curated, so uncurated types behave as before. A
    // known brand's own category wins (`storeCategory`): Google types many
    // Walmart Supercenters as supermarkets, but Walmart is not grocery.
    final category = storeCategory(
      categoryForPlaceType(m.placeType) ??
          (label == null ? RewardCategory.other : classifyLooseLabel(label)),
      brandId,
    );
    // Brand match wins over category. "Whole Foods Market" (Google Places) →
    // `whole-foods-market` lights up Prime Visa even though the place type
    // only says "Grocery."
    final brandHit = brandId == null ? null : lookup.byBrand[brandId];
    // No card this store takes earns rewards: name no other card instead.
    final noCardReason = lookup.noCardByBrand[brandId];
    final categoryBest =
        lookup.byCategory[category] ??
        (category.isTravelSubcategory
            ? lookup.byCategory[RewardCategory.travel]
            : null);
    final String? bestName;
    final double? bestRate;
    final String? bestCurrency;
    final double? bestCost;
    if (brandHit != null) {
      bestName = brandHit.name;
      bestRate = brandHit.rate;
      bestCurrency = brandHit.currency;
      bestCost = brandHit.cost;
    } else if (categoryBest != null && noCardReason == null) {
      bestName = categoryBest.name;
      bestRate = categoryBest.rate;
      bestCurrency = categoryBest.currency;
      bestCost = categoryBest.cost;
    } else if (catchAll != null && noCardReason == null) {
      bestName = catchAll.name;
      bestRate = catchAll.rate;
      bestCurrency = catchAll.currency;
      bestCost = catchAll.cost;
    } else {
      bestName = null;
      bestRate = null;
      bestCurrency = null;
      bestCost = null;
    }
    return NearbyMerchantWithReward(
      merchant: m,
      bestCardName: bestName,
      bestRate: bestRate,
      bestCurrency: bestCurrency,
      bestCost: bestCost,
      noCardReason: noCardReason,
      resolvedLabel: label,
      resolvedCategory: category,
      matchedBrand: brandHit?.brand,
    );
  }).toList();
}
