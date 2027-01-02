import 'dart:math' as math;

import 'merchant.dart';
import 'place_roots.dart';

String nearbyQueryKey(Set<String>? rootIds, int radiusMi) {
  var types = includedTypesForRoots(
    rootIds == null || rootIds.isEmpty ? defaultEnabledPlaceRootIds : rootIds,
  );
  if (types.isEmpty) types = includedTypesForRoots(defaultEnabledPlaceRootIds);
  return '$radiusMi:${(types.toList()..sort()).join(',')}';
}

double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
  double rad(double d) => d * math.pi / 180;
  final a =
      math.pow(math.sin(rad(lat2 - lat1) / 2), 2) +
      math.cos(rad(lat1)) *
          math.cos(rad(lat2)) *
          math.pow(math.sin(rad(lng2 - lng1) / 2), 2);
  return 6371000 * 2 * math.asin(math.sqrt(a.clamp(0, 1)));
}

/// One search's places, plus the circle inside which it found *every*
/// matching place.
///
/// Each Places request returns at most 20 places, nearest first, so a request
/// that comes back full is complete only out to its farthest result — in a
/// dense area about 300 m, far short of the search radius. Anything beyond is
/// unknown, not absent: a store there gets no fence until a search runs
/// closer to it.
class NearbySearchResult {
  const NearbySearchResult({
    required this.merchants,
    required this.centerLat,
    required this.centerLng,
    required this.coveredM,
    this.partial = false,
    this.capReachM,
    this.arrivalContext = const [],
    this.refinementRequests,
    this.closedIds = const {},
  });

  final List<NearbyMerchant> merchants;
  final double centerLat;
  final double centerLng;
  final double coveredM;

  /// Failed batches/fallback data may name known places, not complete coverage.
  final bool partial;

  /// The shortest reach of a reply that hit Google's 20-place cap, or null
  /// when none did. Places beyond it are crowded out, not absent.
  final double? capReachM;

  /// The cap, not a short reply, set [coveredM]: repeating the identical
  /// request returns the same places.
  bool get capLimited => isCapLimited(coveredM, capReachM);

  /// Footprint evidence is independent of the merchant occurrence kept by dedup.
  final List<ArrivalContextEvidence> arrivalContext;

  /// Extra Places requests spent splitting saturated type sets; only a live
  /// Places search sets it (diagnostics only).
  final int? refinementRequests;

  /// Places Google says have closed for good: never among [merchants], and gone
  /// from every saved list ([TileCache.write]).
  final Set<String> closedIds;
}

class ArrivalContextEvidence {
  const ArrivalContextEvidence({
    required this.queryKey,
    required this.centerLat,
    required this.centerLng,
    required this.coveredM,
    required this.partial,
    required this.capReachM,
    required this.fetchedAt,
  });

  final String queryKey;
  final double centerLat;
  final double centerLng;
  final double coveredM;
  final bool partial;
  final double? capReachM;
  final DateTime fetchedAt;
}

/// Whether the 20-place cap set [coveredM] (see [NearbySearchResult.capLimited]).
bool isCapLimited(double coveredM, double? capReachM) =>
    capReachM != null && coveredM > 0 && capReachM <= coveredM;

/// A reply hit the 20-place cap within 150 m: a crowded area.
bool isDenseEvidence(double? capReachM) =>
    capReachM != null && capReachM.isFinite && capReachM > 0 && capReachM < 150;

/// The local coverage proxy does not claim discovery coverage outside its circle.
/// Dense evidence ([isDenseEvidence]) may conservatively tag a known merchant
/// within 150 m, even when another reply covered less (or nothing).
///
/// A store that no search judged this way takes the answer of the nearest one,
/// if that is dense and within [_nearDenseM], unless a sparse search covered
/// it. A search is made where the phone was, so in a city most known stores
/// lie between them. Never the other way: nothing makes such a store sparse.
Map<String, bool?> resolveArrivalContext({
  required List<NearbyMerchant> merchants,
  required List<ArrivalContextEvidence> evidence,
  required String queryKey,
  required DateTime now,
}) {
  final valid = evidence
      .where(
        (e) =>
            e.queryKey == queryKey &&
            !e.partial &&
            e.centerLat.isFinite &&
            e.centerLng.isFinite &&
            e.centerLat >= -90 &&
            e.centerLat <= 90 &&
            e.centerLng >= -180 &&
            e.centerLng <= 180 &&
            e.coveredM.isFinite &&
            (e.coveredM > 0 || isDenseEvidence(e.capReachM)) &&
            !e.fetchedAt.isAfter(now) &&
            now.difference(e.fetchedAt) <= const Duration(days: 7),
      )
      .toList();
  final result = <String, bool?>{};
  for (final m in merchants) {
    if (!m.lat.isFinite ||
        !m.lng.isFinite ||
        m.lat < -90 ||
        m.lat > 90 ||
        m.lng < -180 ||
        m.lng > 180) {
      result[m.id] = null;
      continue;
    }
    DateTime? newest;
    bool? dense;
    for (final e in valid) {
      final distance = distanceMeters(e.centerLat, e.centerLng, m.lat, m.lng);
      final candidate = isDenseEvidence(e.capReachM);
      if (!distance.isFinite ||
          distance > 150 ||
          (!candidate && distance > e.coveredM)) {
        continue;
      }
      if (newest == null || e.fetchedAt.isAfter(newest)) {
        newest = e.fetchedAt;
        dense = candidate;
      } else if (e.fetchedAt.isAtSameMomentAs(newest) && dense != candidate) {
        dense = null;
      }
    }
    result[m.id] = dense ?? _nearDense(m, valid);
  }
  return result;
}

/// Of the searches 150-500 m from a dense one, 38 of 44 were dense too; past
/// that, none of 4 (a city trip, January 2027).
const _nearDenseM = 300.0;

bool? _nearDense(NearbyMerchant m, List<ArrivalContextEvidence> valid) {
  ArrivalContextEvidence? nearest;
  var nearestM = double.infinity;
  for (final e in valid) {
    final distance = distanceMeters(e.centerLat, e.centerLng, m.lat, m.lng);
    if (!distance.isFinite) continue;
    final dense = isDenseEvidence(e.capReachM);
    if (!dense && distance <= e.coveredM) return null;
    if (distance < nearestM ||
        distance == nearestM && e.fetchedAt.isAfter(nearest!.fetchedAt)) {
      nearest = e;
      nearestM = distance;
    }
  }
  return nearest != null &&
          nearestM <= _nearDenseM &&
          isDenseEvidence(nearest.capReachM)
      ? true
      : null;
}

bool? clusterArrivalContext(Iterable<bool?> contexts) {
  var allSparse = true;
  var any = false;
  for (final dense in contexts) {
    any = true;
    if (dense == true) return true;
    if (dense == null) allSparse = false;
  }
  return any && allSparse ? false : null;
}

abstract class MerchantSearchProvider {
  Future<List<NearbyMerchant>> nearby({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async => (await nearbyCovered(
    lat: lat,
    lng: lng,
    radiusMi: radiusMi,
    categoryIds: categoryIds,
  )).merchants;

  Future<NearbySearchResult> nearbyCovered({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  });

  /// An explicit user retry: stop backing off and query again. No-op for a
  /// provider without a circuit breaker.
  Future<void> resetCircuitBreaker() async {}
}

class PlacesProxyNotConfigured implements Exception {
  @override
  String toString() =>
      'PLACES_PROXY_URL not configured. Run with --dart-define-from-file=keys.free.json.';
}

/// Thrown by the provider's circuit breaker after repeated upstream failures
/// - we stop hammering the API until the cooldown elapses.
class MerchantSearchUnavailable implements Exception {
  final Duration retryAfter;
  final Object? lastError;
  MerchantSearchUnavailable({required this.retryAfter, this.lastError});
  @override
  String toString() {
    final secs = retryAfter.inSeconds;
    final waitText = secs > 60 ? '${secs ~/ 60} min' : '${secs}s';
    return 'Provider temporarily unavailable. Retrying in $waitText. '
        '(last error: $lastError)';
  }
}
