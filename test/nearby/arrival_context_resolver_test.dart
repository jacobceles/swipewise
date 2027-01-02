import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/nearby/merchant_search_provider.dart';

void main() {
  // Relative time deliberately avoids an expiring absolute fixture.
  final now = DateTime.now();
  ArrivalContextEvidence evidence({
    String query = 'query',
    double lat = 0,
    double lng = 0,
    double coverage = 40,
    bool partial = false,
    // Default: a cap-limited reply (cap reach = coverage).
    double? capReach = double.nan,
    Duration age = const Duration(minutes: 1),
  }) => ArrivalContextEvidence(
    queryKey: query,
    centerLat: lat,
    centerLng: lng,
    coveredM: coverage,
    partial: partial,
    capReachM: capReach != null && capReach.isNaN ? coverage : capReach,
    fetchedAt: now.subtract(age),
  );
  bool? resolve(List<ArrivalContextEvidence> rows, {double distanceM = 0}) =>
      resolveArrivalContext(
        merchants: [
          NearbyMerchant(
            id: 'm',
            name: 'Store',
            lat: distanceM / 6371000 * 180 / 3.141592653589793,
            lng: 0,
            distanceMi: 0,
          ),
        ],
        evidence: rows,
        queryKey: 'query',
        now: now,
      )['m'];

  test('dense extension is local, not extra discovery coverage', () {
    expect(resolve([evidence()], distanceM: 100), isTrue);
    expect(resolve([evidence()], distanceM: 149.99), isTrue);
  });

  group('a store no search judged', () {
    test('beside a crowded area is crowded, up to 300 m', () {
      expect(resolve([evidence()], distanceM: 150.01), isTrue);
      expect(resolve([evidence()], distanceM: 299), isTrue);
      expect(resolve([evidence()], distanceM: 301), isNull);
    });

    test('stays unknown when a sparse search covered it', () {
      for (final ageMinutes in [0, 60]) {
        expect(
          resolve([
            evidence(age: const Duration(minutes: 5)),
            // 400 m from the store on its other side.
            evidence(
              lat: 600 / 6371000 * 180 / 3.141592653589793,
              coverage: 401,
              age: Duration(minutes: ageMinutes),
            ),
          ], distanceM: 200),
          isNull,
        );
      }
    });

    test('takes the nearest search, a sparse one too', () {
      final sparse = evidence(
        lat: 380 / 6371000 * 180 / 3.141592653589793,
        coverage: 160,
      );
      expect(resolve([evidence(), sparse], distanceM: 200), isNull);
      expect(resolve([evidence(), sparse], distanceM: 180), isTrue);
    });

    test('of two searches at one place, the newer one', () {
      final old = evidence(age: const Duration(days: 2));
      final quiet = evidence(coverage: 160);
      expect(resolve([old, quiet], distanceM: 200), isNull);
      expect(resolve([quiet, old], distanceM: 200), isNull);
    });
  });

  test('a judged store keeps its answer, whatever is dense nearby', () {
    final denseNearby = evidence(lat: 200 / 6371000 * 180 / 3.141592653589793);
    final sparseHere = evidence(coverage: 300, age: const Duration(days: 1));
    expect(resolve([denseNearby, sparseHere]), isFalse);
    // Two searches of the same moment that disagree stay unknown.
    expect(resolve([denseNearby, evidence(), evidence(coverage: 300)]), isNull);
  });

  test('a short reply is never dense, however close its stores', () {
    // Under the 20-place cap: few stores, not a crowded area.
    expect(resolve([evidence(coverage: 40, capReach: null)]), isFalse);
  });

  test('density comes from any capped reply, not the shortest reply', () {
    // A short reply covered 40 m; another hit the cap at 120 m: crowded.
    expect(resolve([evidence(coverage: 40, capReach: 120)]), isTrue);
    // An empty reply (coverage 0) cannot hide a capped reply's density.
    expect(resolve([evidence(coverage: 0, capReach: 80)]), isTrue);
    // Capped only far out: not crowded, and the short reply bounds it.
    expect(resolve([evidence(coverage: 40, capReach: 2000)]), isFalse);
    // Coverage 0 and no cap: no evidence either way.
    expect(resolve([evidence(coverage: 0, capReach: null)]), isNull);
  });

  test('150 m coverage is sparse and still bounded by locality', () {
    expect(resolve([evidence(coverage: 150)], distanceM: 149.99), isFalse);
    expect(resolve([evidence(coverage: 150)], distanceM: 150.01), isNull);
    expect(resolve([evidence(coverage: 2000)], distanceM: 800), isNull);
  });

  test('local newer observation wins regardless of evidence order', () {
    final dense = evidence(age: const Duration(minutes: 2));
    final sparse = evidence(coverage: 1000);
    expect(resolve([dense, sparse]), isFalse);
    expect(resolve([sparse, dense]), isFalse);
    expect(
      resolve([sparse, evidence(age: const Duration(seconds: 30))]),
      isTrue,
    );
  });

  test('conflicting equal-time evidence is unknown even with duplicates', () {
    final dense = evidence();
    final sparse = evidence(coverage: 1000);
    expect(resolve([dense, sparse, dense]), isNull);
    expect(resolve([sparse, dense, sparse]), isNull);
    expect(resolve([dense, dense]), isTrue);
    expect(resolve([sparse, sparse]), isFalse);
    expect(resolve([dense, sparse, evidence(age: Duration.zero)]), isTrue);
  });

  test(
    'inapplicable newer evidence cannot erase a local older observation',
    () {
      final dense = evidence(age: const Duration(minutes: 2));
      for (final invalid in [
        evidence(lat: 0.006, coverage: 1500),
        evidence(query: 'other'),
        evidence(partial: true),
        evidence(coverage: 0),
        evidence(coverage: -1),
        evidence(coverage: double.nan),
        evidence(coverage: double.infinity),
        evidence(lat: double.nan),
        evidence(lng: double.infinity),
        evidence(age: const Duration(days: 8)),
        evidence(age: const Duration(seconds: -1)),
      ]) {
        expect(resolve([invalid]), isNull);
        expect(resolve([dense, invalid]), isTrue);
      }
      expect(resolve([]), isNull);
    },
  );

  test('TTL includes the exact seven-day boundary only', () {
    expect(resolve([evidence(age: const Duration(days: 7))]), isTrue);
    expect(
      resolve([evidence(age: const Duration(days: 7, milliseconds: 1))]),
      isNull,
    );
  });

  bool? resolveAt(double lat, double lng, List<ArrivalContextEvidence> rows) =>
      resolveArrivalContext(
        merchants: [
          NearbyMerchant(
            id: 'm',
            name: 'Store',
            lat: lat,
            lng: lng,
            distanceMi: 0,
          ),
        ],
        evidence: rows,
        queryKey: 'query',
        now: now,
      )['m'];

  test('valid coordinate boundaries need explicit local evidence', () {
    for (final (lat, lng) in [
      (-90.0, -180.0),
      (-90.0, 180.0),
      (90.0, -180.0),
      (90.0, 180.0),
      (-89.99999, -179.99999),
      (89.99999, 179.99999),
    ]) {
      expect(resolveAt(lat, lng, [evidence(lat: lat, lng: lng)]), isTrue);
      expect(
        resolveAt(lat, lng, [evidence(lat: lat, lng: lng, coverage: 1000)]),
        isFalse,
      );
      expect(resolveAt(lat, lng, []), isNull);
    }
  });

  test('out-of-range source centers cannot supply local context', () {
    for (final (lat, lng, sourceLat, sourceLng) in [
      (-90.0, 0.0, -90.00001, 0.0),
      (90.0, 0.0, 90.00001, 0.0),
      (0.0, -180.0, 0.0, -180.00001),
      (0.0, 180.0, 0.0, 180.00001),
      (0.0, 0.0, 0.0, 360.0),
      (0.0, 0.0, 360.0, 0.0),
    ]) {
      expect(
        resolveAt(lat, lng, [evidence(lat: sourceLat, lng: sourceLng)]),
        isNull,
      );
    }
  });

  test('invalid merchant coordinates remain unknown with valid evidence', () {
    for (final (lat, lng, sourceLat, sourceLng) in [
      (-90.00001, 0.0, -90.0, 0.0),
      (90.00001, 0.0, 90.0, 0.0),
      (0.0, -180.00001, 0.0, -180.0),
      (0.0, 180.00001, 0.0, 180.0),
      (0.0, 360.0, 0.0, 0.0),
      (360.0, 0.0, 0.0, 0.0),
      (double.nan, 0.0, 0.0, 0.0),
      (0.0, double.nan, 0.0, 0.0),
      (double.infinity, 0.0, 0.0, 0.0),
      (0.0, double.negativeInfinity, 0.0, 0.0),
    ]) {
      expect(
        resolveAt(lat, lng, [evidence(lat: sourceLat, lng: sourceLng)]),
        isNull,
      );
    }
  });

  test('cluster needs any dense, every sparse, otherwise unknown', () {
    expect(clusterArrivalContext([true, false, null]), isTrue);
    expect(clusterArrivalContext([null, false, true]), isTrue);
    expect(clusterArrivalContext([false, false]), isFalse);
    expect(clusterArrivalContext([false, null]), isNull);
    expect(clusterArrivalContext([null]), isNull);
    expect(clusterArrivalContext([]), isNull);
  });
}
