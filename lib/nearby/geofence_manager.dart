import 'dart:math' as math;

import 'package:flutter/foundation.dart' show visibleForTesting;
import 'package:flutter/services.dart';

import '../api/brand_resolver.dart';
import '../api/data_repository.dart';
import '../api/reward_category_mapper.dart';
import '../api/settings_repository.dart';
import '../api/travel.dart';
import '../api/types.dart';
import '../models/card.dart';
import '../models/insights.dart';
import '../models/reward_category.dart';
import '../offers/offer_advice.dart';
import '../offers/offer_repository.dart';
import '../util/logger.dart';
import 'category_label_resolver.dart';
import 'diagnostics_state.dart';
import 'geofence_channel.dart';
import 'google_places_provider.dart'
    show PlacesNetworkTransient, PlacesUpstreamError;
import 'location_service.dart';
import 'merchant.dart';
import 'merchant_search_provider.dart';
import 'tile_cache.dart';

class GeofenceManager {
  GeofenceManager({
    required this.cache,
    required this.search,
    required this.location,
    required this.repo,
    OfferRepository? offers,
  }) : offers = offers ?? OfferRepository();

  final TileCache cache;
  final MerchantSearchProvider search;
  final LocationService location;
  final DataRepository repo;
  final OfferRepository offers;

  static const int merchantCap = 50;
  static const int defaultMerchantRadiusM = 100;
  static const int fallbackDwellSeconds = 10;
  // The boundary is the searched area's real coverage (see _buildBoundary),
  // 42–71 m in Manhattan; below this a GPS wobble alone would trip it.
  static const int boundaryMinM = 150;
  static const int boundaryMaxM = 10000;
  // If two merchants are within this distance, we treat them as the same
  // physical zone (mall food court, strip mall) and only register the
  // closer one - same OS dwell would fire on both otherwise, leading to
  // double notifications.
  static const int dedupRadiusM = 50;

  /// How far a big-box store's floor reaches past its Google pin. Its fence
  /// grows by this much (so standing deep inside still counts as entering),
  /// and the native dwell check measures to the store's edge rather than its
  /// pin. About physical size, not priority: every store kind is fenced alike.
  static const int bigBoxFootprintM = 80;

  /// In a dense cluster an 80 m footprint swallows the storefronts around the
  /// big-box store, so it is capped here.
  static const int denseBigBoxFootprintM = 25;

  /// Place types that are big by themselves. Not `home_improvement_store`: Google
  /// gives it to chimney sweeps and contractors too (one 33 m away led a list ahead
  /// of the restaurant 8 m away, 2026-12-21); Home Depot, Lowe's and Menards get
  /// their footprint from [bigBoxBrandIds].
  static const Set<String> bigBoxPlaceTypes = {
    'department_store',
    'warehouse_store',
    'hypermarket',
    'shopping_mall',
  };

  /// Big-format chains whose Google type may not say so (a Walmart Supercenter
  /// is often a `supermarket`, a Target a `discount_store`). Size is physical: a
  /// reward category is not, as "department stores" also holds dollar stores,
  /// beauty and phone shops, and a dollar store 72 m away once led a strip
  /// plaza's list ahead of the store the user was in (2026-12-19).
  static const Set<String> bigBoxBrandIds = {
    'walmart',
    'target',
    'costco',
    'sams-club',
    'bjs-wholesale-club',
    'home-depot',
    'lowes',
    'menards',
    'ikea',
    'meijer',
    'kohls',
    'macys',
  };

  /// A big-format brand's main sales floor. Its pad-site counters keep a plain
  /// fence: "Walmart Fuel Station" or "Walmart Pharmacy" resolve to the brand too.
  static const Set<String?> bigBoxFloorPlaceTypes = {
    null,
    'store',
    'department_store',
    'discount_store',
    'supermarket',
    'grocery_store',
    'discount_supermarket',
    'hypermarket',
    'warehouse_store',
    'wholesaler',
    'home_improvement_store',
    'hardware_store',
    'home_goods_store',
    'furniture_store',
    'clothing_store',
  };

  /// Reward categories whose visits use the "Big-box" wait. Not size: see
  /// [bigBoxBrandIds].
  static const Set<RewardCategory> bigBoxCategories = {
    RewardCategory.departmentStores,
    RewardCategory.wholesale,
    RewardCategory.homeImprovement,
  };

  /// Display labels (CategoryLabelResolver) whose wait is the "Big-box" kind
  /// of visit in settings. Nothing produces a "Big-box" label itself, so
  /// before this mapping that setting changed nothing.
  static const Set<String> bigBoxLabels = {'Department Stores', 'Wholesale'};

  // Native GeofencePlugin.registerSet raises this PlatformException code when
  // Google Play services is missing/disabled — geofences can never register,
  // so it is logged as degraded rather than as a generic register failure.
  static const String _kGmsUnavailable = 'GMS_UNAVAILABLE';

  /// Idempotent. On app open this fetches a location fix, refreshes the merchant
  /// tile cache if needed, computes the user's best card per merchant, and hands
  /// the closest N to native to register as ENTER/EXIT geofences (the dwell
  /// wait is an app-side timer armed on ENTER, not an OS DWELL).
  /// Returns true when the registration completed (including the legitimate
  /// "nothing nearby / disabled" cases), false when it failed and should be
  /// retried — the background [ReregisterWorker] leaves it owed to the native
  /// 5/15/60 min backoff.
  ///
  /// [savedOnly] never searches: where the saved stores don't cover the place
  /// it changes nothing and returns false. [at] is where the phone was just
  /// measured, instead of a new fix.
  ///
  /// Calls in one isolate run one at a time: two interleaved `registerSet`s
  /// can leave the fences from one run and the metadata from the other
  /// (`no_meta`). The background worker's own isolate is serialised natively
  /// (`ReregisterScheduler`, KEEP).
  Future<bool> ensureRegistered({
    required String userId,
    required bool enabled,
    required int radiusMi,
    List<String> cardPreferenceOrder = const [],
    Set<String>? categoryIds,
    String trigger = 'app',
    bool savedOnly = false,
    ({double lat, double lng})? at,
  }) {
    final previous = _inFlight;
    final run = () async {
      if (previous != null) await previous.catchError((_) => false);
      return _ensureRegistered(
        userId: userId,
        enabled: enabled,
        radiusMi: radiusMi,
        cardPreferenceOrder: cardPreferenceOrder,
        categoryIds: categoryIds,
        trigger: trigger,
        savedOnly: savedOnly,
        at: at,
      );
    }();
    _inFlight = run;
    run.whenComplete(() {
      if (identical(_inFlight, run)) _inFlight = null;
    }).ignore();
    return run;
  }

  Future<bool>? _inFlight;

  /// Whether the last run asked for a search, which costs money even when it
  /// fails.
  bool get searched => _searched;
  bool _searched = false;

  @visibleForTesting
  static String discoveryFailureClass(Object error) => switch (error) {
    PlacesNetworkTransient() => 'network_transient',
    MerchantSearchUnavailable() => 'cooldown',
    PlacesProxyNotConfigured() => 'missing_config',
    PlacesUpstreamError() => 'upstream',
    _ => 'unknown',
  };

  /// A WARN line (survives release builds) that is also sent to native
  /// `SW.walkin` logcat, which only debug builds write (and keep in
  /// `walkin-debug.log`).
  /// Diagnostics reports carry the registration outcome, not these lines.
  Future<void> _trace(String message) async {
    Log.w('geofence', message);
    await GeofenceChannel.walkinLog('geofence: $message');
  }

  Future<bool> _ensureRegistered({
    required String userId,
    required bool enabled,
    required int radiusMi,
    required List<String> cardPreferenceOrder,
    required Set<String>? categoryIds,
    required String trigger,
    required bool savedOnly,
    required ({double lat, double lng})? at,
  }) async {
    _searched = false;
    // Capture before any slow search/ranking work. Logout advances the native
    // epoch, so even a same-account re-login cannot accept this run's old advice.
    final accountEpoch = await GeofenceChannel.accountEpoch();
    // A background run after an upgrade, before the UI has mirrored the user.
    await GeofenceChannel.seedUserIfUnset(
      userId: userId,
      accountEpoch: accountEpoch,
    );
    final recoveryGeneration = await GeofenceChannel.recoveryGeneration();
    if (!enabled) {
      await GeofenceChannel.unregisterAll(
        userId: userId,
        accountEpoch: accountEpoch,
      );
      await _trace('trigger=$trigger disabled -> unregistered all');
      return true;
    }
    // An empty wallet gets no fences: an alert would have no card to name
    // ("Open SwipeWise to see the best card here", then nothing useful). And
    // no location is asked for on its behalf: the check runs before
    // getOneShot.
    final cards = await repo.queryAllCards(userId);
    if (cards.isEmpty) {
      await GeofenceChannel.unregisterAll(
        userId: userId,
        accountEpoch: accountEpoch,
      );
      await _trace('trigger=$trigger no cards -> unregistered all');
      return true;
    }
    // Where the merchants came from; null until a cache read has run.
    String? source;
    var located = false;
    try {
      final here = at == null
          ? await location.getOneShot(sharp: true)
          : (lat: at.lat, lng: at.lng, accuracyM: 0.0);
      located = true;
      // A rough fix must not move the fences to a place the phone may never
      // have been (2026-12-23). Unless it shows the phone left their area,
      // register that same area again: same fences, today's cards, and after a
      // reboot no gap. Whichever area it is, a search with a better fix is owed.
      final rough = here.accuracyM > LocationService.maxSearchAccuracyM;
      final held = rough ? await GeofenceChannel.registeredBoundary() : null;
      final keep =
          held != null &&
          _haversineMeters(held.lat, held.lng, here.lat, here.lng) -
                  here.accuracyM <=
              held.radiusM;
      final fix = keep
          ? (lat: held.lat, lng: held.lng)
          : (lat: here.lat, lng: here.lng);
      if (rough) {
        await _trace('rough fix -> ${keep ? 'same area' : 'new area'}');
      }
      final queryKey = nearbyQueryKey(categoryIds, radiusMi);
      var area = await cache.read(
        lat: fix.lat,
        lng: fix.lng,
        queryKey: queryKey,
        allowDegraded: true,
      );
      source = 'cache';
      Object? searchError;
      if (area == null && savedOnly) {
        await _trace('trigger=$trigger not in the saved list');
        return false;
      }
      if (area == null) {
        source = 'search';
        _searched = true;
        try {
          area = await search.nearbyCovered(
            lat: fix.lat,
            lng: fix.lng,
            radiusMi: radiusMi,
            categoryIds: categoryIds,
          );
          area = await cache.write(
            userId: userId,
            lat: fix.lat,
            lng: fix.lng,
            result: area,
            queryKey: queryKey,
          );
        } catch (e) {
          await _trace('discovery_failure=${discoveryFailureClass(e)}');
          final fallback = await cache.readFallback(
            lat: fix.lat,
            lng: fix.lng,
            queryKey: queryKey,
          );
          if (fallback == null) {
            source = 'search_failed';
            rethrow;
          }
          area = fallback;
          source = 'stale_cache';
          searchError = e;
        }
      }
      var merchants = area.merchants;
      if (merchants.isEmpty && area.partial) {
        // Don't wipe the last-good geofence set (including the boundary
        // tripwire) on an empty result. An empty return can be a transient
        // Google miss or a partial-batch failure, not a real "nothing here" —
        // wiping would leave you with no geofences AND no boundary to trigger
        // the next re-registration. Keeping the previous set is harmless (you
        // aren't near those old merchants, so they won't fire) and the next
        // successful register replaces the whole set atomically. Only an
        // explicit `enabled == false` unregisters.
        await _trace(
          'trigger=$trigger source=$source found nothing -> kept last fences',
        );
        await _observeHealth(
          source,
          keptLastFences: true,
          trigger: trigger,
          outcome: DiagnosticsRegistrationOutcome.partial,
        );
        await GeofenceChannel.requestRefresh(
          userId: userId,
          accountEpoch: accountEpoch,
          recoveryGeneration: recoveryGeneration,
        );
        return true; // Explicitly scheduled recovery, not healthy coverage.
      }
      // Keep muted stores in the option list (marked `muted: true`) so
      // StoreResolver still resolves to the muted store when the user is
      // standing at it, and DwellCheckReceiver suppresses at post time
      // instead of alerting for an unmuted neighbour.
      final optionRevision = await GeofenceChannel.optionRevision();
      final mutedIds = await repo.queryMutedMerchantIds();
      // The last pick from a "one of these" list goes first natively.
      final picks = await repo.queryStorePicks();
      // No card advice at an ATM. Search no longer asks for them, but the
      // tile cache keeps older results for 7 days.
      merchants = merchants.where((m) => m.walkinEligible).toList();
      final clusters = _clusterMerchants(merchants, _haversineMeters);
      final merchantCapped = clusters.length > merchantCap;
      final cappedClusters = merchantCapped
          ? clusters.sublist(0, merchantCap)
          : clusters;
      // Rank with FX fees, as the Advisor does. The search point decides; an
      // unknown country reads as the wallet's own.
      final currentCountry = await countryForCoordinate(fix.lat, fix.lng);
      final lookup = await repo.queryBestCardByCategory(
        userId,
        cardPreferenceOrder: cardPreferenceOrder,
        currentCountry: currentCountry,
      );
      final catchAll = await repo.queryBestCatchAllCard(
        userId,
        cardPreferenceOrder: cardPreferenceOrder,
        currentCountry: currentCountry,
      );
      final brandResolver = repo.loadBrandResolver();
      final payload = _buildPayload(
        cappedClusters,
        lookup,
        catchAll,
        brandResolver,
        mutedIds: mutedIds,
        picks: picks,
        // Bank offers work in the US only, so an unknown country gets none.
        offers: currentCountry == 'US'
            ? OfferIndex(await offers.offers(userId))
            : OfferIndex.empty,
        wallet: {for (final c in cards) c.cardId: c},
        merchantContext: resolveArrivalContext(
          merchants: merchants,
          evidence: area.arrivalContext,
          queryKey: queryKey,
          now: DateTime.now(),
        ),
      );
      final bLat = _boundaryCoord(fix.lat);
      final bLng = _boundaryCoord(fix.lng);
      final coveredAtBoundary = TileCache.coverageLeftM(
        centerLat: area.centerLat,
        centerLng: area.centerLng,
        coveredM: area.coveredM,
        lat: bLat,
        lng: bLng,
      );
      // Computed once: the boundary and both diagnostics describe this area.
      final effectiveCoverageM = _coverageM(
        centerLat: fix.lat,
        centerLng: fix.lng,
        coveredM: coveredAtBoundary,
        capped: merchantCapped ? cappedClusters : null,
      );
      final boundary = _buildBoundary(
        centerLat: fix.lat,
        centerLng: fix.lng,
        coverageM: effectiveCoverageM,
      );
      // Only a partial or failed search, or one around a rough fix, is worth
      // repeating. Small coverage
      // is the real density of the area: the boundary EXIT re-registers when
      // the user leaves it, and searching again in place found the same 20
      // stores every 5 min.
      final needsRefresh = area.partial || searchError != null || rough;
      final count = await GeofenceChannel.registerSet(
        userId: userId,
        accountEpoch: accountEpoch,
        zones: payload,
        boundary: boundary,
        recoveryGeneration: recoveryGeneration,
        needsRefresh: needsRefresh,
        optionRevision: optionRevision,
      );
      // One line that says where fences came from and how they sit, for
      // diagnosing walk-ins after the fact.
      await _trace(
        'registered $count fences trigger=$trigger source=$source '
        'merchants=${merchants.length} clusters=${clusters.length} '
        'covered=${area.coveredM.round()}m '
        'overlapping=${_overlappingPairs(cappedClusters)} '
        'boundary=${boundary['radius_m']}m needs_refresh=$needsRefresh',
      );
      await _observeHealth(
        source,
        count: count,
        countMeaningful: merchants.isNotEmpty,
        trigger: trigger,
        outcome: needsRefresh
            ? DiagnosticsRegistrationOutcome.partial
            : source == 'cache'
            ? DiagnosticsRegistrationOutcome.okCache
            : DiagnosticsRegistrationOutcome.okSearch,
        // A partial or failed search vouches for no coverage.
        coverage: needsRefresh || area.coveredM <= 0
            ? null
            : DiagnosticsCoverage.of(effectiveCoverageM),
        refinement: source == 'search' && area.refinementRequests != null
            ? DiagnosticsRefinement.of(area.refinementRequests!)
            : null,
        limiter: DiagnosticsCoverageLimiter.of(
          partial: needsRefresh,
          // The cap only limits when the kept groups end inside the search.
          merchantCapped:
              merchantCapped && effectiveCoverageM < coveredAtBoundary,
          placesCapped: area.capLimited,
        ),
        fences: DiagnosticsFenceCount.of(count),
      );
      return true; // Failures are retried; degraded coverage has its own deadline.
    } catch (e, st) {
      if (e is PlatformException && e.code == 'STALE_ACCOUNT') return true;
      if (e is LocationDenied) {
        // Not a failure to retry: nothing can be fenced until the user allows
        // location (in setup, or from Stores / Profile).
        await _trace('trigger=$trigger no location permission -> skipped');
        return true;
      }
      if (e is LocationServiceDisabled) {
        // The user switched location off: a setting, not a fault. Retry
        // later in case they switch it back on, but don't report it.
        await _trace('trigger=$trigger location services off -> retry later');
        return false;
      }
      if (e is PlatformException && e.code == _kGmsUnavailable) {
        // Play services missing/disabled: not a transient register failure —
        // the GeofencingClient can never register. Report it as unavailable
        // and let the worker retry in case Play services is later
        // updated/re-enabled.
        Log.e(
          'geofence',
          'Google Play services unavailable; geofencing degraded',
          e,
          st,
        );
        await _observeHealth(
          source,
          trigger: trigger,
          outcome: DiagnosticsRegistrationOutcome.failedGms,
        );
        await _trace('trigger=$trigger FAILED: Play services unavailable');
        return false;
      }
      Log.e('geofence', 'ensureRegistered failed', e, st);
      await GeofenceChannel.walkinLog(
        'geofence: trigger=$trigger FAILED: ${e.runtimeType}: $e',
      );
      // This failure leaves the last-good fence set in place.
      await _observeHealth(
        source,
        trigger: trigger,
        outcome: !located
            ? DiagnosticsRegistrationOutcome.failedLocation
            : source == 'search_failed'
            ? DiagnosticsRegistrationOutcome.failedPlaces
            : DiagnosticsRegistrationOutcome.failedOther,
      );
      return false;
    }
  }

  /// Hands arrival health to the native diagnostics recorder, which alone
  /// decides (by the user's consent) whether to keep it. [source] is where
  /// merchants came from (null before discovery ran). With no [count] and no
  /// [keptLastFences] the registration failed. [trigger], [outcome],
  /// [coverage] and how the fix was found go only on alert reports, as
  /// buckets. Best-effort: telemetry must never affect registration, and
  /// native may be absent (tests, isolates).
  Future<void> _observeHealth(
    String? source, {
    int? count,
    bool countMeaningful = true,
    bool keptLastFences = false,
    required String trigger,
    required DiagnosticsRegistrationOutcome outcome,
    DiagnosticsCoverage? coverage,
    DiagnosticsRefinement? refinement,
    DiagnosticsCoverageLimiter? limiter,
    DiagnosticsFenceCount? fences,
  }) async {
    try {
      if (keptLastFences) {
        count = await GeofenceChannel.getRegisteredCount();
        countMeaningful = false;
      }
      final DiagnosticsRegistration registration;
      if (count == null) {
        registration = DiagnosticsRegistration.unavailable;
      } else if (count > 0) {
        registration = await _registrationWithFences();
      } else {
        registration = countMeaningful
            ? DiagnosticsRegistration.unavailable
            : DiagnosticsRegistration.unknown;
      }
      final (discovery, cacheState) = switch (source) {
        'search' => (DiagnosticsDiscovery.available, DiagnosticsCache.miss),
        'cache' => (DiagnosticsDiscovery.cacheOnly, DiagnosticsCache.hit),
        'stale_cache' => (
          DiagnosticsDiscovery.unavailable,
          DiagnosticsCache.expired,
        ),
        'search_failed' => (
          DiagnosticsDiscovery.unavailable,
          DiagnosticsCache.miss,
        ),
        _ => (DiagnosticsDiscovery.unknown, DiagnosticsCache.unknown),
      };
      await GeofenceChannel.diagnosticsObserveHealth(
        discovery: discovery,
        registration: registration,
        cache: cacheState,
        incomplete: keptLastFences,
        trigger: trigger,
        outcome: outcome,
        coverage: coverage,
        fix: location.lastFix,
        refinement: refinement,
        limiter: limiter,
        fences: fences,
      );
    } catch (e) {
      Log.w('geofence', 'health observe failed (non-fatal): ${e.runtimeType}');
    }
  }

  /// Fences are in place; without "always" location they can't fire in the
  /// background, so that is only partial coverage.
  Future<DiagnosticsRegistration> _registrationWithFences() async {
    try {
      return isAlwaysAllowed(await location.currentPermission())
          ? DiagnosticsRegistration.registered
          : DiagnosticsRegistration.partial;
    } catch (_) {
      return DiagnosticsRegistration.unknown;
    }
  }

  /// Fence pairs whose circles overlap: each one a place where a single walk-in
  /// can wake two dwell timers (the native visit lock keeps it to one post).
  int _overlappingPairs(List<_MerchantCluster> clusters) {
    var n = 0;
    for (var a = 0; a < clusters.length; a++) {
      for (var b = a + 1; b < clusters.length; b++) {
        final d = _haversineMeters(
          clusters[a].primary.lat,
          clusters[a].primary.lng,
          clusters[b].primary.lat,
          clusters[b].primary.lng,
        );
        if (d < 2 * defaultMerchantRadiusM) n++;
      }
    }
    return n;
  }

  /// Tripwire: fire when the user leaves the area whose stores are all
  /// fenced, so the next registration runs where they are.
  ///
  /// That area is what the search actually covered around the user
  /// ([coveredM]), not a guess from where the fenced stores sit: Places returns
  /// at most 20 per request, nearest first, so a dense town is covered only
  /// ~300 m out. The old median-of-fences radius (min 1 km) let the user park
  /// 500 m from the covered ring without crossing anything — no
  /// re-registration, no fence at the store (Flemington, 2026-10-16).
  /// [coverageM] is [_coverageM]: it also ends at the farthest kept fence when
  /// the fence cap dropped clusters.
  Map<String, dynamic> _buildBoundary({
    required double centerLat,
    required double centerLng,
    required double coverageM,
  }) {
    final radius = coverageM
        .clamp(boundaryMinM.toDouble(), boundaryMaxM.toDouble())
        .round();
    // Privacy: the boundary center is the user's position when geofences
    // were registered, and native code persists it (`GeofenceMetadataStore`,
    // SharedPreferences). Round it to ~11 m before storing; the error is
    // small against even the 150 m minimum radius and keeps a precise fix
    // off disk. (The radius above subtracts that rounding shift.)
    return {
      'geofence_id': 'boundary',
      'lat': _boundaryCoord(centerLat),
      'lng': _boundaryCoord(centerLng),
      'radius_m': radius,
    };
  }

  /// How far the registered area reaches from the boundary centre: the
  /// searched coverage, cut to the farthest kept group when [capped] dropped
  /// some. Unclamped; the boundary clamps it.
  double _coverageM({
    required double centerLat,
    required double centerLng,
    required double coveredM,
    required List<_MerchantCluster>? capped,
  }) {
    if (capped == null || capped.isEmpty) return coveredM;
    final last = capped.last.primary;
    return math.min(
      coveredM,
      _haversineMeters(centerLat, centerLng, last.lat, last.lng) -
          _haversineMeters(
            centerLat,
            centerLng,
            _boundaryCoord(centerLat),
            _boundaryCoord(centerLng),
          ),
    );
  }

  /// The one rounding of the boundary centre (4 decimals, ~11 m), so every
  /// coverage calculation measures from the centre native registers.
  static double _boundaryCoord(double degrees) =>
      double.parse(degrees.toStringAsFixed(4));

  double _haversineMeters(double lat1, double lng1, double lat2, double lng2) {
    const earthM = 6371000.0;
    final dLat = _toRad(lat2 - lat1);
    final dLng = _toRad(lng2 - lng1);
    final a =
        math.sin(dLat / 2) * math.sin(dLat / 2) +
        math.cos(_toRad(lat1)) *
            math.cos(_toRad(lat2)) *
            math.sin(dLng / 2) *
            math.sin(dLng / 2);
    final c = 2 * math.atan2(math.sqrt(a), math.sqrt(1 - a));
    return earthM * c;
  }

  double _toRad(double deg) => deg * math.pi / 180;

  List<Map<String, dynamic>> _buildPayload(
    List<_MerchantCluster> clusters,
    BestCardLookup lookup,
    CardPick? catchAll,
    BrandResolver brandResolver, {
    Set<String> mutedIds = const {},
    Map<String, int> picks = const {},
    OfferIndex? offers,
    Map<String, CardSummary> wallet = const {},
    bool? dense = false,
    Map<String, bool?>? merchantContext,
  }) {
    final out = <Map<String, dynamic>>[];
    for (final c in clusters) {
      final primary = c.primary;
      final all = [primary, ...c.others];
      final clusterDense = merchantContext == null
          ? dense
          : clusterArrivalContext(all.map((m) => merchantContext[m.id]));
      // Dwell is the shortest wait among the cluster's stores: the anchor is
      // just the lowest place id, so its kind says nothing about which store
      // the user walks into, and a longer wait would hold back that store's
      // alert.
      var dwell = 0;
      var footprint = 0;
      // A mall's own pin is never named beside a real store, so it may not
      // widen that store's fence.
      final onlyPlazas = all.every((m) => m.placeType == 'shopping_mall');
      final options = <Map<String, dynamic>>[];
      for (final m in all) {
        final label = CategoryLabelResolver.labelFor(
          categoryId: m.placeType,
          categoryName: m.category,
        );
        // Brand match first. The merchant name is resolved via the
        // canonical `BrandResolver` (token-level aliases out of the
        // `brands` table); we then look up the brand-best card by
        // `brand_id`. Replaces the prior bidirectional-substring match
        // that falsely fired on partial-word collisions like "Mart
        // Coffee" matching the Walmart brand.
        final brandId = brandResolver.resolve(m.name);
        final brandHit = brandId == null ? null : lookup.byBrand[brandId];
        // Authoritative curated place-type → category map (categories.json
        // googlePlaceTypes); label/name heuristics are the fallback. A known
        // brand's own category wins (`storeCategory`): Walmart is not grocery.
        final placeCategory = categoryForPlaceType(m.placeType);
        final category = storeCategory(
          placeCategory ??
              (label == null
                  ? RewardCategory.other
                  : classifyLooseLabel(label)),
          brandId,
        );
        final effectiveLabel = bigBoxCategories.contains(category)
            ? category.label
            : label;
        // The per-category waits are fixed; there is no user setting.
        final wait = dwellSecondsFor(
          effectiveLabel,
          SettingsRepository.defaultDwellSeconds,
        );
        if (dwell == 0 || wait < dwell) dwell = wait;
        final storeFootprint =
            (bigBoxPlaceTypes.contains(m.placeType) ||
                (bigBoxBrandIds.contains(brandId) &&
                    bigBoxFloorPlaceTypes.contains(m.placeType)))
            ? (clusterDense == true ? denseBigBoxFootprintM : bigBoxFootprintM)
            : 0;
        final plaza = m.placeType == 'shopping_mall';
        if (!plaza || onlyPlazas) {
          footprint = math.max(footprint, storeFootprint);
        }
        // No card this store takes earns rewards: name no other card instead.
        final noCardReason = lookup.noCardByBrand[brandId];
        final categoryBest =
            lookup.byCategory[category] ??
            (category.isTravelSubcategory
                ? lookup.byCategory[RewardCategory.travel]
                : null);
        final String? bestId;
        final String? bestName;
        final double? bestRate;
        final String? bestCurrency;
        final double? bestCost;
        final List<String> cardOrder;
        if (brandHit != null) {
          bestId = brandHit.id;
          bestName = brandHit.name;
          bestRate = brandHit.rate;
          bestCurrency = brandHit.currency;
          bestCost = brandHit.cost;
          cardOrder = brandHit.cardOrder;
        } else if (categoryBest != null && noCardReason == null) {
          bestId = categoryBest.id;
          bestName = categoryBest.name;
          bestRate = categoryBest.rate;
          bestCurrency = categoryBest.currency;
          bestCost = categoryBest.cost;
          cardOrder = categoryBest.cardOrder;
        } else if (catchAll != null && noCardReason == null) {
          bestId = catchAll.id;
          bestName = catchAll.name;
          bestRate = catchAll.rate;
          bestCurrency = catchAll.currency;
          bestCost = catchAll.cost;
          cardOrder = catchAll.cardOrder;
        } else {
          bestId = null;
          bestName = null;
          bestRate = null;
          bestCurrency = null;
          bestCost = null;
          cardOrder = const [];
        }
        final offer = offers?.inStoreAt(
          wallet: wallet,
          storeName: m.name,
          brandId: brandId,
          category: category,
        );
        options.add({
          'merchant_id': m.id,
          'name': m.name,
          // Lets the native dwell check name the closest store from a fresh
          // fix rather than every store in the cluster.
          'lat': m.lat,
          'lng': m.lng,
          'footprint_m': storeFootprint,
          // A shopping plaza's own pin: never the store you pay at.
          if (plaza) 'plaza': true,
          'category': label,
          'place_type': m.placeType,
          'category_enum': category.name,
          'matched_brand': brandHit?.brand,
          // The brand's main store, not a counter inside it: Costco Wholesale
          // (a warehouse store, like the Costco brand), not Costco Pharmacy.
          // Lets the native alert name it when both give the same advice.
          'brand_id': ?brandId,
          if (brandId != null && placeCategory == brandDefaultCategory(brandId))
            'main_store': true,
          if (mutedIds.contains(m.id)) 'muted': true,
          'picked_at': ?picks[m.id],
          'best_card_name': bestName,
          'best_rate': bestRate,
          // 'USD' (any cash back) | 'POINTS' | 'MILES': "5%" vs "5x points".
          'best_currency': bestCurrency,
          // Only when the card costs more than it earns there, or 0 when it is
          // named for its missing foreign fee.
          'best_cost': ?bestCost,
          'no_card_reason': ?noCardReason,
          // Native leaves it out once it has ended or its key isn't current.
          if (offer != null) ...{
            'offer': offerAlertText(
              offer,
              wallet,
              bestCardId: bestId,
              cardOrder: cardOrder,
            ),
            'offer_key': offers!.alertKeyOf(offer),
          },
          'offer_ends_at': ?offer?.offer.endsAt?.millisecondsSinceEpoch,
        });
      }
      out.add({
        'geofence_id': 'm_${primary.id}',
        'lat': primary.lat,
        'lng': primary.lng,
        'radius_m': defaultMerchantRadiusM + footprint,
        // The user's wait; native GeofencePlugin alone applies the dense minimum.
        'dwell_seconds': dwell,
        // Unknown coverage must not downgrade a previously dense native fence.
        'dense': ?clusterDense,
        'options': options,
      });
    }
    return out;
  }
}

/// Category base wait, else [GeofenceManager.fallbackDwellSeconds].
@visibleForTesting
int dwellSecondsFor(String? label, Map<String, int> dwellByCategory) {
  final kind = GeofenceManager.bigBoxLabels.contains(label) ? 'Big-box' : label;
  return dwellByCategory[kind ?? ''] ?? GeofenceManager.fallbackDwellSeconds;
}

class _MerchantCluster {
  final NearbyMerchant primary;
  List<NearbyMerchant> others;
  _MerchantCluster({required this.primary, required this.others});
}

/// Groups merchants within [GeofenceManager.dedupRadiusM] of each other into
/// one fence each, closest cluster first.
///
/// Anchored on place id, not on distance from the user. The fence id is
/// `m_<anchor id>`, and anchoring on "the store nearest to wherever the user
/// was at registration" gave the same strip mall a new id on every
/// re-registration — orphaning any dwell timer already running for it
/// (`no_meta`, diagnosed 2026-10-16). The same set of places now always
/// produces the same fences.
@visibleForTesting
List<({NearbyMerchant anchor, List<NearbyMerchant> others})>
clusterMerchantsForTest(
  List<NearbyMerchant> merchants,
  double Function(double, double, double, double) distanceM,
) => [
  for (final c in _clusterMerchants(merchants, distanceM))
    (anchor: c.primary, others: c.others),
];

@visibleForTesting
List<Map<String, dynamic>> buildPayloadForTest({
  required List<NearbyMerchant> merchants,
  required BestCardLookup lookup,
  CardPick? catchAll,
  BrandResolver? brandResolver,
  bool? dense = false,
  bool oneFence = false,
  OfferIndex? offers,
  Map<String, CardSummary> wallet = const {},
}) {
  final clusters = oneFence
      ? [
          _MerchantCluster(
            primary: merchants.first,
            others: merchants.sublist(1),
          ),
        ]
      : [for (final m in merchants) _MerchantCluster(primary: m, others: [])];
  return GeofenceManager(
    cache: TileCache(),
    search: _DummySearch(),
    location: LocationService(),
    repo: DataRepository(),
  )._buildPayload(
    clusters,
    lookup,
    catchAll,
    brandResolver ?? BrandResolver.fromDefaultRegistry(),
    dense: dense,
    offers: offers,
    wallet: wallet,
  );
}

class _DummySearch extends MerchantSearchProvider {
  @override
  Future<NearbySearchResult> nearbyCovered({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async => NearbySearchResult(
    centerLat: lat,
    centerLng: lng,
    coveredM: 0,
    merchants: const [],
  );
}

List<_MerchantCluster> _clusterMerchants(
  List<NearbyMerchant> merchants,
  double Function(double, double, double, double) distanceM,
) {
  final byId = [...merchants]..sort((a, b) => a.id.compareTo(b.id));
  final clusters = <_MerchantCluster>[];
  for (final m in byId) {
    _MerchantCluster? hit;
    for (final c in clusters) {
      if (distanceM(c.primary.lat, c.primary.lng, m.lat, m.lng) <=
          GeofenceManager.dedupRadiusM) {
        hit = c;
        break;
      }
    }
    if (hit == null) {
      clusters.add(_MerchantCluster(primary: m, others: const []));
    } else {
      hit.others = [...hit.others, m];
    }
  }
  // Closest first: the merchant cap keeps the nearest fences.
  clusters.sort((a, b) => a.primary.distanceMi.compareTo(b.primary.distanceMi));
  for (final c in clusters) {
    c.others = [...c.others]
      ..sort((a, b) => a.distanceMi.compareTo(b.distanceMi));
  }
  return clusters;
}
