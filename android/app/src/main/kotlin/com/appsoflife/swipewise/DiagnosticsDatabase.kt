package com.appsoflife.swipewise

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import org.json.JSONObject

/** Private to the observer; never used as operational arrival state. */
internal class DiagnosticsDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    File(context.noBackupFilesDir, "diagnostics-v1.db").absolutePath,
    null,
    // v1 shipped to internal testers (1.0.25–1.0.27); onUpgrade migrates it.
    2,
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
                generation INTEGER NOT NULL DEFAULT 1,
                reconfirm INTEGER NOT NULL DEFAULT 0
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
        createOutbox(db)
        createReceipts(db)
        createBudget(db)
        createUploadOutcome(db)
    }

    private fun createOutbox(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE outbox (
                report_id TEXT PRIMARY KEY, generation INTEGER NOT NULL, captured_at INTEGER NOT NULL,
                payload BLOB NOT NULL, expires_at INTEGER NOT NULL, attempt_count INTEGER NOT NULL DEFAULT 0,
                one_shot INTEGER NOT NULL DEFAULT 0, one_shot_disclosure INTEGER, batch_id TEXT NOT NULL
            )""",
        )
    }

    // Receipts deliberately have no cascading relationship to disposable content.
    // sent=1 from the first transmission claim on: the server may hold the report.
    private fun createReceipts(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE receipts (
                report_id TEXT PRIMARY KEY, capability BLOB NOT NULL,
                retain_until INTEGER NOT NULL, delete_requested INTEGER NOT NULL DEFAULT 0,
                sent INTEGER NOT NULL DEFAULT 0
            )""",
        )
    }

    /**
     * One row per upload batch transmitted, at its first claim's wall-clock time. A
     * batch is every report packaged while it is unsent (outbox.batch_id), so a split
     * upload and its retries cost one unit.
     */
    private fun createBudget(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE budget_claims (batch_id TEXT PRIMARY KEY, claimed_at INTEGER NOT NULL)")
    }

    private fun createUploadOutcome(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE upload_outcome (
                id INTEGER PRIMARY KEY CHECK(id=1), state TEXT NOT NULL,
                finished_at INTEGER NOT NULL, failure_reason TEXT
            )""",
        )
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

    /**
     * v1 → v2: drops lease, boot and retention-clock bookkeeping. Keeps every receipt
     * (deletion capabilities) and every frozen report, which v1 servers still accept.
     * Recreates tables rather than DROP COLUMN, which needs SQLite 3.35.
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE authorization ADD COLUMN reconfirm INTEGER NOT NULL DEFAULT 0")
            db.execSQL("DROP TABLE feedback")
            db.execSQL("DROP TABLE retention_clock")
            db.execSQL("DROP TABLE transmission_budget")
            createBudget(db)
            createUploadOutcome(db)
            db.execSQL("ALTER TABLE receipts RENAME TO receipts_v1")
            createReceipts(db)
            db.execSQL(
                "INSERT INTO receipts (report_id, capability, retain_until, delete_requested, sent) " +
                    "SELECT report_id, capability, retain_until, delete_requested, last_claim IS NOT NULL FROM receipts_v1",
            )
            db.execSQL("DROP TABLE receipts_v1")
            db.execSQL("ALTER TABLE outbox RENAME TO outbox_v1")
            createOutbox(db)
            db.execSQL(
                "INSERT INTO outbox (report_id, generation, captured_at, payload, expires_at, one_shot, one_shot_disclosure, batch_id) " +
                    "SELECT report_id, generation, captured_at, payload, expires_at, one_shot, one_shot_disclosure, ? " +
                    "FROM outbox_v1 WHERE payload IS NOT NULL AND expires_at IS NOT NULL",
                // Every unsent v1 report goes out as one upload.
                arrayOf(java.util.UUID.randomUUID().toString()),
            )
            db.execSQL("DROP TABLE outbox_v1")
            val counts = mutableMapOf<String, Int>()
            db.rawQuery("SELECT report_id, payload FROM outbox", null).use { c ->
                while (c.moveToNext()) {
                    counts[c.getString(0)] = JSONObject(String(c.getBlob(1), Charsets.UTF_8))
                        .getJSONObject("content").getJSONArray("attempts").length()
                }
            }
            counts.forEach { (id, n) ->
                db.execSQL("UPDATE outbox SET attempt_count=? WHERE report_id=?", arrayOf<Any>(n, id))
            }
        }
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
