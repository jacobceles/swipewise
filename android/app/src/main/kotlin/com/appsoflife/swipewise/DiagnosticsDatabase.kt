package com.appsoflife.swipewise

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/** Private to the observer; never used as operational arrival state. */
internal class DiagnosticsDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    File(context.noBackupFilesDir, "diagnostics-v1.db").absolutePath,
    null,
    // Never shipped before v1; add a real migration with the first schema change after release.
    1,
    { throw SQLiteException("Diagnostics database corrupt") },
) {
    internal val appContext = context.applicationContext
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        // No WAL: one SQLite connection, and DELETE removes the rollback journal
        // after each successful transaction. Existing oversized DBs are not deleted.
        db.rawQuery("PRAGMA journal_mode=DELETE", null).use {
            check(it.moveToFirst() && it.getString(0).equals("delete", ignoreCase = true))
        }
        db.rawQuery("PRAGMA journal_size_limit=0", null).use { it.moveToFirst() }
        db.rawQuery("PRAGMA cache_size=-512", null).use { it.moveToFirst() }
        db.maximumSize = MAX_DATABASE_BYTES
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE authorization (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                preference INTEGER,
                disclosure_version INTEGER NOT NULL DEFAULT 0,
                eligible_version INTEGER NOT NULL DEFAULT 0,
                origin TEXT,
                signed_out INTEGER NOT NULL DEFAULT 0,
                generation INTEGER NOT NULL DEFAULT 1
            )""",
        )
        db.execSQL("INSERT INTO authorization (id) VALUES (1)")
        db.execSQL(
            """CREATE TABLE health_events (
                id INTEGER PRIMARY KEY,
                generation INTEGER NOT NULL,
                captured_at INTEGER NOT NULL,
                discovery TEXT NOT NULL,
                registration TEXT NOT NULL,
                cache TEXT NOT NULL,
                incomplete INTEGER NOT NULL,
                legacy_code TEXT
            )""",
        )
        createAttempts(db)
        db.execSQL("CREATE TABLE feedback (id TEXT PRIMARY KEY, generation INTEGER NOT NULL, captured_at INTEGER NOT NULL)")
        db.execSQL(
            """CREATE TABLE outbox (
                report_id TEXT PRIMARY KEY, generation INTEGER NOT NULL, captured_at INTEGER NOT NULL,
                payload BLOB, expires_at INTEGER,
                lease_id TEXT, lease_boot INTEGER, lease_until_elapsed INTEGER, lease_until_wall INTEGER, lease_process TEXT,
                one_shot INTEGER NOT NULL DEFAULT 0, one_shot_disclosure INTEGER, send_requested INTEGER NOT NULL DEFAULT 0
            )""",
        )
        // Receipts deliberately have no cascading relationship to disposable content.
        db.execSQL(
            """CREATE TABLE receipts (
                report_id TEXT PRIMARY KEY, capability BLOB NOT NULL,
                retain_until INTEGER NOT NULL, delete_requested INTEGER NOT NULL DEFAULT 0,
                last_claim TEXT, server_expiry_seconds INTEGER,
                created_wall INTEGER, created_elapsed INTEGER, created_boot INTEGER, created_credit INTEGER
            )""",
        )
        createBudget(db)
        createRetentionClock(db)
    }

    private fun createBudget(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE transmission_budget (
                id INTEGER PRIMARY KEY CHECK(id=1), window_start INTEGER NOT NULL,
                high_wall INTEGER NOT NULL, count INTEGER NOT NULL,
                boot INTEGER NOT NULL, boot_start_elapsed INTEGER NOT NULL
            )""",
        )
    }

    private fun createRetentionClock(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE retention_clock (id INTEGER PRIMARY KEY CHECK(id=1), high_wall INTEGER NOT NULL, boot INTEGER NOT NULL, boot_start_elapsed INTEGER NOT NULL, last_elapsed INTEGER NOT NULL, total_elapsed INTEGER NOT NULL)")
    }

    // Several bounded time-window rows per generation; see DiagnosticsController.countRow.
    private fun createAttemptCounts(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE attempt_counts (id INTEGER PRIMARY KEY, generation INTEGER NOT NULL, captured_at INTEGER NOT NULL, observed INTEGER NOT NULL, dropped INTEGER NOT NULL, dropped_events INTEGER NOT NULL DEFAULT 0, incomplete INTEGER NOT NULL DEFAULT 0)")
    }

    private fun createAttempts(db: SQLiteDatabase) {
        createAttemptCounts(db)
        db.execSQL(
            """CREATE TABLE attempts (
                id INTEGER PRIMARY KEY, token INTEGER NOT NULL, generation INTEGER NOT NULL,
                captured_at INTEGER NOT NULL, summary TEXT NOT NULL, outcome TEXT NOT NULL,
                notification TEXT NOT NULL, incomplete INTEGER NOT NULL DEFAULT 0,
                dropped_events INTEGER NOT NULL DEFAULT 0, finished INTEGER NOT NULL DEFAULT 0,
                boot INTEGER, deadline_elapsed INTEGER,
                UNIQUE(token, generation)
            )""",
        )
        db.execSQL(
            """CREATE TABLE attempt_events (
                attempt_id INTEGER NOT NULL REFERENCES attempts(id) ON DELETE CASCADE,
                seq INTEGER NOT NULL, elapsed_ms INTEGER NOT NULL, payload TEXT NOT NULL,
                PRIMARY KEY (attempt_id, seq)
            )""",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported diagnostics database upgrade")
    }

    companion object {
        const val MAX_DATABASE_BYTES = 4L * 1024 * 1024
        const val MAX_CONTENT_USED_BYTES = 3L * 1024 * 1024
        // 8/day over 93 rounded-up retention days (48 h local + 90 d server + 1 h)
        // plus 8 frozen-but-unclaimed. At capacity, reject new content; never
        // evict a live privacy receipt.
        const val MAX_RECEIPTS = 752
    }
}
