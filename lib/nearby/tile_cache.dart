import 'dart:convert';
import '../api/database_helper.dart';
import 'merchant.dart';
import 'merchant_search_provider.dart';

/// Bounded snapshots of coarse search footprints, never a fabricated coverage
/// circle spanning the union of unrelated searches or category selections.
class TileCache {
  static const maxCells = 200;
  // Walking a block with a search at every 4-decimal point leaves up to 18
  // footprints within the 150 m boundary (~8.5 m per longitude step at 40°).
  static const maxFootprintsPerCell = 18;
  static const double edgeM = 150;
  static const _table = 'merchant_search_cache';

  String cellIdFor(double lat, double lng) =>
      '${(lat * 100).round()}:${(lng * 100).round()}';

  List<String> neighborhoodCellIds(double lat, double lng) => [
    for (var y = -1; y <= 1; y++)
      for (var x = -1; x <= 1; x++)
        '${(lat * 100).round() + y}:${(lng * 100).round() + x}',
  ];

  static double coverageLeftM({
    required double centerLat,
    required double centerLng,
    required double coveredM,
    required double lat,
    required double lng,
  }) => coveredM - distanceMeters(centerLat, centerLng, lat, lng);

  Future<List<Map<String, Object?>>> _rows(
    double lat,
    double lng,
    String queryKey, {
    bool stale = false,
  }) async {
    final db = await DatabaseHelper().database;
    final cells = neighborhoodCellIds(lat, lng);
    return db.query(
      _table,
      where:
          'cell_id IN (${List.filled(cells.length, '?').join(',')}) AND query_key = ?${stale ? '' : ' AND fetched_at >= ?'}',
      whereArgs: [
        ...cells,
        queryKey,
        if (!stale)
          DateTime.now()
              .subtract(const Duration(days: 7))
              .millisecondsSinceEpoch,
      ],
      // Newest first; written last wins within the same millisecond.
      orderBy: 'fetched_at DESC, rowid DESC',
    );
  }

  Future<NearbySearchResult?> read({
    required double lat,
    required double lng,
    String queryKey = '',
    bool allowDegraded = false,
  }) async {
    final rows = await _rows(lat, lng, queryKey);
    Map<String, Object?>? selected;
    var bestLeft = edgeM;
    for (final r in rows) {
      if (r['partial'] == 1) continue;
      final left = coverageLeftM(
        centerLat: (r['center_lat'] as num).toDouble(),
        centerLng: (r['center_lng'] as num).toDouble(),
        coveredM: (r['covered_m'] as num).toDouble(),
        lat: lat,
        lng: lng,
      );
      if (left >= bestLeft) {
        selected = r;
        bestLeft = left;
      }
    }
    // Reuse a cap-limited but successful query at the same coarse point.
    // Recovery still checks location; repeating the identical capped request
    // adds no coverage. A short reply is not reused: it may come back fuller.
    if (selected == null && allowDegraded) {
      for (final r in rows) {
        if (r['partial'] == 0 &&
            isCapLimited(
              (r['covered_m'] as num).toDouble(),
              (r['cap_reach_m'] as num?)?.toDouble(),
            ) &&
            r['center_lat'] == double.parse(lat.toStringAsFixed(4)) &&
            r['center_lng'] == double.parse(lng.toStringAsFixed(4))) {
          selected = r;
          break;
        }
      }
    }
    if (selected == null) return null;
    final db = await DatabaseHelper().database;
    await db.update(
      _table,
      {'last_accessed_at': DateTime.now().millisecondsSinceEpoch},
      where:
          'cell_id = ? AND query_key = ? AND center_lat = ? AND center_lng = ?',
      whereArgs: [
        selected['cell_id'],
        queryKey,
        selected['center_lat'],
        selected['center_lng'],
      ],
    );
    return NearbySearchResult(
      merchants: _merchants(rows, lat, lng),
      centerLat: (selected['center_lat'] as num).toDouble(),
      centerLng: (selected['center_lng'] as num).toDouble(),
      coveredM: (selected['covered_m'] as num).toDouble(),
      capReachM: (selected['cap_reach_m'] as num?)?.toDouble(),
      arrivalContext: _context(rows),
    );
  }

  Future<NearbySearchResult?> readFallback({
    required double lat,
    required double lng,
    String queryKey = '',
    double maxDistanceM = 1000,
  }) async {
    final rows = await _rows(lat, lng, queryKey, stale: true);
    final merchants = _merchants(
      rows,
      lat,
      lng,
    ).where((m) => m.distanceMi * 1609.34 <= maxDistanceM).toList();
    if (merchants.isEmpty) return null;
    return NearbySearchResult(
      merchants: merchants,
      centerLat: lat,
      centerLng: lng,
      coveredM: 0,
      partial: true,
      arrivalContext: _context(rows),
    );
  }

  List<ArrivalContextEvidence> _context(List<Map<String, Object?>> rows) => [
    for (final r in rows)
      ArrivalContextEvidence(
        queryKey: r['query_key'] as String,
        centerLat: (r['center_lat'] as num).toDouble(),
        centerLng: (r['center_lng'] as num).toDouble(),
        coveredM: (r['covered_m'] as num).toDouble(),
        partial: r['partial'] != 0,
        capReachM: (r['cap_reach_m'] as num?)?.toDouble(),
        fetchedAt: DateTime.fromMillisecondsSinceEpoch(r['fetched_at'] as int),
      ),
  ];

  /// The stores of [rows], newest list first. What a newer search says about a
  /// place wins: a store of an older list counts only where no newer complete
  /// search looked. So a store that closed is gone, and no list has to be
  /// deleted for it, which other places still need offline.
  List<NearbyMerchant> _merchants(
    List<Map<String, Object?>> rows,
    double lat,
    double lng,
  ) {
    final byId = <String, NearbyMerchant>{};
    final newer = <Map<String, Object?>>[];
    for (final r in rows) {
      for (final item in jsonDecode(r['merchants_json'] as String) as List) {
        final m = item as Map<String, dynamic>;
        final mlat = (m['lat'] as num).toDouble(),
            mlng = (m['lng'] as num).toDouble();
        if (newer.any(
          (n) =>
              coverageLeftM(
                centerLat: (n['center_lat'] as num).toDouble(),
                centerLng: (n['center_lng'] as num).toDouble(),
                coveredM: (n['covered_m'] as num).toDouble(),
                lat: mlat,
                lng: mlng,
              ) >
              0,
        )) {
          continue;
        }
        byId.putIfAbsent(
          m['id'] as String,
          () => NearbyMerchant(
            id: m['id'] as String,
            name: m['name'] as String,
            category: m['category'] as String?,
            placeType: m['type'] as String?,
            businessStatus: m['status'] as String?,
            lat: mlat,
            lng: mlng,
            distanceMi: distanceMeters(lat, lng, mlat, mlng) / 1609.34,
          ),
        );
      }
      if (r['partial'] == 0) newer.add(r);
    }
    return byId.values.toList()
      ..sort((a, b) => a.distanceMi.compareTo(b.distanceMi));
  }

  /// Saves [result] beside the lists of other places, which stay: they are all
  /// there is to show there offline. Dropped when [userId] has left this phone
  /// meanwhile.
  Future<void> write({
    required String userId,
    required double lat,
    required double lng,
    required NearbySearchResult result,
    String queryKey = '',
  }) async {
    final now = DateTime.now().millisecondsSinceEpoch;
    // A fresh provider footprint has one matching provenance row. Do not turn
    // re-persisting that result into a newer density observation.
    final matching = result.arrivalContext.where(
      (e) =>
          e.queryKey == queryKey &&
          e.centerLat == result.centerLat &&
          e.centerLng == result.centerLng &&
          e.coveredM == result.coveredM &&
          e.partial == result.partial &&
          e.capReachM == result.capReachM,
    );
    final fetchedAt = matching.isEmpty
        ? now
        : matching.first.fetchedAt.millisecondsSinceEpoch;
    final cell = cellIdFor(lat, lng);
    await DatabaseHelper().writeAs(userId, (txn) async {
      await txn.rawInsert(
        'INSERT OR REPLACE INTO $_table (cell_id, query_key, center_lat, '
        'center_lng, covered_m, partial, merchants_json, fetched_at, '
        'last_accessed_at, cap_reach_m) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)',
        [
          cell,
          queryKey,
          result.centerLat,
          result.centerLng,
          result.coveredM,
          result.partial ? 1 : 0,
          jsonEncode([
            for (final m in result.merchants)
              {
                'id': m.id,
                'name': m.name,
                'category': m.category,
                'type': m.placeType,
                'status': m.businessStatus,
                'lat': m.lat,
                'lng': m.lng,
              },
          ]),
          fetchedAt,
          now,
          result.capReachM,
        ],
      );
      await txn.rawDelete(
        'DELETE FROM $_table WHERE rowid IN (SELECT rowid FROM $_table WHERE cell_id = ? ORDER BY last_accessed_at DESC, rowid DESC LIMIT -1 OFFSET ?)',
        [cell, maxFootprintsPerCell],
      );
    });
    await evictTo(maxCells);
  }

  Future<void> evictTo(int keepCells) async {
    final db = await DatabaseHelper().database;
    await db.rawDelete(
      'DELETE FROM $_table WHERE cell_id NOT IN (SELECT cell_id FROM $_table GROUP BY cell_id ORDER BY MAX(last_accessed_at) DESC LIMIT ?)',
      [keepCells],
    );
  }
}
