package com.appsoflife.swipewise

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import android.os.SystemClock
import java.net.URI
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
import java.security.SecureRandom
import org.json.JSONArray
import org.json.JSONObject

/**
 * Synchronous control methods perform disk I/O and must run off the main thread.
 * All authorization changes and observer commits share this instance's lock.
 */
internal class DiagnosticsController internal constructor(
    private val database: DiagnosticsDatabase,
    private val expectedOrigin: String,
    private val writer: Executor,
    private val clock: ClaimClock = object : ClaimClock {
        override fun wall() = System.currentTimeMillis()
        override fun elapsed() = SystemClock.elapsedRealtime()
        override fun boot() = BootIdentity.getBootCount(database.appContext)
        override fun process() = PROCESS_ID
        override fun processStartElapsed() = PROCESS_START_ELAPSED
    },
    private val headerSource: () -> ReportHeader = { DiagnosticsEnvironment.capture(database.appContext) },
) {
    internal interface ClaimClock {
        fun wall(): Long
        fun elapsed(): Long
        fun boot(): Int
        fun process(): String
        fun processStartElapsed(): Long
    }
    enum class DisclosureAction { NONE, CONTINUE_WITH, CONTINUE_WITHOUT }
    enum class Discovery(val wire: String) { UNKNOWN("unknown"), AVAILABLE("available"), CACHE_ONLY("cache_only"), UNAVAILABLE("unavailable") }
    enum class Registration(val wire: String) { UNKNOWN("unknown"), REGISTERED("registered"), PARTIAL("partial"), UNAVAILABLE("unavailable") }
    enum class Cache(val wire: String) { UNKNOWN("unknown"), HIT("hit"), MISS("miss"), EXPIRED("expired") }

    data class State(
        val sharingPreference: Boolean,
        val disclosureRequired: Boolean,
        val effectiveCollection: Boolean,
        val blockedReason: String,
        val pendingReports: Int,
        val deletionReceipts: Int,
        val uploadStatus: String,
        val deletionStatus: String,
    ) {
        fun toMap(): Map<String, Any> = mapOf(
            "sharingPreference" to sharingPreference,
            "disclosureRequired" to disclosureRequired,
            "effectiveCollection" to effectiveCollection,
            "blockedReason" to blockedReason,
            "pendingReports" to pendingReports,
            "deletionReceipts" to deletionReceipts,
            "uploadStatus" to uploadStatus,
            "deletionStatus" to deletionStatus,
        )
    }

    private data class Authorization(
        val preference: Boolean?,
        val disclosure: Int,
        val eligible: Int,
        val origin: String?,
        val signedOut: Boolean,
        val generation: Long,
    )

    private val lock = Any()
    private val activeCalls = mutableMapOf<String, () -> Unit>()
    // DISABLED drops observations; UNKNOWN (not yet read from disk) queues them for the
    // writer to judge. Callers never wait for database access.
    private val activeGeneration = AtomicLong(UNKNOWN)
    // The generation the first committed-state read resolved; observations queued while
    // UNKNOWN belong to it. Written once, under the lock.
    private var bootGeneration = UNKNOWN
    private enum class DropKind { ATTEMPT, EVENT, HEALTH, NONE }
    // uncertainBegins: begins queued up to a rejected event may own it; outlives consumption.
    // In memory only: drops not yet flushed by a successful write are lost if the process dies.
    private data class Drops(
        val generation: Long, val attempts: Int = 0, val events: Int = 0, val health: Int = 0,
        val uncertainBegins: Long = 0,
    )
    private val rejected = AtomicReference(Drops(-1))
    private val queuedBegins = AtomicLong(0)

    private fun noteDrop(generation: Long, kind: DropKind) {
        if (kind == DropKind.NONE) return
        while (activeGeneration.get() == generation) {
            val current = rejected.get()
            val base = if (current.generation == generation) current else Drops(generation)
            val next = when (kind) {
                DropKind.ATTEMPT -> base.copy(attempts = (base.attempts + 1).coerceAtMost(65535))
                DropKind.EVENT -> base.copy(events = (base.events + 1).coerceAtMost(65535), uncertainBegins = queuedBegins.get())
                DropKind.HEALTH -> base.copy(health = (base.health + 1).coerceAtMost(65535))
                DropKind.NONE -> base
            }
            if (rejected.compareAndSet(current, next)) return
        }
    }

    /**
     * Counters are kept in rows spanning at most one hour, so a row expires by its
     * first count's age without taking later counts with it. Returns the row id.
     */
    private fun countRow(db: SQLiteDatabase, generation: Long, now: Long): Long {
        db.delete("attempt_counts", "captured_at < ? OR captured_at > ?",
            arrayOf((now - RETENTION_MS).toString(), now.toString()))
        db.rawQuery(
            "SELECT id FROM attempt_counts WHERE generation=? AND captured_at>? ORDER BY id DESC LIMIT 1",
            arrayOf(generation.toString(), (now - COUNT_ROW_MS).toString()),
        ).use { if (it.moveToFirst()) return it.getLong(0) }
        return db.insertOrThrow("attempt_counts", null, ContentValues().apply {
            put("generation", generation); put("captured_at", now); put("observed", 0); put("dropped", 0)
        })
    }

    private fun flushDrops(db: SQLiteDatabase, generation: Long): Drops? {
        val value = rejected.get().takeIf { it.generation == generation && (it.attempts > 0 || it.events > 0 || it.health > 0) }
            ?: return null
        val row = countRow(db, generation, clock.wall())
        db.execSQL(
            "UPDATE attempt_counts SET observed=MIN(65535,observed+?), dropped=MIN(65535,dropped+?), " +
                "dropped_events=MIN(65535,dropped_events+?), incomplete=1 WHERE id=?",
            arrayOf<Any>(value.attempts, value.attempts, value.events, row),
        )
        if (value.events > 0) {
            // A rejected event does not safely identify a retained attempt after
            // queueing races. Conservatively mark every current attempt incomplete.
            db.execSQL("UPDATE attempts SET incomplete=1 WHERE generation=?", arrayOf(generation))
        }
        return value
    }

    private fun consumeDrops(value: Drops?) {
        if (value == null) return
        while (true) {
            val current = rejected.get()
            if (current.generation != value.generation) return
            val next = current.copy(
                attempts = (current.attempts - value.attempts).coerceAtLeast(0),
                events = (current.events - value.events).coerceAtLeast(0),
                health = (current.health - value.health).coerceAtLeast(0),
            )
            if (rejected.compareAndSet(current, next)) return
        }
    }

    private fun authorization(db: SQLiteDatabase): Authorization =
        db.rawQuery(
            "SELECT preference, disclosure_version, eligible_version, origin, signed_out, generation FROM authorization WHERE id=1",
            null,
        ).use { c ->
            check(c.moveToFirst())
            Authorization(
                if (c.isNull(0)) null else c.getInt(0) != 0,
                c.getInt(1), c.getInt(2), if (c.isNull(3)) null else c.getString(3),
                c.getInt(4) != 0, c.getLong(5),
            )
        }

    private fun validOrigin(origin: String): Boolean = try {
        val uri = URI(origin)
        origin == expectedOrigin && expectedOrigin.isNotEmpty() &&
            uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
            uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null
    } catch (_: Exception) {
        false
    }

    private fun state(db: SQLiteDatabase): State {
        val auth = authorization(db)
        val disclosureRequired = auth.disclosure == 0 || auth.eligible != auth.disclosure
        val reason = when {
            auth.preference == false -> "off"
            auth.signedOut -> "signed_out"
            disclosureRequired -> "disclosure"
            auth.origin == null || !validOrigin(auth.origin) -> "configuration"
            else -> "none"
        }
        val effective = reason == "none"
        val resolved = if (effective) auth.generation else DISABLED
        if (activeGeneration.getAndSet(resolved) == UNKNOWN) {
            bootGeneration = resolved
            rejected.updateAndGet { if (it.generation == UNKNOWN) it.copy(generation = resolved) else it }
        }
        fun count(table: String, where: String = ""): Int =
            db.rawQuery("SELECT COUNT(*) FROM $table $where", null).use { c -> c.moveToFirst(); c.getInt(0) }
        val pending = count("outbox")
        val receipts = count("receipts")
        val deletes = count("receipts", "WHERE delete_requested=1")
        val sending = db.rawQuery(
            "SELECT 1 FROM outbox WHERE lease_id IS NOT NULL AND lease_process=? AND lease_boot=? " +
                "AND lease_until_elapsed>? AND lease_until_wall>? LIMIT 1",
            arrayOf(clock.process(), clock.boot().toString(), clock.elapsed().toString(), clock.wall().toString()),
        ).use { it.moveToFirst() }
        val budgetBlocked = db.rawQuery(
            "SELECT window_start,high_wall,count,boot,boot_start_elapsed FROM transmission_budget WHERE id=1", null,
        ).use { c ->
            if (!c.moveToFirst()) false else {
                val now = clock.wall()
                val elapsed = clock.elapsed()
                val boot = clock.boot()
                val canReset = boot >= 0 && boot == c.getInt(3) && now >= c.getLong(1) &&
                    now - c.getLong(0) >= DAY_MS && elapsed - c.getLong(4) >= DAY_MS
                now < c.getLong(1) || (c.getInt(2) >= 8 && !canReset)
            }
        }
        return State(
            auth.preference != false, disclosureRequired, effective, reason, pending, receipts,
            if (pending == 0) "idle" else if (sending) "sending" else if (budgetBlocked) "budget_exhausted" else "queued",
            if (deletes == 0) "idle" else "queued",
        )
    }

    /**
     * Only revoke() disables collection mid-mutation. The writer rechecks committed
     * authorization under this lock, so a grant read before commit cannot leak a write.
     */
    private inline fun mutate(block: (SQLiteDatabase) -> Unit): State = synchronized(lock) {
        try {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                // Observations queued before bootstrap are judged by the state before this change.
                if (activeGeneration.get() == UNKNOWN) state(db)
                block(db)
                val result = state(db)
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
        } catch (e: Exception) {
            // Re-derive from committed state so a failed mutation cannot leave collection off.
            try { state(database.readableDatabase) } catch (_: Exception) { activeGeneration.set(DISABLED) }
            throw e
        }
    }

    private fun revoke(db: SQLiteDatabase, clearDisclosure: Boolean = false, signedOut: Boolean = false) {
        activeGeneration.set(DISABLED)
        rejected.set(Drops(-1))
        activeCalls.values.toList().forEach { try { it() } catch (_: Exception) {} }
        activeCalls.clear()
        db.execSQL(
            "UPDATE authorization SET generation=generation+1, eligible_version=CASE WHEN ? THEN 0 ELSE eligible_version END, signed_out=? WHERE id=1",
            arrayOf(if (clearDisclosure) 1 else 0, if (signedOut) 1 else 0),
        )
        db.delete("health_events", null, null)
        db.delete("attempts", null, null)
        db.delete("attempt_counts", null, null)
        db.delete("feedback", null, null)
        db.delete("outbox", null, null)
    }

    /** Cheap hot-path hint: false only when collection is known to be off (UNKNOWN still records). */
    internal fun mayRecord(): Boolean = activeGeneration.get() != DISABLED

    fun getState(): State = synchronized(lock) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            pruneOutbox(db, System.currentTimeMillis())
            pruneReceipts(db)
            state(db).also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    fun configure(
        disclosureVersion: Int,
        trustedR2Origin: String,
        action: DisclosureAction,
        sharingPreference: Boolean? = null,
    ): State {
        require(disclosureVersion in 1..65535)
        require(validOrigin(trustedR2Origin))
        return mutate { db ->
            val old = authorization(db)
            require(disclosureVersion >= old.disclosure)
            if (old.disclosure != 0 && old.disclosure != disclosureVersion) revoke(db, clearDisclosure = true, signedOut = old.signedOut)
            if (action == DisclosureAction.CONTINUE_WITHOUT || sharingPreference == false) {
                revoke(db, signedOut = old.signedOut)
            }
            val values = ContentValues().apply {
                put("disclosure_version", disclosureVersion)
                put("origin", trustedR2Origin)
                if (action == DisclosureAction.CONTINUE_WITHOUT || sharingPreference == false) put("preference", 0)
                else if (old.preference == null && sharingPreference == true) put("preference", 1)
                if (action == DisclosureAction.CONTINUE_WITH) {
                    put("eligible_version", disclosureVersion)
                    put("signed_out", 0)
                }
            }
            db.update("authorization", values, "id=1", null)
        }
    }

    fun setSharing(enabled: Boolean): State = mutate { db ->
        val old = authorization(db)
        if (!enabled || old.preference == false) revoke(db, signedOut = old.signedOut)
        db.execSQL("UPDATE authorization SET preference=? WHERE id=1", arrayOf(if (enabled) 1 else 0))
    }

    fun revokeForSignOut(): State = mutate { db ->
        revoke(db, clearDisclosure = true, signedOut = true)
    }

    /** Queues privacy deletion even when collection, sign-in, or attestation is unavailable. */
    fun deleteSent(): State = mutate { db ->
        activeCalls.values.toList().forEach { try { it() } catch (_: Exception) {} }
        activeCalls.clear()
        db.execSQL("UPDATE receipts SET delete_requested=1")
        // A report queued for deletion must not subsequently be transmitted.
        db.execSQL("DELETE FROM outbox WHERE report_id IN (SELECT report_id FROM receipts WHERE delete_requested=1)")
        // Never claimed means never transmitted: nothing exists server-side, so asking
        // would only spend the server's unknown-report tombstone budget.
        db.execSQL("DELETE FROM receipts WHERE delete_requested=1 AND last_claim IS NULL")
    }

    /**
     * An explicit one-shot authorizes only this feedback report, never stored history
     * or an automatic-collection generation. Runs off-main.
     */
    fun reportIssue(
        label: DiagnosticsReport.FeedbackLabel,
        offset: DiagnosticsReport.Offset?,
        authorizeOneShot: Boolean,
    ): State = mutate { db ->
        val auth = authorization(db)
        val effective = state(db).effectiveCollection
        require(effective || authorizeOneShot)
        require(!auth.signedOut && auth.disclosure in 1..65535 && auth.origin != null && validOrigin(auth.origin))
        val oneShot = !effective
        val now = System.currentTimeMillis()
        pruneOutbox(db, now)
        pruneReceipts(db)
        val receiptCount = db.rawQuery("SELECT COUNT(*) FROM receipts", null).use { it.moveToFirst(); it.getInt(0) }
        check(receiptCount < DiagnosticsDatabase.MAX_RECEIPTS)
        val header = headerSource()
        val health = DiagnosticsReport.Health(Discovery.UNKNOWN, Registration.UNKNOWN, Cache.UNKNOWN, 0, 0, 0, false)
        val content = DiagnosticsReport.Content(
            auth.disclosure, header.appBuild, header.arrivalPolicyVersion, header.manufacturer,
            header.androidApi, header.capabilities, health, emptyList(),
            DiagnosticsReport.Feedback(label, arrivalOffset = offset),
        )
        val reportId = UUID.randomUUID().toString()
        val capability = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val encoded = Base64.encodeToString(capability, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)
        val payload = DiagnosticsReport.serialize(reportId, encoded, content)
        check(contentHasRoom(db, payload.size + 1024))
        db.insertOrThrow("outbox", null, ContentValues().apply {
            put("report_id", reportId); put("generation", auth.generation); put("captured_at", now)
            put("expires_at", now + RETENTION_MS); put("payload", payload)
            put("one_shot", if (oneShot) 1 else 0)
            if (oneShot) put("one_shot_disclosure", auth.disclosure)
            put("send_requested", 1)
        })
        db.insertOrThrow("receipts", null, ContentValues().apply {
            put("report_id", reportId); put("capability", capability)
            put("retain_until", now + RETENTION_MS + SERVER_EXPIRY_MS + 60 * 60 * 1000 + 60_000)
            put("created_wall", now); put("created_elapsed", clock.elapsed()); put("created_boot", clock.boot())
            retentionCredit(db)?.let { put("created_credit", it) }
        })
    }

    /** Persist an immediate-work request; this never spends budget or claims delivery. */
    fun sendNow(): State = mutate { db ->
        val auth = authorization(db)
        val effective = state(db).effectiveCollection
        pruneOutbox(db, System.currentTimeMillis())
        if (!auth.signedOut && auth.origin != null && validOrigin(auth.origin) && auth.disclosure > 0) {
            db.execSQL(
                "UPDATE outbox SET send_requested=1 WHERE generation=? AND " +
                    "((one_shot=1 AND one_shot_disclosure=?) OR (one_shot=0 AND ?=1))",
                arrayOf<Any>(auth.generation, auth.disclosure, if (effective) 1 else 0),
            )
        }
    }

    /** Private transport input; callers must never log or return its capabilities to Flutter. */
    /** Private request body for at most 32 capability pairs; never shown to Dart or logged. */
    internal class DeletionBatch(val reportIds: List<String>, private val body: ByteArray) {
        fun bytes(): ByteArray = body.clone()
    }

    internal fun nextDeletionBatch(): DeletionBatch? = synchronized(lock) {
        val db = database.readableDatabase
        val reports = JSONArray()
        val ids = mutableListOf<String>()
        db.rawQuery(
            "SELECT report_id, capability FROM receipts WHERE delete_requested=1 ORDER BY rowid LIMIT 32",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val secret = cursor.getBlob(1)
                check(secret.size == 32)
                ids.add(cursor.getString(0))
                reports.put(JSONObject().put("reportId", cursor.getString(0))
                    .put("deletionCapability", Base64.encodeToString(secret, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)))
            }
        }
        if (reports.length() == 0) return@synchronized null
        val body = JSONObject().put("schemaVersion", 1).put("reports", reports).toString().toByteArray(Charsets.UTF_8)
        check(body.size <= 8192)
        DeletionBatch(ids, body)
    }

    /**
     * Call only after a verified delete ACK. The server's tombstone (>=72 h) now covers any
     * claim already in flight, so these privacy receipts are no longer needed.
     */
    internal fun completeDeletion(batch: DeletionBatch): Unit = synchronized(lock) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            for (id in batch.reportIds) db.delete("receipts", "report_id=? AND delete_requested=1", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    internal fun bootstrap() {
        try {
            writer.execute {
                try {
                    getState()
                } catch (_: Exception) {
                    // Storage failure: queued observations retry the read or fail closed.
                }
            }
        } catch (_: RejectedExecutionException) {
            // A rejected bootstrap leaves collection disabled.
        }
    }

    data class AttemptStart(
        val context: DiagnosticsReport.Context,
        val effectiveDwellSeconds: Int,
        val verificationMode: DiagnosticsReport.VerificationMode,
        val entryQuality: DiagnosticsReport.EntryQuality,
        val capabilities: DiagnosticsReport.Capabilities,
        val deadlineElapsedMillis: Long? = null,
    ) {
        init {
            require(effectiveDwellSeconds in 1..3600)
            require(deadlineElapsedMillis == null || deadlineElapsedMillis > 0)
        }
    }

    private fun enqueueObservation(kind: DropKind, block: (SQLiteDatabase, Long) -> Unit) {
        val submitted = activeGeneration.get()
        if (submitted == DISABLED) return
        try {
            writer.execute {
                var generation = submitted
                try {
                    synchronized(lock) {
                        val db = database.writableDatabase
                        db.beginTransaction()
                        var flushed: Drops? = null
                        try {
                            if (submitted == UNKNOWN) {
                                // FIFO runs bootstrap first; resolve here only if it could not.
                                if (bootGeneration == UNKNOWN) state(db)
                                generation = bootGeneration
                            }
                            val auth = authorization(db)
                            if (activeGeneration.get() == generation && auth.generation == generation &&
                                auth.preference != false && !auth.signedOut && auth.disclosure != 0 &&
                                auth.eligible == auth.disclosure && auth.origin != null && validOrigin(auth.origin)
                            ) {
                                flushed = flushDrops(db, generation)
                                block(db, generation)
                            }
                            db.setTransactionSuccessful()
                        } finally {
                            db.endTransaction()
                        }
                        consumeDrops(flushed)
                    }
                } catch (_: Exception) {
                    // Observation failure must not affect arrivals.
                    noteDrop(generation, kind)
                }
            }
        } catch (_: RejectedExecutionException) {
            // A full queue drops diagnostic observations.
            noteDrop(submitted, kind)
        }
    }

    private fun pruneAttempts(db: SQLiteDatabase, now: Long) {
        val generation = authorization(db).generation
        val args = arrayOf(generation.toString(), (now - RETENTION_MS).toString(), now.toString())
        val expired = db.rawQuery(
            "SELECT COUNT(*) FROM attempts WHERE generation=? AND (captured_at < ? OR captured_at > ?)", args,
        ).use { it.moveToFirst(); it.getInt(0) }
        if (expired > 0) {
            val row = countRow(db, generation, now)
            db.execSQL(
                "UPDATE attempt_counts SET observed=MIN(65535,MAX(observed,dropped+?)), " +
                    "dropped=MIN(65535,dropped+?),incomplete=1 WHERE id=?",
                arrayOf<Any>(expired, expired, row),
            )
        }
        db.delete("attempts", "captured_at < ? OR captured_at > ?",
            arrayOf((now - RETENTION_MS).toString(), now.toString()))
    }

    private fun pruneOutbox(db: SQLiteDatabase, now: Long) {
        db.delete("outbox", "expires_at IS NOT NULL AND (expires_at<=? OR captured_at>?)",
            arrayOf(now.toString(), now.toString()))
    }

    /** A forward wall-clock jump alone can never establish receipt expiry. */
    private fun pruneReceipts(db: SQLiteDatabase) {
        val now = clock.wall()
        val elapsed = clock.elapsed()
        val boot = clock.boot()
        if (now <= 0 || elapsed < 0) return
        var high = now
        var storedBoot = boot
        var lastElapsed = elapsed
        var total = 0L
        var existing = false
        db.rawQuery("SELECT high_wall,boot,last_elapsed,total_elapsed FROM retention_clock WHERE id=1", null).use {
            if (it.moveToFirst()) {
                existing = true
                high = it.getLong(0); storedBoot = it.getInt(1); lastElapsed = it.getLong(2); total = it.getLong(3)
            }
        }
        if (now < high) return
        if (total < 0 || total > Long.MAX_VALUE / 2) return
        if (boot >= 0 && existing) {
            if (boot == storedBoot && elapsed >= lastElapsed) {
                total += minOf(elapsed - lastElapsed, Long.MAX_VALUE / 2 - total)
                lastElapsed = elapsed
            } else if (storedBoot >= 0 && boot > storedBoot) {
                total += minOf(elapsed, Long.MAX_VALUE / 2 - total)
                storedBoot = boot
                lastElapsed = elapsed
            } else if (storedBoot < 0) {
                storedBoot = boot
                lastElapsed = elapsed
            }
        }
        db.execSQL("INSERT OR REPLACE INTO retention_clock VALUES (1,?,?,?,?,?)",
            arrayOf<Any>(now, storedBoot, lastElapsed, lastElapsed, total))
        if (boot < 0) return
        if (boot != storedBoot || elapsed < lastElapsed) return
        // Legacy receipts or receipts created while the clock was uncertain start
        // a fresh conservative retention interval from this first trusted reading.
        db.execSQL("UPDATE receipts SET created_credit=? WHERE created_credit IS NULL", arrayOf(total))
        val minLifetime = RETENTION_MS + SERVER_EXPIRY_MS + 60L * 60 * 1000 + 60_000
        val expired = mutableListOf<String>()
        db.rawQuery(
            "SELECT r.report_id,r.retain_until,r.created_wall,r.created_credit FROM receipts r " +
                "WHERE r.retain_until<=? AND NOT EXISTS (SELECT 1 FROM outbox o WHERE o.report_id=r.report_id)",
            arrayOf(now.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val createdWall = if (c.isNull(2)) 0L else c.getLong(2)
                val duration = if (createdWall > 0 && c.getLong(1) >= createdWall)
                    maxOf(minLifetime, c.getLong(1) - createdWall) else minLifetime
                val since = c.getLong(3)
                if (total >= since && total - since >= duration) expired.add(c.getString(0))
            }
        }
        expired.forEach { db.delete("receipts", "report_id=?", arrayOf(it)) }
    }

    private fun retentionCredit(db: SQLiteDatabase): Long? =
        db.rawQuery("SELECT high_wall,boot,last_elapsed,total_elapsed FROM retention_clock WHERE id=1", null).use {
            if (!it.moveToFirst() || clock.boot() < 0 || clock.boot() != it.getInt(1) ||
                clock.wall() < it.getLong(0) || clock.elapsed() < it.getLong(2)) null else it.getLong(3)
        }

    private fun pendingBytes(db: SQLiteDatabase): Long = db.rawQuery(
        "SELECT COALESCE((SELECT SUM(length(CAST(summary AS BLOB))+128) FROM attempts),0) + " +
            "COALESCE((SELECT SUM(length(CAST(payload AS BLOB))+64) FROM attempt_events),0) + " +
            "COALESCE((SELECT SUM(length(payload)+256) FROM outbox),0) + " +
            "COALESCE((SELECT COUNT(*)*256 FROM health_events),0)",
        null,
    ).use { it.moveToFirst(); it.getLong(0) }

    private fun contentHasRoom(db: SQLiteDatabase, additionalBytes: Int): Boolean {
        if (db.maximumSize > DiagnosticsDatabase.MAX_DATABASE_BYTES) return false
        val pageCount = db.rawQuery("PRAGMA page_count", null).use { it.moveToFirst(); it.getLong(0) }
        val freeCount = db.rawQuery("PRAGMA freelist_count", null).use { it.moveToFirst(); it.getLong(0) }
        val used = (pageCount - freeCount) * db.pageSize
        val receiptCount = db.rawQuery("SELECT COUNT(*) FROM receipts", null).use { it.moveToFirst(); it.getInt(0) }
        return receiptCount < DiagnosticsDatabase.MAX_RECEIPTS &&
            used + additionalBytes + 128 * 1024 <= DiagnosticsDatabase.MAX_CONTENT_USED_BYTES &&
            pendingBytes(db) + additionalBytes <= MAX_ATTEMPT_BYTES
    }

    /** The operational token is local-only and never included in a report projection. */
    fun beginAttempt(token: Long, start: AttemptStart) {
        val sequence = queuedBegins.incrementAndGet()
        enqueueObservation(DropKind.ATTEMPT) { db, generation ->
            val now = System.currentTimeMillis()
            pruneAttempts(db, now)
            val exists = db.rawQuery("SELECT 1 FROM attempts WHERE token=? AND generation=?",
                arrayOf(token.toString(), generation.toString())).use { it.moveToFirst() }
            if (exists) return@enqueueObservation
            val row = countRow(db, generation, now)
            db.execSQL("UPDATE attempt_counts SET observed=MIN(65535,observed+1) WHERE id=?", arrayOf(row))
            val count = db.rawQuery("SELECT COUNT(*) FROM attempts", null).use { it.moveToFirst(); it.getInt(0) }
            if (count >= 128) {
                db.execSQL("UPDATE attempt_counts SET dropped=MIN(65535,dropped+1) WHERE id=?", arrayOf(row))
                return@enqueueObservation
            }
            val summary = JSONObject().put("context", start.context.name.lowercase(java.util.Locale.ROOT))
                .put("effectiveDwellSeconds", start.effectiveDwellSeconds)
                .put("verificationMode", start.verificationMode.name.lowercase(java.util.Locale.ROOT))
                .put("entryQuality", start.entryQuality.name.lowercase(java.util.Locale.ROOT))
                .put("capabilities", start.capabilities.json()).toString()
            if (!contentHasRoom(db, summary.toByteArray(Charsets.UTF_8).size + 128)) {
                db.execSQL("UPDATE attempt_counts SET dropped=MIN(65535,dropped+1) WHERE id=?", arrayOf(row))
                return@enqueueObservation
            }
            db.insertWithOnConflict("attempts", null, ContentValues().apply {
                put("token", token); put("generation", generation); put("captured_at", now)
                put("summary", summary); put("outcome", "incomplete"); put("notification", "unknown")
                put("boot", clock.boot())
                // Four hours exceeds the current maximum operational dwell/recheck
                // lifetime. Main can provide the exact operational deadline plus grace.
                put("deadline_elapsed", start.deadlineElapsedMillis ?: (clock.elapsed() + 4L * 60 * 60 * 1000))
                // A rejected event may belong to this begin even if a freeze already
                // consumed its counter, until begins queued before it have all run.
                val uncertain = rejected.get().let { it.generation == generation && sequence <= it.uncertainBegins }
                put("incomplete", if (uncertain) 1 else 0)
            }, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    fun observeAttemptEvent(token: Long, event: DiagnosticsReport.Event) {
        enqueueObservation(DropKind.EVENT) { db, generation ->
            pruneAttempts(db, System.currentTimeMillis())
            db.rawQuery(
                "SELECT id, finished FROM attempts WHERE token=? AND generation=?",
                arrayOf(token.toString(), generation.toString()),
            ).use { attempt ->
                if (!attempt.moveToFirst() || attempt.getInt(1) != 0) return@enqueueObservation
                val id = attempt.getLong(0)
                val (count, lastElapsed) = db.rawQuery(
                    "SELECT COUNT(*), COALESCE(MAX(elapsed_ms),0) FROM attempt_events WHERE attempt_id=?",
                    arrayOf(id.toString()),
                ).use { it.moveToFirst(); it.getInt(0) to it.getInt(1) }
                val payload = event.json(count).toString()
                if (count >= 20 || event.elapsedMs < lastElapsed ||
                    !contentHasRoom(db, payload.toByteArray(Charsets.UTF_8).size + 64)
                ) {
                    db.execSQL("UPDATE attempts SET incomplete=1, dropped_events=MIN(65535,dropped_events+1) WHERE id=?", arrayOf(id))
                } else {
                    db.insertOrThrow("attempt_events", null, ContentValues().apply {
                        put("attempt_id", id); put("seq", count); put("elapsed_ms", event.elapsedMs); put("payload", payload)
                    })
                }
            }
        }
    }

    fun finishAttempt(token: Long, outcome: DiagnosticsReport.Outcome, notification: DiagnosticsReport.Notification) {
        enqueueObservation(DropKind.EVENT) { db, generation ->
            pruneAttempts(db, System.currentTimeMillis())
            db.update("attempts", ContentValues().apply {
                put("outcome", outcome.name.lowercase(java.util.Locale.ROOT))
                put("notification", notification.name.lowercase(java.util.Locale.ROOT))
                put("finished", 1)
            }, "token=? AND generation=? AND finished=0", arrayOf(token.toString(), generation.toString()))
        }
    }

    data class AttemptBatch(
        val attempts: JSONArray,
        val observedAttempts: Int,
        val droppedAttempts: Int,
        val droppedEvents: Int,
        val incomplete: Boolean,
    )

    /** Caller must be off the main thread. Each projection receives new report-scoped IDs. */
    fun selectAttemptBatch(finishedOnly: Boolean = false): AttemptBatch = synchronized(lock) {
        val db = database.readableDatabase
        val auth = authorization(db)
        if (!state(db).effectiveCollection) return@synchronized AttemptBatch(JSONArray(), 0, 0, 0, false)
        val now = System.currentTimeMillis()
        val result = JSONArray()
        var droppedEvents = 0
        var incomplete = false
        db.rawQuery(
            "SELECT id, summary, outcome, notification, incomplete, finished, dropped_events FROM attempts " +
                "WHERE generation=? AND captured_at>=? AND captured_at<=? " +
                (if (finishedOnly) "AND finished=1 " else "") + "ORDER BY id LIMIT 32",
            arrayOf(auth.generation.toString(), (now - RETENTION_MS).toString(), now.toString()),
        ).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getLong(0)
                val item = JSONObject(rows.getString(1))
                    .put("attemptId", UUID.randomUUID().toString())
                    .put("outcome", rows.getString(2)).put("notification", rows.getString(3))
                    .put("incomplete", rows.getInt(4) != 0 || rows.getInt(5) == 0)
                incomplete = incomplete || item.getBoolean("incomplete")
                droppedEvents = (droppedEvents + rows.getInt(6)).coerceAtMost(65535)
                val events = JSONArray()
                db.rawQuery("SELECT payload FROM attempt_events WHERE attempt_id=? ORDER BY seq", arrayOf(id.toString())).use { cursor ->
                    while (cursor.moveToNext()) events.put(JSONObject(cursor.getString(0)))
                }
                result.put(item.put("events", events))
            }
        }
        var observed = result.length()
        var dropped = 0
        db.rawQuery(
            "SELECT MIN(65535,SUM(observed)), MIN(65535,SUM(dropped)), MIN(65535,SUM(dropped_events)), MAX(incomplete) " +
                "FROM attempt_counts WHERE generation=? AND captured_at>=? AND captured_at<=?",
            arrayOf(auth.generation.toString(), (now - RETENTION_MS).toString(), now.toString()),
        ).use {
            if (it.moveToFirst() && !it.isNull(0)) {
                observed = it.getInt(0)
                dropped = it.getInt(1)
                droppedEvents = (droppedEvents + it.getInt(2)).coerceAtMost(65535)
                incomplete = incomplete || it.getInt(3) != 0
            }
        }
        AttemptBatch(result, maxOf(observed, (result.length() + dropped).coerceAtMost(65535)),
            dropped, droppedEvents, incomplete || dropped > 0 || droppedEvents > 0)
    }

    fun selectAttempts(): JSONArray = selectAttemptBatch().attempts

    data class ReportHeader(
        val appBuild: Int,
        val arrivalPolicyVersion: Int,
        val manufacturer: DiagnosticsReport.Manufacturer,
        val androidApi: Int,
        val capabilities: DiagnosticsReport.Capabilities,
    )

    /**
     * Runs off-main. Selection, immutable payload, receipt and observation consumption
     * commit together; no sender or claim is implemented here.
     */
    fun freezePendingReport(header: ReportHeader): String? = synchronized(lock) {
        val db = database.writableDatabase
        db.beginTransaction()
        var flushed: Drops? = null
        var committed = false
        try {
            val auth = authorization(db)
            if (!state(db).effectiveCollection) return@synchronized null
            flushed = flushDrops(db, auth.generation)
            val now = System.currentTimeMillis()
            val boot = clock.boot()
            val elapsed = clock.elapsed()
            if (boot >= 0 && elapsed >= 0) {
                db.execSQL(
                    "UPDATE attempts SET finished=1,incomplete=1,outcome='incomplete' " +
                        "WHERE generation=? AND finished=0 AND boot>=0 AND " +
                        "(boot<>? OR (boot=? AND deadline_elapsed IS NOT NULL AND deadline_elapsed<=?))",
                    arrayOf<Any>(auth.generation, boot, boot, elapsed),
                )
            }
            pruneAttempts(db, now)
            db.delete("health_events", "captured_at < ? OR captured_at > ?",
                arrayOf((now - RETENTION_MS).toString(), now.toString()))
            pruneOutbox(db, now)
            pruneReceipts(db)
            val receiptCount = db.rawQuery("SELECT COUNT(*) FROM receipts", null).use { it.moveToFirst(); it.getInt(0) }
            if (receiptCount >= DiagnosticsDatabase.MAX_RECEIPTS) return@synchronized null

            val args = arrayOf(auth.generation.toString(), (now - RETENTION_MS).toString(), now.toString())
            val ids = mutableListOf<Long>()
            var earliest = now
            db.rawQuery(
                "SELECT id, captured_at FROM attempts WHERE generation=? AND captured_at>=? AND captured_at<=? AND finished=1 ORDER BY id LIMIT 32",
                args,
            ).use { c -> while (c.moveToNext()) { ids.add(c.getLong(0)); earliest = minOf(earliest, c.getLong(1)) } }
            val batch = selectAttemptBatch(finishedOnly = true)
            db.rawQuery(
                "SELECT MIN(captured_at) FROM attempt_counts WHERE generation=? AND captured_at>=? AND captured_at<=?",
                args,
            ).use { if (it.moveToFirst() && !it.isNull(0)) earliest = minOf(earliest, it.getLong(0)) }
            val attempts = (0 until batch.attempts.length()).map {
                DiagnosticsReport.attemptFromStored(batch.attempts.getJSONObject(it))
            }.toMutableList()
            check(ids.size == attempts.size)
            val latestHealth = db.rawQuery(
                "SELECT discovery, registration, cache, incomplete, captured_at FROM health_events WHERE generation=? ORDER BY id DESC LIMIT 1",
                arrayOf(auth.generation.toString()),
            ).use { c ->
                if (!c.moveToFirst()) null else {
                    earliest = minOf(earliest, c.getLong(4))
                    listOf(c.getString(0), c.getString(1), c.getString(2), c.getInt(3).toString())
                }
            }
            if (attempts.isEmpty() && latestHealth == null && !batch.incomplete) return@synchronized null
            val hadIncompleteHealth = db.rawQuery(
                "SELECT MIN(captured_at), MAX(incomplete) FROM health_events WHERE generation=?",
                arrayOf(auth.generation.toString()),
            ).use {
                it.moveToFirst()
                if (!it.isNull(0)) earliest = minOf(earliest, it.getLong(0))
                !it.isNull(1) && it.getInt(1) != 0
            }
            val reportId = UUID.randomUUID().toString()
            val capability = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val encodedCapability = Base64.encodeToString(capability, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)
            var trimmed = false
            var payload: ByteArray
            while (true) {
                var selectedDroppedEvents = db.rawQuery(
                    "SELECT MIN(65535,COALESCE(SUM(dropped_events),0)) FROM attempt_counts WHERE generation=? AND captured_at>=? AND captured_at<=?", args,
                ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
                ids.take(attempts.size).forEach { id ->
                    db.rawQuery("SELECT dropped_events FROM attempts WHERE id=?", arrayOf(id.toString())).use {
                        check(it.moveToFirst())
                        selectedDroppedEvents = (selectedDroppedEvents + it.getInt(0)).coerceAtMost(65535)
                    }
                }
                val health = DiagnosticsReport.Health(
                    latestHealth?.let { Discovery.valueOf(it[0].uppercase(java.util.Locale.ROOT)) } ?: Discovery.UNKNOWN,
                    latestHealth?.let { Registration.valueOf(it[1].uppercase(java.util.Locale.ROOT)) } ?: Registration.UNKNOWN,
                    latestHealth?.let { Cache.valueOf(it[2].uppercase(java.util.Locale.ROOT)) } ?: Cache.UNKNOWN,
                    (attempts.size + batch.droppedAttempts).coerceAtMost(65535),
                    batch.droppedAttempts, selectedDroppedEvents,
                    batch.incomplete || hadIncompleteHealth || trimmed,
                )
                val content = DiagnosticsReport.Content(
                    auth.disclosure, header.appBuild, header.arrivalPolicyVersion, header.manufacturer,
                    header.androidApi, header.capabilities, health, attempts,
                )
                try {
                    payload = DiagnosticsReport.serialize(reportId, encodedCapability, content)
                    break
                } catch (e: IllegalArgumentException) {
                    if (attempts.isEmpty()) throw e
                    attempts.removeAt(attempts.lastIndex)
                    trimmed = true
                }
            }
            // Retain trimmed attempts for a later report; no outcome-specific sampling.
            ids.take(attempts.size).forEach { db.delete("attempts", "id=?", arrayOf(it.toString())) }
            db.delete("health_events", "generation=?", arrayOf(auth.generation.toString()))
            db.delete("attempt_counts", "generation=?", arrayOf(auth.generation.toString()))
            if (!contentHasRoom(db, payload.size + 1024)) return@synchronized null
            db.insertOrThrow("outbox", null, ContentValues().apply {
                put("report_id", reportId); put("generation", auth.generation); put("captured_at", now)
                put("expires_at", minOf(now + RETENTION_MS, earliest + RETENTION_MS)); put("payload", payload)
            })
            db.insertOrThrow("receipts", null, ContentValues().apply {
                put("report_id", reportId); put("capability", capability)
                put("retain_until", now + RETENTION_MS + SERVER_EXPIRY_MS + 60 * 60 * 1000 + 60_000)
                put("created_wall", now); put("created_elapsed", clock.elapsed()); put("created_boot", clock.boot())
                retentionCredit(db)?.let { put("created_credit", it) }
            })
            db.setTransactionSuccessful()
            committed = true
            reportId
        } finally {
            db.endTransaction()
            if (committed) consumeDrops(flushed)
        }
    }

    /** A defensive copy of unexpired frozen bytes, for a future serialized claim implementation. */
    internal fun pendingReportBytes(reportId: String): ByteArray? = synchronized(lock) {
        val now = System.currentTimeMillis()
        val db = database.writableDatabase
        pruneOutbox(db, now)
        db.rawQuery(
            "SELECT payload FROM outbox WHERE report_id=? AND captured_at<=? AND expires_at>?",
            arrayOf(reportId, now.toString(), now.toString()),
        ).use { if (it.moveToFirst()) it.getBlob(0)?.clone() else null }
    }

    internal class ReportClaim(
        val reportId: String,
        internal val leaseId: String,
        internal val issuedWallMillis: Long,
        internal val issuedElapsedMillis: Long,
        internal val boot: Int,
        internal val process: String,
        val deadlineWallMillis: Long,
        val deadlineElapsedMillis: Long,
        private val frozenBytes: ByteArray,
    ) {
        fun bytes(): ByteArray = frozenBytes.clone()
    }

    internal enum class ClaimResult { RETRY, TERMINAL }

    /**
     * Grant exactly one prospective HTTP transmission. Token acquisition must happen
     * before this call. Each retry, including an auth refresh retry, needs a new claim.
     */
    internal fun claimNextReport(onlyReportId: String? = null): ReportClaim? = synchronized(lock) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val auth = authorization(db)
            val effective = state(db).effectiveCollection
            if (auth.signedOut || auth.disclosure == 0 || auth.origin == null || !validOrigin(auth.origin)) return@synchronized null
            if (!effective) {
                val hasOneShot = db.rawQuery(
                    "SELECT 1 FROM outbox WHERE generation=? AND one_shot=1 AND one_shot_disclosure=? LIMIT 1",
                    arrayOf(auth.generation.toString(), auth.disclosure.toString()),
                ).use { it.moveToFirst() }
                if (!hasOneShot) return@synchronized null
            }
            val now = clock.wall()
            val elapsed = clock.elapsed()
            val boot = clock.boot()
            val process = clock.process()
            val processStart = clock.processStartElapsed()
            if (now <= 0 || elapsed < 0) return@synchronized null

            var window = now
            var high = now
            var count = 0
            var baselineBoot = boot
            var baselineElapsed = elapsed
            var hasBudget = false
            db.rawQuery("SELECT window_start, high_wall, count, boot, boot_start_elapsed FROM transmission_budget WHERE id=1", null).use {
                if (it.moveToFirst()) {
                    hasBudget = true
                    window = it.getLong(0); high = it.getLong(1); count = it.getInt(2)
                    baselineBoot = it.getInt(3); baselineElapsed = it.getLong(4)
                }
            }
            // A backwards wall clock cannot reopen a budget or reclaim an old claim.
            if (now < high) return@synchronized null
            if (boot != baselineBoot) {
                baselineBoot = boot
                baselineElapsed = elapsed
            } else if (elapsed < baselineElapsed) {
                // Unknown reboot or invalid monotonic clock: start a new conservative baseline.
                baselineElapsed = elapsed
            }
            if (boot >= 0 && now - window >= DAY_MS &&
                elapsed - baselineElapsed >= DAY_MS
            ) {
                window = now
                count = 0
                baselineElapsed = elapsed
            }
            high = now
            val budget = ContentValues().apply {
                put("id", 1); put("window_start", window); put("high_wall", high); put("count", count)
                put("boot", baselineBoot); put("boot_start_elapsed", baselineElapsed)
            }
            if (hasBudget) db.update("transmission_budget", budget, "id=1", null)
            else db.insertOrThrow("transmission_budget", null, budget)
            if (count >= 8) {
                db.setTransactionSuccessful()
                return@synchronized null
            }

            pruneOutbox(db, now)
            val candidates = db.rawQuery(
                """SELECT o.report_id, o.payload, o.expires_at, o.lease_id, o.lease_boot,
                    o.lease_until_elapsed, o.lease_until_wall, o.lease_process $CLAIMABLE """ +
                    (if (onlyReportId == null) "" else "AND o.report_id=? ") +
                    "ORDER BY o.captured_at, o.rowid",
                claimableArgs(auth, effective, now) +
                    (if (onlyReportId == null) emptyArray() else arrayOf(onlyReportId)),
            )
            var reportId: String? = null
            var bytes: ByteArray? = null
            var expiry = 0L
            candidates.use { c ->
                while (c.moveToNext()) {
                    val available = c.isNull(3) ||
                        (!c.isNull(4) && boot >= 0 && c.getInt(4) >= 0 && boot != c.getInt(4)) ||
                        ((c.isNull(7) || c.getString(7) != process) && processStart >= 0 &&
                            elapsed >= processStart && elapsed - processStart >= HTTP_DEADLINE_MS) ||
                        (!c.isNull(5) && !c.isNull(6) && elapsed >= c.getLong(5) && now >= c.getLong(6))
                    if (available) {
                        reportId = c.getString(0); bytes = c.getBlob(1); expiry = c.getLong(2)
                        break
                    }
                }
            }
            if (reportId == null || bytes == null) {
                db.setTransactionSuccessful()
                return@synchronized null
            }
            val wallDeadline = minOf(now + HTTP_DEADLINE_MS, expiry)
            val elapsedDeadline = elapsed + (wallDeadline - now)
            if (wallDeadline <= now) {
                db.setTransactionSuccessful()
                return@synchronized null
            }
            val lease = UUID.randomUUID().toString()
            db.execSQL(
                "UPDATE outbox SET lease_id=?, lease_boot=?, lease_until_elapsed=?, lease_until_wall=?, lease_process=? WHERE report_id=?",
                arrayOf<Any?>(lease, boot, elapsedDeadline, wallDeadline, process, reportId),
            )
            check(db.update("receipts", ContentValues().apply { put("last_claim", lease) },
                "report_id=? AND delete_requested=0", arrayOf(reportId)) == 1)
            // Anchoring the window to the latest transmission is deliberately more
            // conservative than a calendar-day reset and prevents boundary bursts.
            db.execSQL("UPDATE transmission_budget SET count=count+1, window_start=?, boot=?, boot_start_elapsed=? WHERE id=1",
                arrayOf<Any>(now, boot, elapsed))
            db.setTransactionSuccessful()
            ReportClaim(reportId!!, lease, now, elapsed, boot, process, wallDeadline, elapsedDeadline, bytes!!.clone())
        } finally {
            db.endTransaction()
        }
    }

    private fun claimableArgs(auth: Authorization, effective: Boolean, now: Long) = arrayOf(
        auth.generation.toString(), now.toString(), now.toString(),
        (now + SERVER_EXPIRY_MS + 60 * 60 * 1000 + 60_000).toString(),
        auth.disclosure.toString(), if (effective) "1" else "0",
    )

    /**
     * Read-only: no lease, budget or pruning. Lets the uploader skip App Check (Play
     * Integrity) entirely when nothing could be claimed, e.g. while sharing is off.
     */
    internal fun hasClaimableReport(): Boolean = synchronized(lock) {
        val db = database.readableDatabase
        val auth = authorization(db)
        val effective = state(db).effectiveCollection
        val now = clock.wall()
        if (auth.signedOut || auth.disclosure == 0 || auth.origin == null || !validOrigin(auth.origin) || now <= 0) {
            return@synchronized false
        }
        db.rawQuery("SELECT 1 $CLAIMABLE LIMIT 1", claimableArgs(auth, effective, now)).use { it.moveToFirst() }
    }

    /** Check immediately before opening the socket; revocation and expiry fail closed. */
    internal fun canStartClaim(claim: ReportClaim): Boolean = synchronized(lock) {
        val db = database.readableDatabase
        val wall = clock.wall()
        val elapsed = clock.elapsed()
        val boot = clock.boot()
        val auth = authorization(db)
        val effective = state(db).effectiveCollection
        if (auth.signedOut || auth.disclosure == 0 || auth.origin == null || !validOrigin(auth.origin) ||
            wall < claim.issuedWallMillis || wall >= claim.deadlineWallMillis ||
            elapsed < claim.issuedElapsedMillis || elapsed >= claim.deadlineElapsedMillis ||
            clock.process() != claim.process ||
            (claim.boot >= 0 && boot != claim.boot)
        ) return@synchronized false
        val highWall = db.rawQuery("SELECT high_wall FROM transmission_budget WHERE id=1", null)
            .use { if (it.moveToFirst()) it.getLong(0) else return@synchronized false }
        if (wall < highWall) return@synchronized false
        db.rawQuery(
            "SELECT 1 FROM outbox o JOIN receipts r ON r.report_id=o.report_id " +
                "WHERE o.report_id=? AND o.lease_id=? AND r.delete_requested=0 AND o.generation=? " +
                "AND ((o.one_shot=1 AND o.one_shot_disclosure=?) OR (o.one_shot=0 AND CAST(? AS INTEGER)=1))",
            arrayOf(claim.reportId, claim.leaseId, auth.generation.toString(), auth.disclosure.toString(),
                if (effective) "1" else "0"),
        ).use { it.moveToFirst() }
    }

    /** Build-time public origin; independent of sign-in, consent or Dart configuration. */
    internal fun deletionOrigin(): String? = expectedOrigin.takeIf { validOrigin(it) }

    internal fun trustedReportOrigin(): String? = synchronized(lock) {
        val auth = authorization(database.readableDatabase)
        auth.origin?.takeIf { !auth.signedOut && validOrigin(it) }
    }

    /** Register before the final authorization check, so revocation can cancel even before execute. */
    internal fun attachClaimCall(claim: ReportClaim, cancel: () -> Unit): Boolean = synchronized(lock) {
        if (!canStartClaim(claim)) return@synchronized false
        activeCalls[claim.leaseId] = cancel
        true
    }

    internal fun detachClaimCall(claim: ReportClaim) = synchronized(lock) {
        activeCalls.remove(claim.leaseId)
        Unit
    }

    /** Call only after the HTTP call has ended; a retry always requires another claim. */
    internal fun completeClaim(claim: ReportClaim, result: ClaimResult): Unit = synchronized(lock) {
        val db = database.writableDatabase
        if (result == ClaimResult.TERMINAL) {
            db.delete("outbox", "report_id=? AND lease_id=?", arrayOf(claim.reportId, claim.leaseId))
        } else {
            db.execSQL(
                "UPDATE outbox SET lease_id=NULL, lease_boot=NULL, lease_until_elapsed=NULL, lease_until_wall=NULL, lease_process=NULL WHERE report_id=? AND lease_id=?",
                arrayOf(claim.reportId, claim.leaseId),
            )
        }
        Unit
    }

    /** The transport must verify the ACK schema before calling this method. */
    internal fun acknowledgeClaim(claim: ReportClaim, reportId: String, expiryEpochSeconds: Long): Boolean = synchronized(lock) {
        if (reportId != claim.reportId || expiryEpochSeconds !in 1..253402300799L) return@synchronized false
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val receipt = ContentValues().apply { put("server_expiry_seconds", expiryEpochSeconds) }
            if (db.update("receipts", receipt, "report_id=? AND last_claim=?", arrayOf(reportId, claim.leaseId)) != 1) {
                return@synchronized false
            }
            // Preserve the larger lost-ACK horizon and avoid shortening deletion capability retention.
            db.execSQL(
                "UPDATE receipts SET retain_until=MAX(retain_until, ?) WHERE report_id=?",
                arrayOf<Any>(expiryEpochSeconds * 1000 + 60L * 60 * 1000, reportId),
            )
            db.delete("outbox", "report_id=? AND lease_id=?", arrayOf(reportId, claim.leaseId))
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    }
    fun observeLegacy(event: ArrivalDiagnostics.Event) = recordLegacy(event.name)
    fun observeLegacy(outcome: DwellOutcome) = recordLegacy("OUTCOME_${outcome.name}")

    private fun recordLegacy(code: String) {
        enqueueObservation(DropKind.HEALTH) { db, generation ->
            val now = System.currentTimeMillis()
            db.delete("health_events", "captured_at < ? OR captured_at > ?",
                arrayOf((now - RETENTION_MS).toString(), now.toString()))
            if (!contentHasRoom(db, 256)) {
                noteDrop(generation, DropKind.HEALTH)
                return@enqueueObservation
            }
            db.insertOrThrow("health_events", null, ContentValues().apply {
                put("generation", generation); put("captured_at", now)
                put("discovery", "unknown"); put("registration", "unknown"); put("cache", "unknown")
                put("incomplete", 0); put("legacy_code", code)
            })
            db.execSQL("DELETE FROM health_events WHERE id NOT IN (SELECT id FROM health_events ORDER BY id DESC LIMIT 500)")
        }
    }

    fun inspectLegacy(): String = synchronized(lock) {
        val db = database.readableDatabase
        if (!state(db).effectiveCollection) return@synchronized ""
        val now = System.currentTimeMillis()
        db.rawQuery(
            "SELECT legacy_code FROM health_events WHERE legacy_code IS NOT NULL AND captured_at>=? AND captured_at<=? ORDER BY id",
            arrayOf((now - RETENTION_MS).toString(), now.toString()),
        ).use { cursor ->
            buildString { while (cursor.moveToNext()) append(cursor.getString(0)).append('\n') }
        }
    }

    fun clearInspection() {
        enqueueObservation(DropKind.NONE) { db, _ -> db.delete("health_events", null, null) }
    }

    /** Categorical observations are queued without disk or network work on the caller. */
    fun observeHealth(discovery: Discovery, registration: Registration, cache: Cache, incomplete: Boolean) {
        enqueueObservation(DropKind.HEALTH) { db, generation ->
            val now = System.currentTimeMillis()
            db.delete("health_events", "captured_at < ? OR captured_at > ?", arrayOf((now - RETENTION_MS).toString(), now.toString()))
            if (!contentHasRoom(db, 256)) {
                noteDrop(generation, DropKind.HEALTH)
                return@enqueueObservation
            }
            db.insertOrThrow("health_events", null, ContentValues().apply {
                put("generation", generation)
                put("captured_at", now)
                put("discovery", discovery.wire)
                put("registration", registration.wire)
                put("cache", cache.wire)
                put("incomplete", if (incomplete) 1 else 0)
            })
            db.execSQL("DELETE FROM health_events WHERE id NOT IN (SELECT id FROM health_events ORDER BY id DESC LIMIT 500)")
        }
    }

    companion object {
        private const val RETENTION_MS = 48L * 60 * 60 * 1000
        private const val COUNT_ROW_MS = 60L * 60 * 1000
        private const val MAX_ATTEMPT_BYTES = 1_800_000
        private const val DAY_MS = 24L * 60 * 60 * 1000
        // Server keeps a report 90 days after first receipt (diagnostics-store.ts).
        private const val SERVER_EXPIRY_MS = 90L * DAY_MS
        private const val HTTP_DEADLINE_MS = 30_000L
        private const val DISABLED = -1L
        private const val UNKNOWN = -2L
        // Shared by claimNextReport and hasClaimableReport; args from claimableArgs.
        private const val CLAIMABLE = """FROM outbox o JOIN receipts r ON r.report_id=o.report_id
            WHERE o.generation=? AND o.payload IS NOT NULL AND o.captured_at<=?
            AND o.expires_at>? AND r.delete_requested=0 AND length(r.capability)=32
            AND r.retain_until>=?
            AND ((o.one_shot=1 AND o.one_shot_disclosure=?) OR (o.one_shot=0 AND CAST(? AS INTEGER)=1))"""
        private val PROCESS_ID = UUID.randomUUID().toString()
        private val PROCESS_START_ELAPSED = SystemClock.elapsedRealtime()
        @Volatile private var instance: DiagnosticsController? = null

        fun get(context: Context): DiagnosticsController = instance ?: synchronized(this) {
            instance ?: DiagnosticsController(
                DiagnosticsDatabase(context.applicationContext),
                context.getString(R.string.diagnostics_expected_origin),
                ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(128)),
            ).also { controller ->
                instance = controller
                // A cold receiver never waits for SQLite. Observations submitted before
                // this completes queue behind it and are judged by the state it reads.
                controller.bootstrap()
            }
        }
    }
}
