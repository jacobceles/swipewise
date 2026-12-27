import 'dart:convert';

import 'package:sqflite/sqflite.dart';

import '../api/database_helper.dart';
import 'merchant.dart';
import 'merchant_search_provider.dart';

/// Bounded snapshots of coarse search footprints, never a fabricated coverage
/// circle spanning the union of unrelated searches or category selections.
///
/// A store disappears only when Google says it closed for good, or when the
/// list that told of it expires: a reply that leaves it out says nothing. Of
/// what several lists say about a store, the newest reply wins, by the order of
/// the replies ([_order]), never by the clock.
class TileCache {
  static const _expiry = Duration(days: 7);

  /// Which reply told of a store, and when, where a newer list of the same
  /// point took the store over. Absent: the list's own reply.
  static const _order = 'row', _toldAt = 'at';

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
    String queryKey,
  ) async {
    final db = await DatabaseHelper().database;
    final cells = neighborhoodCellIds(lat, lng);
    return db.query(
      _table,
      columns: ['rowid', '*'],
      where:
          'cell_id IN (${List.filled(cells.length, '?').join(',')}) '
          'AND query_key = ?',
      whereArgs: [...cells, queryKey],
      orderBy: 'rowid DESC',
    );
  }

  static int _oldest() =>
      DateTime.now().subtract(_expiry).millisecondsSinceEpoch;

  Future<NearbySearchResult?> read({
    required double lat,
    required double lng,
    String queryKey = '',
    bool allowDegraded = false,
  }) async {
    final rows = await _rows(lat, lng, queryKey);
    final oldest = _oldest();
    final valid = rows.where((r) => (r['fetched_at'] as int) >= oldest);
    Map<String, Object?>? selected;
    var bestLeft = edgeM;
    for (final r in valid) {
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
      for (final r in valid) {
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
    return NearbySearchResult(
      merchants: _merchants(rows, lat, lng, since: oldest),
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
    // Expired lists too: better than nothing where a search failed.
    final rows = await _rows(lat, lng, queryKey);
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

  static List<Map<String, dynamic>> _stores(Map<String, Object?> row) =>
      (jsonDecode(row['merchants_json'] as String) as List)
          .cast<Map<String, dynamic>>();

  /// The stores [rows] know, each as the newest reply described it. With
  /// [since], only those told of since then.
  List<NearbyMerchant> _merchants(
    List<Map<String, Object?>> rows,
    double lat,
    double lng, {
    int since = 0,
  }) {
    final newest = <String, (int, Map<String, dynamic>)>{};
    for (final r in rows) {
      for (final m in _stores(r)) {
        if ((m[_toldAt] ?? r['fetched_at']) as int < since) continue;
        final order = (m[_order] ?? r['rowid']) as int;
        final known = newest[m['id']];
        if (known == null || order > known.$1) {
          newest[m['id'] as String] = (order, m);
        }
      }
    }
    return [
      for (final (_, m) in newest.values)
        NearbyMerchant(
          id: m['id'] as String,
          name: m['name'] as String,
          category: m['category'] as String?,
          placeType: m['type'] as String?,
          businessStatus: m['status'] as String?,
          lat: (m['lat'] as num).toDouble(),
          lng: (m['lng'] as num).toDouble(),
          distanceMi:
              distanceMeters(
                lat,
                lng,
                (m['lat'] as num).toDouble(),
                (m['lng'] as num).toDouble(),
              ) /
              1609.34,
        ),
    ]..sort((a, b) => a.distanceMi.compareTo(b.distanceMi));
  }

  /// Saves the reply [result] and returns it with every store now known around
  /// here: what to show and to fence, as [read] would give it next time.
  ///
  /// Stores it says closed for good go from every list, whatever that list was
  /// looking for. A list saved for the same point is replaced, but its valid
  /// stores are taken over with their own age, and an incomplete reply keeps its
  /// coverage. Saves nothing when [userId] has left this phone meanwhile.
  Future<NearbySearchResult> write({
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
    final oldest = _oldest();
    final point = {
      'cell_id': cellIdFor(result.centerLat, result.centerLng),
      'query_key': queryKey,
      'center_lat': result.centerLat,
      'center_lng': result.centerLng,
    };
    final saved = await DatabaseHelper().writeAs(userId, (txn) async {
      if (result.closedIds.isNotEmpty) await _drop(txn, result.closedIds);
      final before = (await txn.query(
        _table,
        columns: ['rowid', '*'],
        where: point.keys.map((k) => '$k = ?').join(' AND '),
        whereArgs: [...point.values],
      )).firstOrNull;
      final claim =
          result.partial &&
              before != null &&
              before['partial'] == 0 &&
              (before['fetched_at'] as int) >= oldest
          ? before
          : null;
      final told = {for (final m in result.merchants) m.id};
      await txn.insert(_table, {
        ...point,
        'covered_m': claim?['covered_m'] ?? result.coveredM,
        'partial': claim == null && result.partial ? 1 : 0,
        'cap_reach_m': claim == null ? result.capReachM : claim['cap_reach_m'],
        'fetched_at': claim?['fetched_at'] ?? fetchedAt,
        'last_accessed_at': now,
        'merchants_json': jsonEncode([
          for (final m in result.merchants)
            {
              'id': m.id,
              'name': m.name,
              'category': m.category,
              'type': m.placeType,
              'status': m.businessStatus,
              'lat': m.lat,
              'lng': m.lng,
              // The list keeps its older time then.
              if (claim != null) _toldAt: fetchedAt,
            },
          if (before != null)
            for (final m in _stores(before))
              if (!told.contains(m['id']) &&
                  (m[_toldAt] ?? before['fetched_at']) as int >= oldest)
                {
                  ...m,
                  _toldAt: m[_toldAt] ?? before['fetched_at'],
                  _order: m[_order] ?? before['rowid'],
                },
        ]),
      }, conflictAlgorithm: ConflictAlgorithm.replace);
      // The oldest replies make room, so an older word never outlives a newer.
      await txn.rawDelete(
        'DELETE FROM $_table WHERE rowid IN (SELECT rowid FROM $_table WHERE cell_id = ? ORDER BY rowid DESC LIMIT -1 OFFSET ?)',
        [point['cell_id'], maxFootprintsPerCell],
      );
      await txn.rawDelete(
        'DELETE FROM $_table WHERE cell_id NOT IN (SELECT cell_id FROM $_table GROUP BY cell_id ORDER BY MAX(rowid) DESC LIMIT ?)',
        [maxCells],
      );
    });
    if (!saved) return result;
    final rows = await _rows(lat, lng, queryKey);
    return NearbySearchResult(
      merchants: _merchants(rows, lat, lng, since: oldest),
      centerLat: result.centerLat,
      centerLng: result.centerLng,
      coveredM: result.coveredM,
      partial: result.partial,
      capReachM: result.capReachM,
      arrivalContext: _context(rows),
      refinementRequests: result.refinementRequests,
      closedIds: result.closedIds,
    );
  }

  /// Takes the stores [ids] out of every saved list; the lists stay.
  Future<void> _drop(Transaction txn, Set<String> ids) async {
    final lists = await txn.query(
      _table,
      columns: ['rowid', 'merchants_json'],
      where: List.filled(
        ids.length,
        'instr(merchants_json, ?) > 0',
      ).join(' OR '),
      whereArgs: [for (final id in ids) jsonEncode(id)],
    );
    for (final r in lists) {
      await txn.update(
        _table,
        {
          'merchants_json': jsonEncode([
            for (final m in _stores(r))
              if (!ids.contains(m['id'])) m,
          ]),
        },
        where: 'rowid = ?',
        whereArgs: [r['rowid']],
      );
    }
  }
}
