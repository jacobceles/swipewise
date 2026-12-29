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
    // v1 (1.0.25–1.0.27), v2 (1.0.28), v3 (1.0.29–1.0.30), v4 (1.0.31–1.0.32), v5 (1.0.33), v6
    // (1.0.34–1.0.43), v7 (1.0.44), v8 (1.0.45–1.0.46), v9 (1.0.47–1.0.49), v10
    // (1.0.50–1.0.56) and v11 (1.0.57–1.0.62) shipped; onUpgrade migrates them.
    12,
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
        createAuthorization(db)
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
                legacy_code TEXT,
                registration_detail TEXT
            )""",
        )
        createAttempts(db)
        createOutbox(db)
        createReceipts(db)
        createUploadOutcome(db)
        createHealthCheck(db)
        createRegistrationCounters(db)
    }

    // One row per counted registration event (DiagnosticsController.countRegistration);
    // generation-scoped content like health_events, deleted when packaged or revoked.
    private fun createRegistrationCounters(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE registration_counters (id INTEGER PRIMARY KEY, generation INTEGER NOT NULL, captured_at INTEGER NOT NULL, kind TEXT NOT NULL)")
    }

    // When the last daily health check was acknowledged (wall-clock ms). Not consent
    // state and not content: revocation and Delete sent reports leave it alone.
    private fun createHealthCheck(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE health_check (id INTEGER PRIMARY KEY CHECK(id=1), sent_at INTEGER NOT NULL)")
    }

    private fun createAuthorization(db: SQLiteDatabase) {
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
    }

    private fun createOutbox(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE outbox (
                report_id TEXT PRIMARY KEY, generation INTEGER NOT NULL, captured_at INTEGER NOT NULL,
                payload BLOB NOT NULL, expires_at INTEGER NOT NULL, attempt_count INTEGER NOT NULL DEFAULT 0,
                one_shot INTEGER NOT NULL DEFAULT 0, one_shot_disclosure INTEGER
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
                boot INTEGER, deadline_elapsed INTEGER, posted_at INTEGER, departure TEXT, stay TEXT,
                healed INTEGER, fence_key TEXT, unalerted_stay TEXT,
                app_build INTEGER, policy_version INTEGER, buzz TEXT,
                arrival_proof TEXT, steps_readable INTEGER, activity_silent INTEGER, rolled_in INTEGER,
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
     *
     * v2 → v3: drops 1.0.28's `reconfirm` flag (the update prompt is gone). An install
     * still waiting on it is on and unconfirmed, which the app confirms at start. Also
     * deletes attempts of earlier generations, which no upload sends.
     *
     * v3 → v4: adds the health-check table; the first check is then due at once.
     *
     * v4 → v5: adds health_events.registration_detail, the last registration's buckets
     * (DiagnosticsReport.RegistrationHealth wire JSON); existing rows have none.
     *
     * v5 → v6: adds the empty registration_counters table.
     *
     * v6 → v7: adds attempts.posted_at (wall time an alert was posted) and departure (its
     * DiagnosticsReport.CarSpeedGap); existing rows have neither.
     *
     * v7 → v8: adds attempts.stay (a posted alert's DiagnosticsReport.Stay).
     *
     * v8 → v9: adds attempts.healed (a posted alert withdrawn at car speed: 1, or not: 0),
     * fence_key (a one-way hash of an unalerted attempt's store-area id, kept only until its
     * stay is seen and never sent) and unalerted_stay (that stay's DiagnosticsReport.Stay).
     *
     * v9 → v10: adds attempts.app_build and policy_version, the version that recorded each
     * attempt. Existing rows don't say: they get the last build that recorded none (1.0.49),
     * so a report from build 64 or later is exact and an earlier one is "that build or older".
     *
     * v10 → v11: adds attempts.buzz (how a silent alert's buzz ended, DiagnosticsReport.Buzz).
     *
     * v11 → v12: adds attempts.arrival_proof (DiagnosticsReport.ArrivalProof), steps_readable,
     * activity_silent and rolled_in (1, 0 or not known); existing rows have none.
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("DROP TABLE feedback")
            db.execSQL("DROP TABLE retention_clock")
            db.execSQL("DROP TABLE transmission_budget")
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
                "INSERT INTO outbox (report_id, generation, captured_at, payload, expires_at, one_shot, one_shot_disclosure) " +
                    "SELECT report_id, generation, captured_at, payload, expires_at, one_shot, one_shot_disclosure " +
                    "FROM outbox_v1 WHERE payload IS NOT NULL AND expires_at IS NOT NULL",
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
        if (oldVersion == 2) {
            db.execSQL("ALTER TABLE authorization RENAME TO authorization_v2")
            createAuthorization(db)
            db.execSQL(
                "INSERT INTO authorization (id, preference, disclosure_version, eligible_version, origin, signed_out, generation) " +
                    "SELECT id, preference, disclosure_version, eligible_version, origin, signed_out, generation FROM authorization_v2",
            )
            db.execSQL("DROP TABLE authorization_v2")
        }
        if (oldVersion < 3) {
            db.execSQL("DELETE FROM attempts WHERE generation <> (SELECT generation FROM authorization WHERE id=1)")
            db.execSQL("DELETE FROM attempt_events WHERE attempt_id NOT IN (SELECT id FROM attempts)")
        }
        if (oldVersion < 4) createHealthCheck(db)
        if (oldVersion < 5) db.execSQL("ALTER TABLE health_events ADD COLUMN registration_detail TEXT")
        if (oldVersion < 6) createRegistrationCounters(db)
        if (oldVersion < 7) {
            db.execSQL("ALTER TABLE attempts ADD COLUMN posted_at INTEGER")
            db.execSQL("ALTER TABLE attempts ADD COLUMN departure TEXT")
        }
        if (oldVersion < 8) db.execSQL("ALTER TABLE attempts ADD COLUMN stay TEXT")
        if (oldVersion < 9) {
            db.execSQL("ALTER TABLE attempts ADD COLUMN healed INTEGER")
            db.execSQL("ALTER TABLE attempts ADD COLUMN fence_key TEXT")
            db.execSQL("ALTER TABLE attempts ADD COLUMN unalerted_stay TEXT")
        }
        if (oldVersion < 10) {
            db.execSQL("ALTER TABLE attempts ADD COLUMN app_build INTEGER")
            db.execSQL("ALTER TABLE attempts ADD COLUMN policy_version INTEGER")
            db.execSQL("UPDATE attempts SET app_build=63, policy_version=13")
        }
        if (oldVersion < 11) db.execSQL("ALTER TABLE attempts ADD COLUMN buzz TEXT")
        if (oldVersion < 12) {
            db.execSQL("ALTER TABLE attempts ADD COLUMN arrival_proof TEXT")
            for (column in listOf("steps_readable", "activity_silent", "rolled_in"))
                db.execSQL("ALTER TABLE attempts ADD COLUMN $column INTEGER")
        }
    }

    companion object {
        const val MAX_DATABASE_BYTES = 4L * 1024 * 1024
        const val MAX_CONTENT_USED_BYTES = 3L * 1024 * 1024
        // A receipt lives up to 93 days (48 h local + 90 d server + 1 h). Automatic
        // uploads make about 4 reports a day (one per 6-hour run): 372 receipts.
        // 752 is about twice that, for Send now, problem reports and splits. At
        // capacity, reject new content; never evict a live privacy receipt.
        const val MAX_RECEIPTS = 752
    }
}
