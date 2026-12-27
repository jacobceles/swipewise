import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math' as math;

import 'package:http/http.dart' as http;

import '../api/app_check_service.dart';
import '../api/data_repository.dart';
import '../util/logger.dart';
import 'merchant.dart';
import 'merchant_search_provider.dart';
import 'place_roots.dart';
import 'tile_cache.dart';

/// A *transient* network failure talking to Places — no connectivity, socket
/// reset, or timeout (the classic dead-travel-cell shape). Deliberately
/// distinct from [PlacesUpstreamError]: RC3 keeps this off the circuit breaker
/// so a dead cell doesn't latch a cooldown that then fast-fails the in-coverage
/// retries. Recovery is immediate the moment the network returns.
class PlacesNetworkTransient implements Exception {
  PlacesNetworkTransient(this.message);
  final String message;
  @override
  String toString() => 'PlacesNetworkTransient: $message';
}

/// An *upstream-broken* Places failure — a non-200 (bad key, 429 quota, 5xx)
/// or a malformed/wrong-shaped 200 body. This is a real service problem, so it
/// DOES feed the circuit breaker.
class PlacesUpstreamError implements Exception {
  PlacesUpstreamError(this.message);
  final String message;
  @override
  String toString() => 'PlacesUpstreamError: $message';
}

/// Google Places API (New) implementation of [MerchantSearchProvider].
///
/// Uses `POST places.googleapis.com/v1/places:searchNearby` with a field mask
/// kept to the Nearby Search Pro SKU's fields (no Enterprise-tier fields):
///   - `places.id` / `places.displayName` / `places.location`
///   - `places.primaryType`
///   - `places.businessStatus`
/// Nearby Search has no free field tier: every request bills at least Pro.
///
/// Distance is computed client-side via Haversine — the API doesn't return it.
/// Privacy coarsening: lat/lng sent to the API is rounded to 4 decimal places
/// (~11 m).
///
/// Circuit breaker state lives in SQLite (`api_circuit_breakers` table,
/// shared between isolates) so the foreground UI and the background geofence
/// re-register isolate share state rather than diverging.
class GooglePlacesProvider extends MerchantSearchProvider {
  GooglePlacesProvider({
    DataRepository? repo,
    http.Client? client,
    String proxyUrl = _kProxyUrl,
  }) : _repo = repo ?? DataRepository(),
       _proxyUrl = proxyUrl, // ignore: prefer_initializing_formals
       _client = client ?? http.Client();

  final DataRepository _repo;
  final String _proxyUrl;

  /// Injectable so tests can assert *which* host is called and which headers go
  /// with it.
  final http.Client _client;

  /// Nearby search goes through the SwipeWise Worker, which holds the Places
  /// key server-side; no Google key ships in the binary and the app never
  /// calls Google directly. An unset URL is a visible configuration error.
  static const _kProxyUrl = String.fromEnvironment('PLACES_PROXY_URL');

  static const _serviceName = 'google_places';

  static const int _failureThreshold = 3;
  // The API's hard cap per request; there is no next page.
  static const int _maxResultCount = 20;
  static const int maxRefinementRequests = 6;
  static const Duration _cooldown = Duration(minutes: 5);

  @override
  Future<void> resetCircuitBreaker() => _repo.resetCircuitBreaker(_serviceName);

  /// The searches without a reply yet, with the rounded point they are for.
  final _running =
      <
        ({String key, double lat, double lng, Future<NearbySearchResult> reply})
      >[];

  /// Privacy: 4 decimal places, ~11 m.
  static double _coarse(double degrees) =>
      double.parse(degrees.toStringAsFixed(4));

  /// After a move the open list and the registration of store alerts look around
  /// the same place at the same moment. Each reply is paid for, so the second
  /// takes the first one's, unless that doesn't reach far enough around it (the
  /// rule for a saved list, [TileCache.read]). Only within this isolate: the
  /// background worker has its own.
  @override
  Future<NearbySearchResult> nearbyCovered({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async {
    final key = nearbyQueryKey(categoryIds, radiusMi);
    final cLat = _coarse(lat), cLng = _coarse(lng);
    for (final other in [..._running]) {
      if (other.key != key ||
          distanceMeters(lat, lng, other.lat, other.lng) > TileCache.edgeM) {
        continue;
      }
      final r = await other.reply;
      final same = other.lat == cLat && other.lng == cLng;
      if (same ||
          !r.partial &&
              TileCache.coverageLeftM(
                    centerLat: r.centerLat,
                    centerLng: r.centerLng,
                    coveredM: r.coveredM,
                    lat: lat,
                    lng: lng,
                  ) >=
                  TileCache.edgeM) {
        return r;
      }
    }
    final running = (
      key: key,
      lat: cLat,
      lng: cLng,
      reply: _search(
        lat: lat,
        lng: lng,
        radiusMi: radiusMi,
        categoryIds: categoryIds,
      ),
    );
    _running.add(running);
    try {
      return await running.reply;
    } finally {
      _running.remove(running);
    }
  }

  Future<NearbySearchResult> _search({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async {
    if (_proxyUrl.isEmpty) throw PlacesProxyNotConfigured();
    final breakerState = await _repo.getCircuitBreaker(_serviceName);
    final nowMs = DateTime.now().millisecondsSinceEpoch;
    if (breakerState.openedUntil != null && breakerState.openedUntil! > nowMs) {
      throw MerchantSearchUnavailable(
        retryAfter: Duration(milliseconds: breakerState.openedUntil! - nowMs),
        lastError: null,
      );
    }
    try {
      final results = await _fetch(
        lat: lat,
        lng: lng,
        radiusMi: radiusMi,
        rootIds: categoryIds,
      );
      await _repo.resetCircuitBreaker(_serviceName);
      return results;
    } on PlacesNetworkTransient catch (e) {
      // No connectivity (dead travel cell). Do NOT trip the breaker: a
      // guard-only cooldown here would fast-fail the in-coverage retries the
      // instant signal returns. Leaving the breaker untouched lets the very
      // next successful call proceed, so recovery latches immediately on
      // arrival. Rethrow so the caller/worker retries. Same service key is
      // shared by foreground + background — unchanged.
      Log.w('google_places', 'network-transient (breaker untouched)', e);
      rethrow;
    } catch (e) {
      // Upstream-broken (non-200, bad key, 429, 5xx, malformed body). This is
      // a real service problem — feed the breaker so we back off.
      final next = await _repo.recordCircuitBreakerFailure(
        _serviceName,
        threshold: _failureThreshold,
        cooldown: _cooldown,
      );
      Log.w(
        'google_places',
        'failure ${next.failureCount}/$_failureThreshold; '
            'breaker ${next.openedUntil == null ? 'closed' : 'OPEN'}',
        e,
      );
      rethrow;
    }
  }

  Future<NearbySearchResult> _fetch({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? rootIds,
  }) async {
    final radiusM = (radiusMi * 1609.34).clamp(0, 50000).toDouble();
    final coarseLat = _coarse(lat), coarseLng = _coarse(lng);

    final effectiveRootIds = (rootIds == null || rootIds.isEmpty)
        ? defaultEnabledPlaceRootIds
        : rootIds;
    var types = includedTypesForRoots(effectiveRootIds);
    if (types.isEmpty) {
      // The saved selection references only roots that no longer exist (e.g.
      // renamed by a catalog update). Searching nothing would leave the
      // Stores tab empty and register no geofences, so degrade to defaults.
      types = includedTypesForRoots(defaultEnabledPlaceRootIds);
    }

    // API limit: max 50 includedTypes per request. Round-robin the types across
    // the minimum number of batches rather than slicing positionally: `types` is
    // grouped by place-root (all dining types together, all grocery together, …),
    // so positional chunking clustered the densest types into one batch, and the
    // per-batch `maxResultCount` cap then starved rarer types sharing it in a dense
    // area (A2-F6). Interleaving spreads dense and rare types evenly so each batch's
    // result slots are contested across a diverse type set — at no extra request
    // cost (identical batch count; each batch stays ≤ 50 types).
    const maxTypesPerRequest = 50;
    final batchCount = (types.length / maxTypesPerRequest).ceil();
    final batches = List.generate(batchCount, (_) => <String>[]);
    for (var i = 0; i < types.length; i++) {
      batches[i % batchCount].add(types[i]);
    }

    // Tolerate partial failure. With the default categories this fans out
    // into several parallel requests, and one flaky batch (common in a
    // Doze-throttled background re-register window) must not abort the whole
    // fetch via `Future.wait`'s all-or-nothing semantics. Keep every batch
    // that succeeds; only fail the call when *all* batches failed, so the
    // circuit breaker still trips on a real outage (bad key, quota, no
    // network) rather than on a single transient timeout.
    final outcomes = await Future.wait(
      batches.map((batch) async {
        try {
          final r = await _fetchBatch(
            coarseLat: coarseLat,
            coarseLng: coarseLng,
            radiusM: radiusM,
            originLat: lat,
            originLng: lng,
            types: batch,
          );
          return (
            merchants: r.merchants,
            closed: r.closed,
            coveredM: r.coveredM,
            saturated: r.saturated,
            error: null as Object?,
          );
        } catch (e) {
          return (
            merchants: <NearbyMerchant>[],
            closed: <String>{},
            coveredM: 0.0,
            saturated: false,
            error: e as Object?,
          );
        }
      }),
    );
    // Only surface a failure when there *were* batches and every one failed —
    // an empty `batches` (no resolved types) is "nothing to search", not an
    // error, and must return [] rather than tripping `.first` on an empty list.
    if (outcomes.isNotEmpty && outcomes.every((o) => o.error != null)) {
      // Classify the aggregate: an upstream-broken batch (bad key, quota, 5xx)
      // outranks a transient one, so a real outage still trips the breaker
      // even if one batch merely timed out. All-transient (every dead cell
      // batch) stays transient and spares the breaker.
      final errors = outcomes.map((o) => o.error!).toList();
      final upstream = errors.whereType<PlacesUpstreamError>();
      throw upstream.isNotEmpty ? upstream.first : errors.first;
    }

    final targetM = 300 + distanceMeters(lat, lng, coarseLat, coarseLng);
    final partial = outcomes.any((o) => o.error != null);
    var extra = 0;
    final known = outcomes.expand((o) => o.merchants).toList();
    final closed = outcomes.expand((o) => o.closed).toSet();
    // Saturated type sets are split into halves breadth-first, so every base
    // batch is refined before any half is; within a level the smallest
    // coverage goes first, as it bounds the result.
    var level = [
      for (var i = 0; i < outcomes.length; i++)
        if (outcomes[i].error == null)
          (
            types: batches[i],
            coveredM: outcomes[i].coveredM,
            saturated: outcomes[i].saturated,
          ),
    ];
    final coverage =
        <({List<String> types, double coveredM, bool saturated})>[];
    while (level.isNotEmpty) {
      level.sort((a, b) => a.coveredM.compareTo(b.coveredM));
      final next = <({List<String> types, double coveredM, bool saturated})>[];
      for (final node in level) {
        // Only a reply that hit the result cap can hide nearer places.
        if (!node.saturated ||
            node.coveredM >= targetM ||
            node.types.length < 2 ||
            extra + 2 > maxRefinementRequests) {
          coverage.add(node);
          continue;
        }
        extra += 2;
        final middle = node.types.length ~/ 2;
        final halves = [
          node.types.sublist(0, middle),
          node.types.sublist(middle),
        ];
        next.addAll(
          await Future.wait(
            halves.map((half) async {
              try {
                final r = await _fetchBatch(
                  coarseLat: coarseLat,
                  coarseLng: coarseLng,
                  radiusM: radiusM,
                  originLat: lat,
                  originLng: lng,
                  types: half,
                );
                known.addAll(r.merchants);
                closed.addAll(r.closed);
                return (
                  types: half,
                  coveredM: r.coveredM,
                  saturated: r.saturated,
                );
              } catch (_) {
                // Parent still proves this smaller circle.
                return (
                  types: half,
                  coveredM: node.coveredM,
                  saturated: node.saturated,
                );
              }
            }),
          ),
        );
      }
      level = next;
    }
    // A failed batch covered nothing for its types. Coverage is the shortest
    // reach of any reply; the cap reach is the shortest reach of a reply that
    // hit the 20-place cap, the only evidence of a crowded area.
    final complete = !partial && coverage.isNotEmpty;
    final coveredM = complete
        ? coverage.map((c) => c.coveredM).reduce(math.min)
        : 0.0;
    final capped = coverage.where((c) => c.saturated).map((c) => c.coveredM);
    final capReachM = complete && capped.isNotEmpty
        ? capped.reduce(math.min)
        : null;

    // Merge, dedup by place id, preserve closest occurrence.
    final seen = <String, NearbyMerchant>{};
    for (final m in known) {
      final existing = seen[m.id];
      if (existing == null || m.distanceMi < existing.distanceMi) {
        seen[m.id] = m;
      }
    }
    return NearbySearchResult(
      merchants: seen.values.toList(),
      centerLat: coarseLat,
      centerLng: coarseLng,
      coveredM: coveredM,
      partial: partial,
      capReachM: capReachM,
      refinementRequests: extra,
      closedIds: closed,
      arrivalContext: [
        ArrivalContextEvidence(
          queryKey: nearbyQueryKey(rootIds, radiusMi),
          centerLat: coarseLat,
          centerLng: coarseLng,
          coveredM: coveredM,
          partial: partial,
          capReachM: capReachM,
          fetchedAt: DateTime.now(),
        ),
      ],
    );
  }

  /// [coveredM]: the farthest result's distance from the search centre (0 when
  /// empty). A reply short of the 20-place cap is not proof that nothing lies
  /// beyond it: Google has returned short replies in towns with hundreds of
  /// matching places. [saturated]: the reply hit the cap.
  Future<
    ({
      List<NearbyMerchant> merchants,
      Set<String> closed,
      double coveredM,
      bool saturated,
    })
  >
  _fetchBatch({
    required double coarseLat,
    required double coarseLng,
    required double radiusM,
    required double originLat,
    required double originLng,
    required List<String> types,
  }) async {
    final body = jsonEncode({
      'includedTypes': types,
      'locationRestriction': {
        'circle': {
          'center': {'latitude': coarseLat, 'longitude': coarseLng},
          'radius': radiusM,
        },
      },
      'maxResultCount': _maxResultCount,
      'rankPreference': 'DISTANCE',
    });

    // The Worker forwards the body verbatim and pins the field mask.
    final headers = <String, String>{'Content-Type': 'application/json'};
    // Null is a normal outcome (no Play Services, unregistered emulator). Send
    // no header rather than an empty one, and let the Worker decide.
    final token = await AppCheckService.token();
    if (token != null) headers['X-Firebase-AppCheck'] = token;

    Future<http.Response> sendRequest() async {
      try {
        return await _client
            .post(Uri.parse(_proxyUrl), headers: headers, body: body)
            .timeout(const Duration(seconds: 15));
      } on TimeoutException {
        throw PlacesNetworkTransient('timeout');
      } on SocketException catch (e) {
        throw PlacesNetworkTransient('network: ${e.message}');
      } on http.ClientException catch (e) {
        // IOClient wraps a connection that dies mid-request ("Software caused
        // connection abort") in a plain ClientException, not a SocketException.
        throw PlacesNetworkTransient('network: ${e.message}');
      }
    }

    var resp = await sendRequest();
    if (resp.statusCode == 401) {
      final token = await AppCheckService.token(forceRefresh: true);
      if (token != null) {
        headers['X-Firebase-AppCheck'] = token;
      } else {
        headers.remove('X-Firebase-AppCheck');
      }
      resp = await sendRequest();
    }

    if (resp.statusCode != 200) {
      throw PlacesUpstreamError('${resp.statusCode}: ${resp.body}');
    }

    // A 200 with a non-JSON or wrong-shaped body (proxy error page, truncated
    // response) must not throw an uncaught FormatException/TypeError into the
    // isolate — degrade to a normal failure the caller already handles.
    final dynamic decoded;
    try {
      decoded = jsonDecode(resp.body);
    } on FormatException catch (e) {
      throw PlacesUpstreamError('malformed JSON response: ${e.message}');
    }
    if (decoded is! Map<String, dynamic>) {
      throw PlacesUpstreamError('unexpected response shape');
    }
    final json = decoded;
    final places = (json['places'] as List? ?? const [])
        .cast<Map<String, dynamic>>();

    var farthestM = 0.0;
    final out = <NearbyMerchant>[];
    final closed = <String>{};
    for (final p in places) {
      final at = p['location'] as Map<String, dynamic>?;
      final alat = (at?['latitude'] as num?)?.toDouble();
      final alng = (at?['longitude'] as num?)?.toDouble();
      if (alat != null && alng != null) {
        // Before the closed-place skip: closed places still took a slot.
        farthestM = math.max(
          farthestM,
          _haversineMi(coarseLat, coarseLng, alat, alng) * 1609.34,
        );
      }

      final id = p['id'] as String?;
      if (id == null || id.isEmpty) continue;
      if (p['businessStatus'] == 'CLOSED_PERMANENTLY') {
        closed.add(id);
        continue;
      }

      final loc = p['location'] as Map<String, dynamic>?;
      final mlat = (loc?['latitude'] as num?)?.toDouble();
      final mlng = (loc?['longitude'] as num?)?.toDouble();
      if (mlat == null || mlng == null) continue;

      final displayName = p['displayName'] as Map<String, dynamic>?;
      final name = displayName?['text'] as String? ?? 'Unknown';
      final primaryType = p['primaryType'] as String?;

      out.add(
        NearbyMerchant(
          id: id,
          name: name,
          category: primaryType,
          placeType: primaryType,
          lat: mlat,
          lng: mlng,
          distanceMi: _haversineMi(originLat, originLng, mlat, mlng),
          businessStatus: p['businessStatus'] as String?,
        ),
      );
    }
    return (
      merchants: out,
      closed: closed,
      coveredM: farthestM,
      saturated: places.length >= _maxResultCount,
    );
  }
}

double _haversineMi(double lat1, double lng1, double lat2, double lng2) {
  const earthKm = 6371.0;
  final dLat = _toRad(lat2 - lat1);
  final dLng = _toRad(lng2 - lng1);
  final a =
      math.sin(dLat / 2) * math.sin(dLat / 2) +
      math.cos(_toRad(lat1)) *
          math.cos(_toRad(lat2)) *
          math.sin(dLng / 2) *
          math.sin(dLng / 2);
  final c = 2 * math.atan2(math.sqrt(a), math.sqrt(1 - a));
  return earthKm * c * 0.621371;
}

double _toRad(double deg) => deg * math.pi / 180;
