package com.appsoflife.swipewise

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The databases shipped to internal testers: v1 (1.0.25–1.0.27) and v2 (1.0.28). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticsMigrationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val file: File get() = File(context.noBackupFilesDir, "diagnostics-v1.db")

    /** The exact v1 schema as created by version 1 of DiagnosticsDatabase. */
    private fun createV1(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE authorization (id INTEGER PRIMARY KEY CHECK (id = 1), preference INTEGER,
            disclosure_version INTEGER NOT NULL DEFAULT 0, eligible_version INTEGER NOT NULL DEFAULT 0, origin TEXT,
            signed_out INTEGER NOT NULL DEFAULT 0, generation INTEGER NOT NULL DEFAULT 1)""")
        db.execSQL("INSERT INTO authorization (id) VALUES (1)")
        db.execSQL("""CREATE TABLE health_events (id INTEGER PRIMARY KEY, generation INTEGER NOT NULL,
            captured_at INTEGER NOT NULL, discovery TEXT NOT NULL, registration TEXT NOT NULL, cache TEXT NOT NULL,
            incomplete INTEGER NOT NULL, legacy_code TEXT)""")
        db.execSQL("CREATE TABLE attempt_counts (id INTEGER PRIMARY KEY, generation INTEGER NOT NULL, captured_at INTEGER NOT NULL, observed INTEGER NOT NULL, dropped INTEGER NOT NULL, dropped_events INTEGER NOT NULL DEFAULT 0, incomplete INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("""CREATE TABLE attempts (id INTEGER PRIMARY KEY, token INTEGER NOT NULL, generation INTEGER NOT NULL,
            captured_at INTEGER NOT NULL, summary TEXT NOT NULL, outcome TEXT NOT NULL, notification TEXT NOT NULL,
            incomplete INTEGER NOT NULL DEFAULT 0, dropped_events INTEGER NOT NULL DEFAULT 0, finished INTEGER NOT NULL DEFAULT 0,
            boot INTEGER, deadline_elapsed INTEGER, UNIQUE(token, generation))""")
        db.execSQL("""CREATE TABLE attempt_events (attempt_id INTEGER NOT NULL REFERENCES attempts(id) ON DELETE CASCADE,
            seq INTEGER NOT NULL, elapsed_ms INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY (attempt_id, seq))""")
        db.execSQL("CREATE TABLE feedback (id TEXT PRIMARY KEY, generation INTEGER NOT NULL, captured_at INTEGER NOT NULL)")
        db.execSQL("""CREATE TABLE outbox (report_id TEXT PRIMARY KEY, generation INTEGER NOT NULL, captured_at INTEGER NOT NULL,
            payload BLOB, expires_at INTEGER, lease_id TEXT, lease_boot INTEGER, lease_until_elapsed INTEGER,
            lease_until_wall INTEGER, lease_process TEXT, one_shot INTEGER NOT NULL DEFAULT 0, one_shot_disclosure INTEGER,
            send_requested INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("""CREATE TABLE receipts (report_id TEXT PRIMARY KEY, capability BLOB NOT NULL, retain_until INTEGER NOT NULL,
            delete_requested INTEGER NOT NULL DEFAULT 0, last_claim TEXT, server_expiry_seconds INTEGER,
            created_wall INTEGER, created_elapsed INTEGER, created_boot INTEGER, created_credit INTEGER)""")
        db.execSQL("""CREATE TABLE transmission_budget (id INTEGER PRIMARY KEY CHECK(id=1), window_start INTEGER NOT NULL,
            high_wall INTEGER NOT NULL, count INTEGER NOT NULL, boot INTEGER NOT NULL, boot_start_elapsed INTEGER NOT NULL)""")
        db.execSQL("CREATE TABLE retention_clock (id INTEGER PRIMARY KEY CHECK(id=1), high_wall INTEGER NOT NULL, boot INTEGER NOT NULL, boot_start_elapsed INTEGER NOT NULL, last_elapsed INTEGER NOT NULL, total_elapsed INTEGER NOT NULL)")
        db.version = 1
    }

    @Test fun `v1 database keeps every receipt and frozen report and drops lease bookkeeping`() {
        file.delete()
        val now = System.currentTimeMillis()
        val v1Report = requireNotNull(javaClass.getResourceAsStream("/diagnostics_protocol/v1/valid-report.json")).use { it.readBytes() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            createV1(db)
            db.execSQL("UPDATE authorization SET preference=1, disclosure_version=1, eligible_version=1, origin=?",
                arrayOf("https://diagnostics.example"))
            db.execSQL("INSERT INTO outbox (report_id, generation, captured_at, payload, expires_at, lease_id, send_requested) VALUES (?,1,?,?,?,?,1)",
                arrayOf<Any>("pending", now, v1Report, now + 60_000, "stale-lease"))
            db.execSQL("INSERT INTO receipts (report_id, capability, retain_until, last_claim, server_expiry_seconds, created_boot) VALUES (?,?,?,?,?,?)",
                arrayOf<Any>("pending", ByteArray(32), now + 1_000_000, "lease", 2_000_000_000, 3))
            db.execSQL("INSERT INTO receipts (report_id, capability, retain_until, delete_requested) VALUES (?,?,?,1)",
                arrayOf<Any>("sent-delete", ByteArray(32) { 1 }, now + 1_000_000))
            db.execSQL("INSERT INTO transmission_budget VALUES (1, ?, ?, 8, 3, 0)", arrayOf<Any>(now, now + 99_999_999))
            db.execSQL("INSERT INTO retention_clock VALUES (1, ?, 3, 0, 0, 0)", arrayOf<Any>(now))
        }
        val database = DiagnosticsDatabase(context)
        try {
            val db = database.writableDatabase
            assertEquals(12, db.version)
            val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null)
                .use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
            assertTrue(tables.containsAll(setOf("outbox", "receipts", "upload_outcome")))
            assertTrue(tables.none { it in setOf("feedback", "retention_clock", "transmission_budget", "budget_claims",
                "outbox_v1", "receipts_v1") })
            fun columns(table: String) = db.rawQuery("PRAGMA table_info($table)", null)
                .use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            assertEquals(listOf("report_id", "generation", "captured_at", "payload", "expires_at", "attempt_count",
                "one_shot", "one_shot_disclosure"), columns("outbox"))
            assertEquals(listOf("report_id", "capability", "retain_until", "delete_requested", "sent"), columns("receipts"))
            assertEquals(listOf("id", "preference", "disclosure_version", "eligible_version", "origin", "signed_out",
                "generation"), columns("authorization"))
            db.rawQuery("SELECT payload, attempt_count FROM outbox WHERE report_id='pending'", null).use {
                assertTrue(it.moveToFirst())
                assertArrayEquals(v1Report, it.getBlob(0)) // v1 bytes stay sendable: the server still accepts v1
                assertEquals(1, it.getInt(1))
            }
            db.rawQuery("SELECT report_id, sent, delete_requested FROM receipts ORDER BY report_id", null).use {
                assertTrue(it.moveToNext()); assertEquals("pending", it.getString(0)); assertEquals(1, it.getInt(1))
                assertTrue(it.moveToNext()); assertEquals("sent-delete", it.getString(0)); assertEquals(0, it.getInt(1)); assertEquals(1, it.getInt(2))
            }
            // The old budget and its anti-tamper high-water mark are gone: it sends.
            val controller = DiagnosticsController(database, "https://diagnostics.example", Executor { it.run() })
            val state = controller.getState()
            assertEquals(1, state.pendingAttempts)
            assertEquals(1, state.pendingReports)
            assertEquals("pending", requireNotNull(controller.claimNextReport()).reportId)
        } finally {
            database.close()
        }
    }

    /** The exact authorization table of v2 (1.0.28); its other tables are as in v3. */
    private fun createV2(db: SQLiteDatabase) {
        createV1(db)
        db.execSQL("DROP TABLE authorization")
        db.execSQL("""CREATE TABLE authorization (id INTEGER PRIMARY KEY CHECK (id = 1), preference INTEGER,
            disclosure_version INTEGER NOT NULL DEFAULT 0, eligible_version INTEGER NOT NULL DEFAULT 0, origin TEXT,
            signed_out INTEGER NOT NULL DEFAULT 0, generation INTEGER NOT NULL DEFAULT 1,
            reconfirm INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("INSERT INTO authorization (id) VALUES (1)")
        listOf("feedback", "retention_clock", "transmission_budget", "outbox", "receipts").forEach { db.execSQL("DROP TABLE $it") }
        db.execSQL("""CREATE TABLE outbox (report_id TEXT PRIMARY KEY, generation INTEGER NOT NULL, captured_at INTEGER NOT NULL,
            payload BLOB NOT NULL, expires_at INTEGER NOT NULL, attempt_count INTEGER NOT NULL DEFAULT 0,
            one_shot INTEGER NOT NULL DEFAULT 0, one_shot_disclosure INTEGER)""")
        db.execSQL("""CREATE TABLE receipts (report_id TEXT PRIMARY KEY, capability BLOB NOT NULL,
            retain_until INTEGER NOT NULL, delete_requested INTEGER NOT NULL DEFAULT 0, sent INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("""CREATE TABLE upload_outcome (id INTEGER PRIMARY KEY CHECK(id=1), state TEXT NOT NULL,
            finished_at INTEGER NOT NULL, failure_reason TEXT)""")
        db.version = 2
    }

    /** 1.0.28 asked a confirmed-v1 user to reconfirm; that prompt is gone, so the app confirms on start. */
    @Test fun `v2 install waiting on the removed reconfirm prompt drops the flag and keeps its choice`() {
        file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            createV2(db)
            // What 1.0.28's bump left behind: on, version 2 shown, not confirmed, reconfirm pending.
            db.execSQL("UPDATE authorization SET preference=1, disclosure_version=2, eligible_version=0, origin=?, " +
                "generation=7, reconfirm=1", arrayOf("https://diagnostics.example"))
            // Rows of an older generation no upload would ever send, and one current row.
            listOf(5L to 1L, 6L to 2L, 7L to 3L).forEach { (generation, token) ->
                db.execSQL("INSERT INTO attempts (id, token, generation, captured_at, summary, outcome, notification, finished) " +
                    "VALUES (?,?,?,?,'{}','verified','not_attempted',1)", arrayOf<Any>(token, token, generation, System.currentTimeMillis()))
                db.execSQL("INSERT INTO attempt_events (attempt_id, seq, elapsed_ms, payload) VALUES (?,0,0,'{}')", arrayOf<Any>(token))
            }
        }
        val database = DiagnosticsDatabase(context)
        try {
            val db = database.writableDatabase
            assertEquals(12, db.version)
            val columns = db.rawQuery("PRAGMA table_info(authorization)", null)
                .use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            assertEquals(listOf("id", "preference", "disclosure_version", "eligible_version", "origin", "signed_out",
                "generation"), columns)
            fun ids(sql: String) = db.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
            assertEquals(listOf(3L), ids("SELECT token FROM attempts"))
            assertEquals(listOf(3L), ids("SELECT attempt_id FROM attempt_events"))
            val controller = DiagnosticsController(database, "https://diagnostics.example", Executor { it.run() })
            val state = controller.configure(2, "https://diagnostics.example", DiagnosticsController.DisclosureAction.NONE)
            assertTrue(state.sharingPreference)
            assertTrue(state.disclosureRequired) // startDiagnostics confirms this silently
            val confirmed = controller.configure(2, "https://diagnostics.example", DiagnosticsController.DisclosureAction.CONTINUE_WITH)
            assertTrue(confirmed.effectiveCollection)
            assertEquals("none", confirmed.blockedReason)
        } finally {
            database.close()
        }
    }

    /** v3 (1.0.29–1.0.30) is the current schema without the health-check table. */
    @Test fun `v3 database gains an empty health-check table and keeps everything else`() {
        file.delete()
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            db.execSQL("INSERT INTO receipts (report_id, capability, retain_until, sent) VALUES ('kept', ?, 1, 1)", arrayOf<Any>(ByteArray(32)))
            db.execSQL("DROP TABLE health_check")
            oldHealthEvents(db)
            db.execSQL("DROP TABLE registration_counters")
            oldAttempts(db)
            db.version = 3
        }
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            assertEquals(12, db.version)
            assertEquals(listOf("id", "sent_at"), db.rawQuery("PRAGMA table_info(health_check)", null)
                .use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } })
            assertEquals(0, db.rawQuery("SELECT COUNT(*) FROM health_check", null).use { it.moveToFirst(); it.getInt(0) })
            assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM receipts WHERE report_id='kept'", null).use { it.moveToFirst(); it.getInt(0) })
            // A health check is due at once after the update.
            assertTrue(DiagnosticsController(database, "https://diagnostics.example", Executor { it.run() }).healthCheckDue())
        }
    }

    /** attempts as v1–v6 created it, before posted_at and departure. */
    private fun oldAttempts(db: SQLiteDatabase) {
        db.execSQL("DROP TABLE attempt_events")
        db.execSQL("DROP TABLE attempts")
        db.execSQL("""CREATE TABLE attempts (
            id INTEGER PRIMARY KEY, token INTEGER NOT NULL, generation INTEGER NOT NULL,
            captured_at INTEGER NOT NULL, summary TEXT NOT NULL, outcome TEXT NOT NULL,
            notification TEXT NOT NULL, incomplete INTEGER NOT NULL DEFAULT 0,
            dropped_events INTEGER NOT NULL DEFAULT 0, finished INTEGER NOT NULL DEFAULT 0,
            boot INTEGER, deadline_elapsed INTEGER,
            UNIQUE(token, generation))""")
        db.execSQL("""CREATE TABLE attempt_events (
            attempt_id INTEGER NOT NULL REFERENCES attempts(id) ON DELETE CASCADE,
            seq INTEGER NOT NULL, elapsed_ms INTEGER NOT NULL, payload TEXT NOT NULL,
            PRIMARY KEY (attempt_id, seq))""")
    }

    /** v11 (1.0.57–1.0.62) is the current schema without the policy 18 columns. */
    @Test fun `v11 database keeps its attempts and gains empty arrival columns`() {
        file.delete()
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            oldAttempts(db)
            for (column in listOf("posted_at INTEGER", "departure TEXT", "stay TEXT", "healed INTEGER", "fence_key TEXT",
                "unalerted_stay TEXT", "app_build INTEGER", "policy_version INTEGER", "buzz TEXT")) {
                db.execSQL("ALTER TABLE attempts ADD COLUMN $column")
            }
            db.execSQL("INSERT INTO attempts (token, generation, captured_at, summary, outcome, notification, finished, " +
                "app_build, policy_version, buzz) VALUES (7, 1, 1, '{}', 'verified', 'submitted', 1, 76, 17, 'buzzed')")
            db.version = 11
        }
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            assertEquals(12, db.version)
            db.rawQuery("SELECT buzz, arrival_proof, steps_readable, activity_silent, rolled_in FROM attempts", null).use {
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                assertEquals("buzzed", it.getString(0))
                for (column in 1..4) assertTrue(it.isNull(column))
            }
        }
    }

    /** v10 (1.0.50–1.0.56) is the current schema without attempts.buzz. */
    @Test fun `v10 database keeps its attempts and gains an empty buzz column`() {
        file.delete()
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            oldAttempts(db)
            for (column in listOf("posted_at INTEGER", "departure TEXT", "stay TEXT", "healed INTEGER", "fence_key TEXT",
                "unalerted_stay TEXT", "app_build INTEGER", "policy_version INTEGER")) {
                db.execSQL("ALTER TABLE attempts ADD COLUMN $column")
            }
            db.execSQL("INSERT INTO attempts (token, generation, captured_at, summary, outcome, notification, finished, healed, " +
                "app_build, policy_version) VALUES (7, 1, 1, '{}', 'verified', 'submitted', 1, 1, 70, 15)")
            db.version = 10
        }
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            assertEquals(12, db.version)
            db.rawQuery("SELECT token, healed, app_build, policy_version, buzz FROM attempts", null).use {
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                assertEquals(listOf(7, 1, 70, 15), (0..3).map(it::getInt))
                assertTrue(it.isNull(4))
            }
        }
    }

    /** v9 (1.0.47–1.0.49) is the current schema without the version that recorded each attempt. */
    @Test fun `v9 attempts are attributed to the last build that did not record its version`() {
        file.delete()
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            oldAttempts(db)
            for (column in listOf("posted_at INTEGER", "departure TEXT", "stay TEXT", "healed INTEGER", "fence_key TEXT", "unalerted_stay TEXT")) {
                db.execSQL("ALTER TABLE attempts ADD COLUMN $column")
            }
            db.execSQL("INSERT INTO attempts (token, generation, captured_at, summary, outcome, notification, finished) " +
                "VALUES (7, 1, 1, '{}', 'verified', 'submitted', 1)")
            db.version = 9
        }
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            assertEquals(12, db.version)
            db.rawQuery("SELECT token, app_build, policy_version FROM attempts", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(listOf(7, 63, 13), listOf(it.getInt(0), it.getInt(1), it.getInt(2)))
            }
        }
    }

    /** v8 (1.0.45–1.0.46) is the current schema without the policy 12 columns. */
    @Test fun `v8 database keeps its attempts and gains empty healed, fence key and unalerted stay columns`() {
        file.delete()
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            oldAttempts(db)
            db.execSQL("ALTER TABLE attempts ADD COLUMN posted_at INTEGER")
            db.execSQL("ALTER TABLE attempts ADD COLUMN departure TEXT")
            db.execSQL("ALTER TABLE attempts ADD COLUMN stay TEXT")
            db.execSQL("INSERT INTO attempts (token, generation, captured_at, summary, outcome, notification, finished, stay) " +
                "VALUES (7, 1, 1, '{}', 'verified', 'submitted', 1, 'm1_3')")
            db.version = 8
        }
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            assertEquals(12, db.version)
            db.rawQuery("SELECT stay, healed, fence_key, unalerted_stay FROM attempts", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("m1_3", it.getString(0))
                assertTrue(it.isNull(1) && it.isNull(2) && it.isNull(3))
            }
        }
    }

    /** v7 (1.0.44) is the current schema without attempts.stay. */
    @Test fun `v7 database keeps its attempts and gains an empty stay column`() {
        file.delete()
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            oldAttempts(db)
            db.execSQL("ALTER TABLE attempts ADD COLUMN posted_at INTEGER")
            db.execSQL("ALTER TABLE attempts ADD COLUMN departure TEXT")
            db.execSQL("INSERT INTO attempts (token, generation, captured_at, summary, outcome, notification, finished, departure) " +
                "VALUES (7, 1, 1, '{}', 'verified', 'submitted', 1, 's0_60')")
            db.version = 7
        }
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            assertEquals(12, db.version)
            db.rawQuery("SELECT departure, stay FROM attempts", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("s0_60", it.getString(0))
                assertTrue(it.isNull(1))
            }
        }
    }

    /** v6 (1.0.34–1.0.43) is the current schema without the alert departure columns. */
    @Test fun `v6 database keeps its attempts and gains empty departure columns`() {
        file.delete()
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            oldAttempts(db)
            db.execSQL("INSERT INTO attempts (token, generation, captured_at, summary, outcome, notification, finished) " +
                "VALUES (7, 1, 1, '{}', 'verified', 'submitted', 1)")
            db.version = 6
        }
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            assertEquals(12, db.version)
            db.rawQuery("SELECT token, posted_at, departure FROM attempts", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(7L, it.getLong(0))
                assertTrue(it.isNull(1))
                assertTrue(it.isNull(2))
            }
        }
    }

    /** health_events as v1–v4 created it, before the registration detail column. */
    private fun oldHealthEvents(db: SQLiteDatabase) {
        db.execSQL("DROP TABLE health_events")
        db.execSQL("""CREATE TABLE health_events (id INTEGER PRIMARY KEY, generation INTEGER NOT NULL,
            captured_at INTEGER NOT NULL, discovery TEXT NOT NULL, registration TEXT NOT NULL, cache TEXT NOT NULL,
            incomplete INTEGER NOT NULL, legacy_code TEXT)""")
    }

    /** v4 (1.0.31–1.0.32) is the current schema without the registration detail column. */
    @Test fun `v4 database keeps its health summary and gains an empty registration detail`() {
        file.delete()
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            oldHealthEvents(db)
            db.execSQL("DROP TABLE registration_counters")
            db.execSQL("INSERT INTO health_events (generation, captured_at, discovery, registration, cache, incomplete) " +
                "VALUES (1, 1, 'available', 'registered', 'hit', 0)")
            oldAttempts(db)
            db.version = 4
        }
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            assertEquals(12, db.version)
            db.rawQuery("SELECT discovery, registration_detail FROM health_events", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("available", it.getString(0))
                assertTrue(it.isNull(1))
            }
        }
    }

    /** v5 (1.0.33) is the current schema without the registration counters. */
    @Test fun `v5 database keeps its content and gains an empty registration counter table`() {
        file.delete()
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            db.execSQL("DROP TABLE registration_counters")
            db.execSQL("INSERT INTO health_events (generation, captured_at, discovery, registration, cache, incomplete, " +
                "registration_detail) VALUES (1, 1, 'available', 'registered', 'hit', 0, '{\"registrationOutcome\":\"ok_cache\"}')")
            oldAttempts(db)
            db.version = 5
        }
        DiagnosticsDatabase(context).use { database ->
            val db = database.writableDatabase
            assertEquals(12, db.version)
            assertEquals(listOf("id", "generation", "captured_at", "kind"),
                db.rawQuery("PRAGMA table_info(registration_counters)", null)
                    .use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } })
            assertEquals(0, db.rawQuery("SELECT COUNT(*) FROM registration_counters", null).use { it.moveToFirst(); it.getInt(0) })
            db.rawQuery("SELECT registration_detail FROM health_events", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("{\"registrationOutcome\":\"ok_cache\"}", it.getString(0))
            }
        }
    }

    @Test fun `v2 install with sharing off stays off`() {
        file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            createV2(db)
            db.execSQL("UPDATE authorization SET preference=0, disclosure_version=2, eligible_version=2, origin=?",
                arrayOf("https://diagnostics.example"))
        }
        val database = DiagnosticsDatabase(context)
        try {
            val controller = DiagnosticsController(database, "https://diagnostics.example", Executor { it.run() })
            val state = controller.configure(2, "https://diagnostics.example", DiagnosticsController.DisclosureAction.NONE)
            assertFalse(state.sharingPreference)
            assertEquals("off", state.blockedReason)
        } finally {
            database.close()
        }
    }
}
