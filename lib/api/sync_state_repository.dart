import 'dart:convert';

import 'package:crypto/crypto.dart';
import 'package:sqflite/sqflite.dart';

import 'database_helper.dart';

/// Owns the small ops tables that aren't really "data": sync run history and
/// per-service circuit breakers.
///
/// - `sync_runs` — per-run timing + outcome rows powering diagnostics.
/// - `api_circuit_breakers` — cross-isolate breaker state for external
///   APIs (Google Places, Sophtron, etc.).
///
/// Stateless; safe to instantiate per-use, but `DataRepository` keeps a
/// long-lived instance so callers don't allocate per call.
class SyncStateRepository {
  SyncStateRepository(this._dbHelper);
  final DatabaseHelper _dbHelper;

  // ───────────── sync_runs ─────────────

  /// Records the start of a sync run. Returns the `run_id` the caller
  /// passes to [finishSyncRun].
  Future<String> startSyncRun({
    required String userId,
    required String trigger, // 'foreground'
  }) async {
    final db = await _dbHelper.database;
    final runId = sha1
        .convert(
          utf8.encode('$userId|$trigger|${DateTime.now().toIso8601String()}'),
        )
        .toString()
        .substring(0, 16);
    await db.insert('sync_runs', {
      'run_id': runId,
      'user_id': userId,
      'trigger': trigger,
      'started_at': DateTime.now().millisecondsSinceEpoch,
    });
    await _pruneSyncRuns(db, userId);
    return runId;
  }

  Future<void> finishSyncRun({
    required String runId,
    required int memberCount,
    required int cardCount,
    required int txCount,
    required int errorCount,
    required String outcome, // 'ok' | 'failed' | 'partial' | 'cancelled'
    Map<String, dynamic>? membersJson,
  }) async {
    final db = await _dbHelper.database;
    await db.update(
      'sync_runs',
      {
        'ended_at': DateTime.now().millisecondsSinceEpoch,
        'member_count': memberCount,
        'card_count': cardCount,
        'tx_count': txCount,
        'error_count': errorCount,
        'outcome': outcome,
        'members_json': membersJson == null ? null : jsonEncode(membersJson),
      },
      where: 'run_id = ?',
      whereArgs: [runId],
    );
  }

  /// Bounds the per-user run history at 100 rows. Older runs are deleted
  /// on each fresh start.
  Future<void> _pruneSyncRuns(Database db, String userId) async {
    await db.rawDelete(
      '''
      DELETE FROM sync_runs
      WHERE user_id = ? AND run_id NOT IN (
        SELECT run_id FROM sync_runs
        WHERE user_id = ?
        ORDER BY started_at DESC
        LIMIT 100
      )
      ''',
      [userId, userId],
    );
  }

  // ───────────── circuit breaker ─────────────

  /// Returns the current breaker state for [service]. `openedUntil`
  /// non-null means the breaker is OPEN until that ms-epoch; callers
  /// should fast-fail instead of calling the upstream.
  Future<({int failureCount, int? openedUntil})> getCircuitBreaker(
    String service,
  ) async {
    final db = await _dbHelper.database;
    final rows = await db.query(
      'api_circuit_breakers',
      where: 'service = ?',
      whereArgs: [service],
      limit: 1,
    );
    if (rows.isEmpty) return (failureCount: 0, openedUntil: null);
    return (
      failureCount: (rows.first['failure_count'] as num).toInt(),
      openedUntil: (rows.first['opened_until'] as num?)?.toInt(),
    );
  }

  /// Increments the failure counter and, when [threshold] is hit, opens
  /// the breaker for [cooldown]. Returns the new state.
  Future<({int failureCount, int? openedUntil})> recordCircuitBreakerFailure(
    String service, {
    required int threshold,
    required Duration cooldown,
    DateTime? now,
  }) async {
    final db = await _dbHelper.database;
    final nowMs = (now ?? DateTime.now()).millisecondsSinceEpoch;
    return db.transaction((txn) async {
      final existing = await txn.query(
        'api_circuit_breakers',
        where: 'service = ?',
        whereArgs: [service],
        limit: 1,
      );
      final prevCount = existing.isEmpty
          ? 0
          : (existing.first['failure_count'] as num).toInt();
      final nextCount = prevCount + 1;
      int? openedUntil;
      if (nextCount >= threshold) {
        openedUntil = nowMs + cooldown.inMilliseconds;
      }
      await txn.insert('api_circuit_breakers', {
        'service': service,
        'failure_count': nextCount,
        'opened_until': openedUntil,
        'last_failure_at': nowMs,
      }, conflictAlgorithm: ConflictAlgorithm.replace);
      return (failureCount: nextCount, openedUntil: openedUntil);
    });
  }

  /// Resets the breaker — call on a successful upstream response.
  Future<void> resetCircuitBreaker(String service) async {
    final db = await _dbHelper.database;
    await db.delete(
      'api_circuit_breakers',
      where: 'service = ?',
      whereArgs: [service],
    );
  }
}
