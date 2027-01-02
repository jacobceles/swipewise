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
 * Upload work is serialized by [DiagnosticsWorker] (one unique work name), so
 * claims never race each other; only revocation and deletion run concurrently.
 */
internal class DiagnosticsController internal constructor(
    private val database: DiagnosticsDatabase,
    private val expectedOrigin: String,
    private val writer: Executor,
    private val clock: ClaimClock = object : ClaimClock {
        override fun wall() = System.currentTimeMillis()
        override fun elapsed() = SystemClock.elapsedRealtime()
        override fun boot() = BootIdentity.getBootCount(database.appContext)
    },
    private val headerSource: () -> ReportHeader = { DiagnosticsEnvironment.capture(database.appContext) },
) {
    /** The version recording attempts now. An update restarts the process, so it is read once. */
    private val recorder: Version by lazy { headerSource().version }

    /** Wall clock for every retention and outcome time; boot/elapsed only end dead attempts. */
    internal interface ClaimClock {
        fun wall(): Long
        fun elapsed(): Long
        fun boot(): Int
    }
    enum class DisclosureAction { NONE, CONTINUE_WITH, CONTINUE_WITHOUT }
    enum class Discovery(val wire: String) { UNKNOWN("unknown"), AVAILABLE("available"), CACHE_ONLY("cache_only"), UNAVAILABLE("unavailable") }
    enum class Registration(val wire: String) { UNKNOWN("unknown"), REGISTERED("registered"), PARTIAL("partial"), UNAVAILABLE("unavailable") }
    enum class Cache(val wire: String) { UNKNOWN("unknown"), HIT("hit"), MISS("miss"), EXPIRED("expired") }
    enum class FailureReason { OFFLINE, SERVER, PAUSED, UNAVAILABLE }

    /** The last upload run that tried to send; [state] is idle, sending, sent or failed. */
    data class LastUpload(val state: String, val finishedAt: Long?, val failureReason: FailureReason?)

    data class State(
        val sharingPreference: Boolean,
        val disclosureRequired: Boolean,
        val effectiveCollection: Boolean,
        val blockedReason: String,
        val pendingAttempts: Int,
        val pendingReports: Int,
        val deletionReceipts: Int,
        val deletionStatus: String,
        val lastUpload: LastUpload,
    ) {
        fun toMap(): Map<String, Any?> = mapOf(
            "sharingPreference" to sharingPreference,
            "disclosureRequired" to disclosureRequired,
            "effectiveCollection" to effectiveCollection,
            "blockedReason" to blockedReason,
            "pendingAttempts" to pendingAttempts,
            "pendingReports" to pendingReports,
            "deletionReceipts" to deletionReceipts,
            "deletionStatus" to deletionStatus,
            "lastUpload" to mapOf(
                "state" to lastUpload.state,
                "finishedAt" to lastUpload.finishedAt,
                "failureReason" to lastUpload.failureReason?.name?.lowercase(java.util.Locale.ROOT),
            ),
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
    @Volatile private var sending = false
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
        fun count(sql: String, args: Array<String>? = null): Int =
            db.rawQuery(sql, args).use { c -> c.moveToFirst(); c.getLong(0).coerceIn(0, 65535).toInt() }
        val last = db.rawQuery("SELECT state, finished_at, failure_reason FROM upload_outcome WHERE id=1", null).use { c ->
            if (!c.moveToFirst()) LastUpload("idle", null, null)
            else LastUpload(c.getString(0), c.getLong(1), c.getString(2)?.let { name ->
                FailureReason.entries.firstOrNull { it.name == name } ?: FailureReason.UNAVAILABLE
            })
        }
        val deletes = count("SELECT COUNT(*) FROM receipts WHERE delete_requested=1")
        return State(
            auth.preference != false, disclosureRequired, effective, reason,
            // Exactly what an upload sends: packageable attempts plus those already packaged.
            count("SELECT (SELECT COUNT(*) $SENDABLE_ATTEMPTS) + (SELECT COALESCE(SUM(attempt_count),0) FROM outbox)",
                sendableArgs(auth.generation, clock.wall())),
            count("SELECT COUNT(*) FROM outbox"),
            // What Delete sent reports deletes on the server; unsent ones are only discarded.
            count("SELECT COUNT(*) FROM receipts WHERE sent=1"),
            if (deletes == 0) "idle" else "queued",
            if (sending) LastUpload("sending", last.finishedAt, null) else last,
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

    /**
     * Advances the generation and discards pending content. Receipts of reports that
     * were never transmitted go too: nothing exists server-side to delete. With
     * [keepOneShot] (turning sharing back on), explicitly sent problem reports stay queued.
     */
    private fun revoke(
        db: SQLiteDatabase,
        clearDisclosure: Boolean = false,
        signedOut: Boolean = false,
        keepOneShot: Boolean = false,
    ) {
        activeGeneration.set(DISABLED)
        rejected.set(Drops(-1))
        if (!keepOneShot) {
            activeCalls.values.toList().forEach { try { it() } catch (_: Exception) {} }
            activeCalls.clear()
        }
        db.execSQL(
            "UPDATE authorization SET generation=generation+1, eligible_version=CASE WHEN ? THEN 0 ELSE eligible_version END, signed_out=? WHERE id=1",
            arrayOf(if (clearDisclosure) 1 else 0, if (signedOut) 1 else 0),
        )
        db.delete("health_events", null, null)
        db.delete("attempts", null, null)
        db.delete("attempt_counts", null, null)
        db.delete("registration_counters", null, null)
        db.delete("outbox", if (keepOneShot) "one_shot=0" else null, null)
        db.execSQL("DELETE FROM receipts WHERE sent=0 AND report_id NOT IN (SELECT report_id FROM outbox)")
        AlertFeedback.clear(database.appContext)
        ArrivalObserver.clearCarSpeed(database.appContext)
    }

    /** Cheap hot-path hint: false only when collection is known to be off (UNKNOWN still records). */
    internal fun mayRecord(): Boolean = activeGeneration.get() != DISABLED

    /** Whether collection is effectively on, read from disk. */
    internal fun collecting(): Boolean = synchronized(lock) { state(database.readableDatabase).effectiveCollection }

    fun getState(): State = synchronized(lock) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val now = clock.wall()
            pruneOutbox(db, now)
            pruneReceipts(db, now)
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
        // Off revokes. On after off starts a fresh generation, keeping queued problem reports.
        if (!enabled) revoke(db, signedOut = old.signedOut)
        else if (old.preference == false) revoke(db, signedOut = old.signedOut, keepOneShot = true)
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
        // Never transmitted means nothing exists server-side.
        db.execSQL("DELETE FROM receipts WHERE delete_requested=1 AND sent=0")
    }

    /**
     * With automatic sharing on, the problem report carries every finished pending
     * attempt, and [attemptRef] (a local attempt row) links the feedback to one of
     * them. With sharing off, an explicit one-shot authorizes only this report: no
     * history, no attempts, no collection generation. Runs off-main.
     */
    fun reportIssue(
        label: DiagnosticsReport.FeedbackLabel,
        offset: DiagnosticsReport.Offset?,
        authorizeOneShot: Boolean,
        attemptRef: Long? = null,
    ): State = mutate { db ->
        val auth = authorization(db)
        val effective = state(db).effectiveCollection
        require(effective || authorizeOneShot)
        require(!auth.signedOut && auth.disclosure in 1..65535 && auth.origin != null && validOrigin(auth.origin))
        val feedback = DiagnosticsReport.Feedback(label, arrivalOffset = offset)
        if (effective) {
            checkNotNull(freeze(db, auth, headerSource(), feedback, attemptRef))
            return@mutate
        }
        val now = clock.wall()
        pruneOutbox(db, now)
        pruneReceipts(db, now)
        check(receiptCount(db) < DiagnosticsDatabase.MAX_RECEIPTS)
        val header = headerSource()
        val health = DiagnosticsReport.Health(Discovery.UNKNOWN, Registration.UNKNOWN, Cache.UNKNOWN, 0, 0, 0, false)
        val content = DiagnosticsReport.Content(
            auth.disclosure, header.appBuild, header.arrivalPolicyVersion, header.manufacturer,
            header.androidApi, header.capabilities, health, emptyList(), feedback,
        )
        insertReport(db, auth, now, now + RETENTION_MS, content, oneShot = true)
    }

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
        val contextSource: ContextSource? = null,
        val returnRound: Int? = null,
        val fenceRadius: DiagnosticsReport.FenceRadius? = null,
        /// One-way hash of the store area's id; matches its exit to this attempt, never sent.
        val fenceKey: String? = null,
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
        // Other generations are never sent (revoke deletes them; older builds may not have).
        db.delete("attempts", "generation<>? OR captured_at < ? OR captured_at > ?", args)
    }

    private fun pruneOutbox(db: SQLiteDatabase, now: Long) {
        db.delete("outbox", "expires_at<=? OR captured_at>?", arrayOf(now.toString(), now.toString()))
    }

    /**
     * Wall clock only. A receipt goes once its report is no longer pending and either
     * was never transmitted (nothing to delete server-side) or outlived the server copy.
     */
    private fun pruneReceipts(db: SQLiteDatabase, now: Long) {
        db.execSQL(
            "DELETE FROM receipts WHERE report_id NOT IN (SELECT report_id FROM outbox) AND (sent=0 OR retain_until<=?)",
            arrayOf<Any>(now),
        )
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
            val now = clock.wall()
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
                .put("capabilities", start.capabilities.json())
                .apply { start.contextSource?.let { put("contextSource", it.name.lowercase(java.util.Locale.ROOT)) } }
                .apply { start.returnRound?.let { put("returnRound", it) } }
                .apply { start.fenceRadius?.let { put("fenceRadiusBucket", it.name.lowercase(java.util.Locale.ROOT)) } }
                .toString()
            if (!contentHasRoom(db, summary.toByteArray(Charsets.UTF_8).size + 128)) {
                db.execSQL("UPDATE attempt_counts SET dropped=MIN(65535,dropped+1) WHERE id=?", arrayOf(row))
                return@enqueueObservation
            }
            db.insertWithOnConflict("attempts", null, ContentValues().apply {
                put("token", token); put("generation", generation); put("captured_at", now)
                put("summary", summary); put("outcome", "incomplete"); put("notification", "unknown")
                start.fenceKey?.let { put("fence_key", it) }
                put("app_build", recorder.appBuild); put("policy_version", recorder.arrivalPolicy)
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
            pruneAttempts(db, clock.wall())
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
            pruneAttempts(db, clock.wall())
            db.update("attempts", ContentValues().apply {
                put("outcome", outcome.name.lowercase(java.util.Locale.ROOT))
                put("notification", notification.name.lowercase(java.util.Locale.ROOT))
                put("finished", 1)
                // A posted alert's departure is watched for CarSpeedGap.WINDOW_MS; its unalerted
                // stay, even one seen while it was still checking, is not.
                if (notification == DiagnosticsReport.Notification.SUBMITTED) {
                    put("posted_at", clock.wall())
                    putNull("fence_key"); putNull("unalerted_stay")
                }
            }, "token=? AND generation=? AND finished=0", arrayOf(token.toString(), generation.toString()))
        }
    }

    /**
     * A fix at [DiagnosticsReport.CarSpeedGap.CAR_SPEED_MPS] or faster, sampled at [sampleWallMs]
     * ([sampleNanos] on [boot]): remembered for [ArrivalObserver.lastCarSpeed], and the first one
     * after a posted alert sets its departure. Only a bucket of the gap is kept. Written here,
     * after the authorization check and under the lock, so nothing is kept while collection is off.
     */
    fun observeCarSpeed(sampleWallMs: Long, boot: Int, sampleNanos: Long) {
        enqueueObservation(DropKind.EVENT) { db, generation ->
            ArrivalObserver.rememberCarSpeed(database.appContext, boot, sampleNanos)
            db.rawQuery(
                "SELECT id, posted_at FROM attempts WHERE generation=? AND posted_at IS NOT NULL AND departure IS NULL " +
                    "AND posted_at<=? AND posted_at>=?",
                arrayOf(generation.toString(), sampleWallMs.toString(),
                    (sampleWallMs - DiagnosticsReport.CarSpeedGap.WINDOW_MS).toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    val gap = DiagnosticsReport.CarSpeedGap.of(sampleWallMs - c.getLong(1))
                    db.execSQL("UPDATE attempts SET departure=? WHERE id=?",
                        arrayOf<Any>(gap.name.lowercase(java.util.Locale.ROOT), c.getLong(0)))
                }
            }
        }
    }

    /**
     * The phone was first seen leaving a posted alert's spot at [sampleWallMs] (a reliable EXIT of
     * the visit's fence, or 250 m behind it): sets the stay of alerts posted before it. Only a
     * bucket of the gap is kept.
     */
    fun observeStay(sampleWallMs: Long) {
        enqueueObservation(DropKind.EVENT) { db, generation ->
            db.rawQuery(
                "SELECT id, posted_at FROM attempts WHERE generation=? AND posted_at IS NOT NULL AND stay IS NULL " +
                    "AND posted_at<=? AND posted_at>=?",
                arrayOf(generation.toString(), sampleWallMs.toString(),
                    (sampleWallMs - DiagnosticsReport.CarSpeedGap.WINDOW_MS).toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    db.execSQL("UPDATE attempts SET stay=? WHERE id=?", arrayOf<Any>(
                        DiagnosticsReport.Stay.of(sampleWallMs - c.getLong(1)).name.lowercase(java.util.Locale.ROOT), c.getLong(0)))
                }
            }
        }
    }

    /**
     * The alert posted by attempt [token] was withdrawn by a car-speed departure ([healed]), or
     * its visit ended more than 250 m away (not). The first ending counts, within
     * [DiagnosticsReport.CarSpeedGap.WINDOW_MS] of the post; queued after the attempt's finish.
     */
    fun observeHealed(token: Long, healed: Boolean, sampleWallMs: Long) {
        enqueueObservation(DropKind.EVENT) { db, generation ->
            db.execSQL("UPDATE attempts SET healed=? WHERE token=? AND generation=? AND posted_at IS NOT NULL " +
                "AND healed IS NULL AND posted_at<=? AND posted_at>=?", arrayOf<Any>(if (healed) 1 else 0, token, generation,
                sampleWallMs, sampleWallMs - DiagnosticsReport.CarSpeedGap.WINDOW_MS))
        }
    }

    /**
     * The alert of attempt [token] was posted silently ([DiagnosticsReport.Buzz.PENDING]), or its
     * buzz ended as [buzz], because of [proof]. Only the first ending counts, and only for an
     * alert posted silently.
     */
    fun observeBuzz(token: Long, buzz: DiagnosticsReport.Buzz, proof: DiagnosticsReport.ArrivalProof? = null,
        rolledIn: Boolean? = null) {
        enqueueObservation(DropKind.EVENT) { db, generation ->
            val before = if (buzz == DiagnosticsReport.Buzz.PENDING) "buzz IS NULL" else "buzz='pending'"
            db.update("attempts", ContentValues().apply {
                put("buzz", buzz.name.lowercase(java.util.Locale.ROOT))
                proof?.let { put("arrival_proof", it.name.lowercase(java.util.Locale.ROOT)) }
                rolledIn?.let { put("rolled_in", it) }
            }, "token=? AND generation=? AND $before", arrayOf(token.toString(), generation.toString()))
        }
    }

    /**
     * The alert of attempt [token] was posted at an ordinary store: the [proof] that made it loud
     * at once, whether steps could be read, and whether activity recognition missed the drive.
     */
    fun observeArrival(token: Long, proof: DiagnosticsReport.ArrivalProof?, stepsReadable: Boolean?, activitySilent: Boolean?) {
        if (proof == null && stepsReadable == null && activitySilent == null) return
        enqueueObservation(DropKind.EVENT) { db, generation ->
            db.update("attempts", ContentValues().apply {
                proof?.let { put("arrival_proof", it.name.lowercase(java.util.Locale.ROOT)) }
                stepsReadable?.let { put("steps_readable", it) }
                activitySilent?.let { put("activity_silent", it) }
            }, "token=? AND generation=?", arrayOf(token.toString(), generation.toString()))
        }
    }

    /**
     * A fresh, sharp fix sampled at [sampleWallMs] was reliably outside the store areas whose
     * hashed ids are [fenceKeys]: sets the stay of unalerted attempts started on them before it,
     * and forgets their keys. Only a bucket of the gap is kept.
     */
    fun observeUnalertedStay(fenceKeys: Set<String>, sampleWallMs: Long) {
        if (fenceKeys.isEmpty()) return
        enqueueObservation(DropKind.EVENT) { db, generation ->
            db.rawQuery(
                "SELECT id, captured_at FROM attempts WHERE generation=? AND posted_at IS NULL AND unalerted_stay IS NULL " +
                    "AND fence_key IN (${fenceKeys.joinToString(",") { "?" }}) AND captured_at<=? AND captured_at>=?",
                arrayOf(generation.toString(), *fenceKeys.toTypedArray(), sampleWallMs.toString(),
                    (sampleWallMs - DiagnosticsReport.CarSpeedGap.WINDOW_MS).toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    db.execSQL("UPDATE attempts SET unalerted_stay=?, fence_key=NULL WHERE id=?", arrayOf<Any>(
                        DiagnosticsReport.Stay.of(sampleWallMs - c.getLong(1)).name.lowercase(java.util.Locale.ROOT), c.getLong(0)))
                }
            }
        }
    }

    /** Store areas replaced or removed: their open unalerted stays can no longer be seen. */
    fun fencesRemoved(fenceKeys: Set<String>) {
        if (fenceKeys.isEmpty()) return
        enqueueObservation(DropKind.EVENT) { db, _ ->
            db.execSQL("UPDATE attempts SET fence_key=NULL WHERE fence_key IN (${fenceKeys.joinToString(",") { "?" }})",
                fenceKeys.toTypedArray())
        }
    }

    fun allFencesRemoved() {
        enqueueObservation(DropKind.EVENT) { db, _ -> db.execSQL("UPDATE attempts SET fence_key=NULL") }
    }

    data class Version(val appBuild: Int, val arrivalPolicy: Int)

    data class ReportHeader(
        val appBuild: Int,
        val arrivalPolicyVersion: Int,
        val manufacturer: DiagnosticsReport.Manufacturer,
        val androidApi: Int,
        val capabilities: DiagnosticsReport.Capabilities,
    ) {
        val version get() = Version(appBuild, arrivalPolicyVersion)
    }

    private fun receiptCount(db: SQLiteDatabase): Int =
        db.rawQuery("SELECT COUNT(*) FROM receipts", null).use { it.moveToFirst(); it.getInt(0) }

    private fun encode(capability: ByteArray): String =
        Base64.encodeToString(capability, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)

    /** Immutable payload and its privacy receipt commit together. */
    private fun insertReport(
        db: SQLiteDatabase,
        auth: Authorization,
        now: Long,
        expiresAt: Long,
        content: DiagnosticsReport.Content,
        oneShot: Boolean = false,
        reportId: String = UUID.randomUUID().toString(),
        capability: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) },
    ): String {
        val payload = DiagnosticsReport.serialize(reportId, encode(capability), content)
        check(contentHasRoom(db, payload.size + 1024))
        db.insertOrThrow("outbox", null, ContentValues().apply {
            put("report_id", reportId); put("generation", auth.generation); put("captured_at", now)
            put("expires_at", expiresAt); put("payload", payload); put("attempt_count", content.attempts.size)
            put("one_shot", if (oneShot) 1 else 0)
            if (oneShot) put("one_shot_disclosure", auth.disclosure)
        })
        db.insertOrThrow("receipts", null, ContentValues().apply {
            put("report_id", reportId); put("capability", capability); put("retain_until", now + RECEIPT_MS)
        })
        return reportId
    }

    private class Selected(
        val id: Long, val capturedAt: Long, val attempt: DiagnosticsReport.Attempt, val droppedEvents: Int, val version: Version,
    )

    /**
     * Packages every finished pending attempt of one version, the latest health and the drop
     * counters into one report; the next report holds what did not fit in 128 KiB. A report
     * names one version, so attempts an older one recorded before an update go first, in a
     * report of their own without this version's health and counters. Each call gets
     * new report-scoped IDs. Returns null when there is nothing to report or no
     * receipt capacity. Caller holds the lock and a transaction.
     */
    private fun freeze(
        db: SQLiteDatabase,
        auth: Authorization,
        header: ReportHeader,
        feedback: DiagnosticsReport.Feedback? = null,
        attemptRef: Long? = null,
    ): String? {
        val now = clock.wall()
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
        pruneCounters(db, now)
        pruneOutbox(db, now)
        pruneReceipts(db, now)
        if (receiptCount(db) >= DiagnosticsDatabase.MAX_RECEIPTS) return null

        val rows = mutableListOf<Selected>()
        // An attempt with a feedback label, due or still in its Undo window, goes only in that
        // label's report, so the label can link to it.
        val labelled = AlertFeedback.labelledTokens(database.appContext)
        db.rawQuery(
            "SELECT id, captured_at, summary, outcome, notification, incomplete, dropped_events, posted_at, departure, token, stay, " +
                "healed, fence_key, unalerted_stay, app_build, policy_version, buzz, " +
                "arrival_proof, steps_readable, activity_silent, rolled_in " +
                "$SENDABLE_ATTEMPTS ORDER BY id LIMIT ${DiagnosticsReport.MAX_ATTEMPTS}",
            sendableArgs(auth.generation, now),
        ).use { c ->
            while (c.moveToNext()) {
                val events = JSONArray()
                db.rawQuery("SELECT payload FROM attempt_events WHERE attempt_id=? ORDER BY seq", arrayOf(c.getLong(0).toString()))
                    .use { e -> while (e.moveToNext()) events.put(JSONObject(e.getString(0))) }
                val stored = JSONObject(c.getString(2)).put("outcome", c.getString(3))
                    .put("notification", c.getString(4)).put("incomplete", c.getInt(5) != 0).put("events", events)
                // A posted alert's departure and stay: as seen, "none" once the window is over
                // with none seen, absent while the window is still open.
                if (!c.isNull(7) && c.getString(4) == "submitted") {
                    val over = now - c.getLong(7) > DiagnosticsReport.CarSpeedGap.WINDOW_MS
                    (c.getString(8) ?: "none".takeIf { over })?.let { stored.put("departureBucket", it) }
                    (c.getString(10) ?: "none".takeIf { over })?.let { stored.put("stayBucket", it) }
                    (if (c.isNull(11)) false.takeIf { over } else c.getInt(11) != 0)?.let { stored.put("healed", it) }
                    c.getString(16)?.let { stored.put("buzz", it) }
                    c.getString(17)?.let { stored.put("arrivalProof", it) }
                    if (!c.isNull(18)) stored.put("stepsReadable", c.getInt(18) != 0)
                    if (!c.isNull(19)) stored.put("activitySilent", c.getInt(19) != 0)
                    if (!c.isNull(20)) stored.put("rolledIn", c.getInt(20) != 0)
                } else if (c.getString(4) != "submitted") {
                    // An unalerted attempt's stay: as seen, "none" once its window is over with its
                    // store area still watched, absent otherwise.
                    val over = now - c.getLong(1) > DiagnosticsReport.CarSpeedGap.WINDOW_MS
                    (c.getString(13) ?: "none".takeIf { over && !c.isNull(12) })?.let { stored.put("unalertedStayBucket", it) }
                }
                val attempt = DiagnosticsReport.attemptFromStored(
                    stored, UUID.randomUUID().toString(), DiagnosticsReport.startedOffsetSeconds(now, c.getLong(1)),
                )
                if (c.getLong(0) == attemptRef || c.getLong(9) !in labelled) {
                    rows.add(Selected(c.getLong(0), c.getLong(1), attempt, c.getInt(6), Version(c.getInt(14), c.getInt(15))))
                }
            }
        }
        // The labelled attempt goes first, so a split report cannot leave it behind.
        rows.sortBy { it.id != attemptRef }
        // Feedback takes its own attempt's version; without one it is about the app as it is now.
        val version = rows.firstOrNull()?.takeIf { feedback == null || it.id == attemptRef }?.version ?: header.version
        rows.retainAll { it.version == version }
        // Health and counters belong to the current version's report; for an older one, no
        // generation matches (they start at 1), so they are neither read nor deleted.
        val generation = if (version == header.version) auth.generation.toString() else "0"
        val window = arrayOf(generation, (now - RETENTION_MS).toString(), now.toString())
        var earliest = rows.minOfOrNull { it.capturedAt } ?: now
        var countedDrops = 0
        var countedDroppedEvents = 0
        var countedIncomplete = false
        db.rawQuery(
            "SELECT MIN(65535,COALESCE(SUM(dropped),0)), MIN(65535,COALESCE(SUM(dropped_events),0)), " +
                "COALESCE(MAX(incomplete),0), MIN(captured_at) FROM attempt_counts " +
                "WHERE generation=? AND captured_at>=? AND captured_at<=?",
            window,
        ).use {
            it.moveToFirst()
            countedDrops = it.getInt(0)
            countedDroppedEvents = it.getInt(1)
            countedIncomplete = it.getInt(2) != 0
            if (!it.isNull(3)) earliest = minOf(earliest, it.getLong(3))
        }
        var registrationHealth: DiagnosticsReport.RegistrationHealth? = null
        val health = db.rawQuery(
            "SELECT discovery, registration, cache, incomplete, captured_at, registration_detail FROM health_events " +
                "WHERE generation=? AND legacy_code IS NULL ORDER BY id DESC LIMIT 1",
            arrayOf(generation),
        ).use { c ->
            if (!c.moveToFirst()) null else {
                earliest = minOf(earliest, c.getLong(4))
                registrationHealth = c.getString(5)?.let { DiagnosticsReport.RegistrationHealth.fromStored(it) }
                listOf(c.getString(0), c.getString(1), c.getString(2)) to (c.getInt(3) != 0)
            }
        }
        val counters = mutableMapOf<String, Int>()
        db.rawQuery(
            "SELECT kind, COUNT(*), MIN(captured_at) FROM registration_counters " +
                "WHERE generation=? AND captured_at>=? AND captured_at<=? GROUP BY kind",
            window,
        ).use { c ->
            while (c.moveToNext()) {
                counters[c.getString(0)] = c.getInt(1)
                earliest = minOf(earliest, c.getLong(2))
            }
        }
        val summary = if (counters.isEmpty()) null else DiagnosticsReport.RegistrationSummary(
            counters[RegistrationCount.OK.wire] ?: 0, counters[RegistrationCount.PARTIAL.wire] ?: 0,
            counters[RegistrationCount.DEFERRED_DRIVING.wire] ?: 0, counters[RegistrationCount.FAILED.wire] ?: 0,
            counters[RegistrationCount.BOUNDARY_EXIT.wire] ?: 0, counters[RegistrationCount.VEHICLE_EXIT.wire] ?: 0,
        )

        if (rows.isEmpty() && health == null && summary == null && feedback == null && !countedIncomplete &&
            countedDrops == 0 && countedDroppedEvents == 0
        ) return null

        val reportId = UUID.randomUUID().toString()
        val capability = ByteArray(32).also { SecureRandom().nextBytes(it) }
        // Largest prefix that fits by size (wire JSON is ASCII); the loop below confirms it.
        var included = 0
        var estimate = ENVELOPE_BYTES
        while (included < rows.size) {
            val size = rows[included].attempt.json().toString().length + 1
            if (estimate + size > DiagnosticsReport.MAX_BYTES) break
            estimate += size
            included++
        }
        if (included == 0 && rows.isNotEmpty()) included = 1
        var content: DiagnosticsReport.Content
        while (true) {
            val selected = rows.take(included)
            val droppedEvents = (countedDroppedEvents + selected.sumOf { it.droppedEvents }).coerceAtMost(65535)
            val linked = attemptRef?.let { ref -> selected.firstOrNull { it.id == ref }?.attempt?.attemptId }
            content = DiagnosticsReport.Content(
                auth.disclosure, version.appBuild, version.arrivalPolicy, header.manufacturer,
                header.androidApi, header.capabilities,
                DiagnosticsReport.Health(
                    health?.let { Discovery.entries.first { d -> d.wire == it.first[0] } } ?: Discovery.UNKNOWN,
                    health?.let { Registration.entries.first { r -> r.wire == it.first[1] } } ?: Registration.UNKNOWN,
                    health?.let { Cache.entries.first { c -> c.wire == it.first[2] } } ?: Cache.UNKNOWN,
                    (included + countedDrops).coerceAtMost(65535), countedDrops, droppedEvents,
                    countedIncomplete || countedDrops > 0 || droppedEvents > 0 || health?.second == true ||
                        selected.any { it.attempt.incomplete } || included < rows.size,
                    registrationHealth,
                    summary,
                ),
                selected.map { it.attempt },
                feedback?.copy(attemptId = linked),
            )
            try {
                DiagnosticsReport.serialize(reportId, encode(capability), content)
                break
            } catch (e: IllegalArgumentException) {
                // Over 128 KiB: what does not fit stays for the next report. A
                // single attempt that cannot fit fails loudly rather than looping.
                if (included <= 1) throw e
                included--
            }
        }
        rows.take(included).forEach { db.delete("attempts", "id=?", arrayOf(it.id.toString())) }
        db.delete("health_events", "generation=?", arrayOf(generation))
        db.delete("attempt_counts", "generation=?", arrayOf(generation))
        db.delete("registration_counters", "generation=?", arrayOf(generation))
        return insertReport(db, auth, now, minOf(now, earliest) + RETENTION_MS, content,
            reportId = reportId, capability = capability)
    }

    /**
     * Runs off-main. Freezes everything pending, one transaction per report, and
     * returns how many reports it made: one, unless 128 KiB forced a split. The
     * worker sends them all in the same run.
     */
    fun freezePendingReports(header: ReportHeader): Int {
        var count = 0
        while (freezeOne(header) != null) count++
        return count
    }

    private fun freezeOne(header: ReportHeader): String? = synchronized(lock) {
        val db = database.writableDatabase
        db.beginTransaction()
        var flushed: Drops? = null
        var committed = false
        // One feedback label per report, once its Undo window is over, linked to its attempt
        // when that attempt is still pending; otherwise it goes unlinked. freeze holds the
        // attempts of the other labels for their own reports. A label waits with its attempt
        // while that one still awaits its buzz.
        var label: Long? = null
        try {
            val auth = authorization(db)
            if (!state(db).effectiveCollection) return@synchronized null
            flushed = flushDrops(db, auth.generation)
            val due = AlertFeedback.allDue(database.appContext, clock.elapsed(), clock.boot()).firstOrNull {
                db.rawQuery("SELECT 1 FROM attempts WHERE token=? AND generation=? AND $AWAITS_BUZZ",
                    arrayOf(it.token.toString(), auth.generation.toString(), buzzWindowStart(clock.wall())))
                    .use { c -> !c.moveToFirst() }
            }
            val ref = due?.let {
                db.rawQuery("SELECT id FROM attempts WHERE token=? AND generation=?",
                    arrayOf(it.token.toString(), auth.generation.toString())).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
            }
            label = due?.token
            val feedback = due?.let { DiagnosticsReport.Feedback(it.label) }
            freeze(db, auth, header, feedback, ref).also {
                db.setTransactionSuccessful()
                committed = true
                if (it == null) label = null // No room for a report: the label waits.
            }
        } finally {
            db.endTransaction()
            if (committed) consumeDrops(flushed)
            if (committed) label?.let { AlertFeedback.remove(database.appContext, it) }
        }
    }

    internal class ReportClaim(val reportId: String, private val frozenBytes: ByteArray) {
        fun bytes(): ByteArray = frozenBytes.clone()
    }

    enum class Sendable { NONE, PAUSED, READY }

    private class Candidate(val reportId: String, val payload: ByteArray)

    private fun claimableArgs(auth: Authorization, effective: Boolean, now: Long) = arrayOf(
        now.toString(), now.toString(), auth.disclosure.toString(), auth.generation.toString(), if (effective) "1" else "0",
    )

    /** Read-only. The oldest sendable report; a run loops until there is none. */
    private fun next(db: SQLiteDatabase, now: Long): Pair<Sendable, Candidate?> {
        val auth = authorization(db)
        val effective = state(db).effectiveCollection
        val pending = db.rawQuery("SELECT 1 FROM outbox LIMIT 1", null).use { it.moveToFirst() }
        val candidate = if (auth.signedOut || auth.disclosure == 0 || auth.origin == null || !validOrigin(auth.origin)) null
            else db.rawQuery(
                "SELECT o.report_id, o.payload $CLAIMABLE ORDER BY o.captured_at, o.rowid LIMIT 1",
                claimableArgs(auth, effective, now),
            ).use { c -> if (c.moveToFirst()) Candidate(c.getString(0), c.getBlob(1)) else null }
        return when {
            candidate != null -> Sendable.READY
            pending -> Sendable.PAUSED
            else -> Sendable.NONE
        } to candidate
    }

    /** Lets the uploader skip App Check (Play Integrity) when nothing could be claimed. */
    internal fun sendable(): Sendable = synchronized(lock) { next(database.readableDatabase, clock.wall()).first }

    /**
     * Grant one prospective HTTP transmission and mark the receipt as possibly sent.
     * Token acquisition must happen before this call.
     */
    internal fun claimNextReport(): ReportClaim? = synchronized(lock) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val now = clock.wall()
            pruneOutbox(db, now)
            pruneReceipts(db, now)
            val candidate = next(db, now).second
            if (candidate != null) {
                check(db.update("receipts", ContentValues().apply { put("sent", 1) },
                    "report_id=? AND delete_requested=0", arrayOf(candidate.reportId)) == 1)
            }
            db.setTransactionSuccessful()
            candidate?.let { ReportClaim(it.reportId, it.payload) }
        } finally {
            db.endTransaction()
        }
    }

    /** Check immediately before opening the socket; revocation and expiry fail closed. */
    private fun canStartClaim(claim: ReportClaim): Boolean {
        val db = database.readableDatabase
        val auth = authorization(db)
        val effective = state(db).effectiveCollection
        if (auth.signedOut || auth.disclosure == 0 || auth.origin == null || !validOrigin(auth.origin)) return false
        return db.rawQuery("SELECT 1 $CLAIMABLE AND o.report_id=?",
            claimableArgs(auth, effective, clock.wall()) + claim.reportId).use { it.moveToFirst() }
    }

    /**
     * Build-time public origin; independent of sign-in, consent or Dart configuration.
     * Deletions and the daily health check use it.
     */
    internal fun deletionOrigin(): String? = expectedOrigin.takeIf { validOrigin(it) }

    /**
     * The daily health check is due once 24 h (wall clock) have passed since the last
     * acknowledged one, or at once if there was none or the clock went back before it.
     * Not consent-gated and never part of [State]: the app does not show it.
     */
    internal fun healthCheckDue(): Boolean = synchronized(lock) {
        val now = clock.wall()
        database.readableDatabase.rawQuery("SELECT sent_at FROM health_check WHERE id=1", null).use { c ->
            !c.moveToFirst() || c.getLong(0) > now || now - c.getLong(0) >= DAY_MS
        }
    }

    /** Call only after a verified ACK of a health check. */
    internal fun recordHealthCheckSent(): Unit = synchronized(lock) {
        database.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO health_check (id, sent_at) VALUES (1, ?)", arrayOf<Any>(clock.wall()),
        )
    }

    internal fun trustedReportOrigin(): String? = synchronized(lock) {
        val auth = authorization(database.readableDatabase)
        auth.origin?.takeIf { !auth.signedOut && validOrigin(it) }
    }

    /** Register before the final authorization check, so revocation can cancel even before execute. */
    internal fun attachClaimCall(claim: ReportClaim, cancel: () -> Unit): Boolean = synchronized(lock) {
        if (!canStartClaim(claim)) return@synchronized false
        activeCalls[claim.reportId] = cancel
        true
    }

    internal fun detachClaimCall(claim: ReportClaim) = synchronized(lock) {
        activeCalls.remove(claim.reportId)
        Unit
    }

    /** Invalid, oversized or conflicting content: drop the upload, keep the receipt. */
    internal fun dropClaim(claim: ReportClaim): Unit = synchronized(lock) {
        database.writableDatabase.delete("outbox", "report_id=?", arrayOf(claim.reportId))
    }

    /** The transport must verify the ACK schema before calling this method. */
    internal fun acknowledgeClaim(claim: ReportClaim, reportId: String, expiryEpochSeconds: Long): Boolean = synchronized(lock) {
        if (reportId != claim.reportId || expiryEpochSeconds !in 1..253402300799L) return@synchronized false
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val sent = db.rawQuery("SELECT 1 FROM receipts WHERE report_id=? AND sent=1", arrayOf(reportId))
                .use { it.moveToFirst() }
            if (!sent) return@synchronized false
            // Keep the capability until the server's own expiry plus its cleanup hour.
            db.execSQL(
                "UPDATE receipts SET retain_until=MAX(retain_until, ?) WHERE report_id=?",
                arrayOf<Any>(expiryEpochSeconds * 1000 + 60L * 60 * 1000, reportId),
            )
            db.delete("outbox", "report_id=?", arrayOf(reportId))
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    }

    /** Shown as `sending` while a run is transmitting in this process. */
    internal fun setSending(value: Boolean) { sending = value }

    /** Persists how the last upload run ended; null [failure] means everything sent. */
    internal fun recordUpload(failure: FailureReason?): Unit = synchronized(lock) {
        database.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO upload_outcome (id, state, finished_at, failure_reason) VALUES (1,?,?,?)",
            arrayOf<Any?>(if (failure == null) "sent" else "failed", clock.wall(), failure?.name),
        )
    }

    fun observeLegacy(event: ArrivalDiagnostics.Event) = recordLegacy(event.name)
    fun observeLegacy(outcome: DwellOutcome) = recordLegacy("OUTCOME_${outcome.name}")

    private fun recordLegacy(code: String) {
        enqueueObservation(DropKind.HEALTH) { db, generation ->
            val now = clock.wall()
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
        val now = clock.wall()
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

    /**
     * Categorical observations are queued without disk or network work on the caller.
     * A report carries one health summary, so only the latest is kept; an earlier
     * incomplete observation still marks it incomplete.
     */
    fun observeHealth(
        discovery: Discovery,
        registration: Registration,
        cache: Cache,
        incomplete: Boolean,
        registrationHealth: DiagnosticsReport.RegistrationHealth? = null,
    ) {
        enqueueObservation(DropKind.HEALTH) { db, generation ->
            val now = clock.wall()
            registrationHealth?.outcome?.let { insertCount(db, generation, countOf(it)) }
            db.delete("health_events", "captured_at < ? OR captured_at > ?", arrayOf((now - RETENTION_MS).toString(), now.toString()))
            if (!contentHasRoom(db, 256)) {
                noteDrop(generation, DropKind.HEALTH)
                return@enqueueObservation
            }
            val wasIncomplete = db.rawQuery(
                "SELECT 1 FROM health_events WHERE legacy_code IS NULL AND incomplete=1 LIMIT 1", null,
            ).use { it.moveToFirst() }
            db.delete("health_events", "legacy_code IS NULL", null)
            db.insertOrThrow("health_events", null, ContentValues().apply {
                put("generation", generation)
                put("captured_at", now)
                put("discovery", discovery.wire)
                put("registration", registration.wire)
                put("cache", cache.wire)
                put("incomplete", if (incomplete || wasIncomplete) 1 else 0)
                put("registration_detail", registrationHealth?.json()?.toString())
            })
        }
    }

    /**
     * A registration run that never reached Dart (the worker deferred it while driving).
     * Replaces only the registration facts; the fence summary stays as last observed,
     * or unknown when none was this window.
     */
    fun observeRegistration(registrationHealth: DiagnosticsReport.RegistrationHealth) {
        enqueueObservation(DropKind.HEALTH) { db, generation ->
            val now = clock.wall()
            registrationHealth.outcome?.let { insertCount(db, generation, countOf(it)) }
            db.delete("health_events", "captured_at < ? OR captured_at > ?", arrayOf((now - RETENTION_MS).toString(), now.toString()))
            val detail = registrationHealth.json().toString()
            val updated = db.update("health_events", ContentValues().apply { put("registration_detail", detail) },
                "legacy_code IS NULL AND generation=?", arrayOf(generation.toString()))
            if (updated > 0) return@enqueueObservation
            if (!contentHasRoom(db, 256)) {
                noteDrop(generation, DropKind.HEALTH)
                return@enqueueObservation
            }
            db.insertOrThrow("health_events", null, ContentValues().apply {
                put("generation", generation); put("captured_at", now)
                put("discovery", Discovery.UNKNOWN.wire); put("registration", Registration.UNKNOWN.wire)
                put("cache", Cache.UNKNOWN.wire); put("incomplete", 0); put("registration_detail", detail)
            })
        }
    }

    /** Registration events summarised on the next alert report (health.registrationSummary). */
    enum class RegistrationCount {
        OK, PARTIAL, DEFERRED_DRIVING, FAILED, BOUNDARY_EXIT, VEHICLE_EXIT;
        val wire: String get() = name.lowercase(java.util.Locale.ROOT)
    }

    private fun countOf(outcome: DiagnosticsReport.RegistrationOutcome) = when (outcome) {
        DiagnosticsReport.RegistrationOutcome.OK_CACHE, DiagnosticsReport.RegistrationOutcome.OK_SEARCH -> RegistrationCount.OK
        DiagnosticsReport.RegistrationOutcome.PARTIAL -> RegistrationCount.PARTIAL
        DiagnosticsReport.RegistrationOutcome.DEFERRED_DRIVING -> RegistrationCount.DEFERRED_DRIVING
        DiagnosticsReport.RegistrationOutcome.FAILED_LOCATION, DiagnosticsReport.RegistrationOutcome.FAILED_PLACES,
        DiagnosticsReport.RegistrationOutcome.FAILED_GMS, DiagnosticsReport.RegistrationOutcome.FAILED_OTHER -> RegistrationCount.FAILED
    }

    /**
     * Counts one registration event. Like every observation it is dropped while
     * [mayRecord] is false, and kept only for the current generation.
     */
    fun countRegistration(kind: RegistrationCount) {
        enqueueObservation(DropKind.NONE) { db, generation -> insertCount(db, generation, kind) }
    }

    private fun pruneCounters(db: SQLiteDatabase, now: Long) {
        db.delete("registration_counters", "captured_at < ? OR captured_at > ?",
            arrayOf((now - RETENTION_MS).toString(), now.toString()))
    }

    private fun insertCount(db: SQLiteDatabase, generation: Long, kind: RegistrationCount) {
        val now = clock.wall()
        pruneCounters(db, now)
        val counted = db.rawQuery("SELECT COUNT(*) FROM registration_counters WHERE generation=? AND kind=?",
            arrayOf(generation.toString(), kind.wire)).use { it.moveToFirst(); it.getInt(0) }
        // The report's top bucket starts at 16, so more rows would change nothing.
        if (counted >= MAX_COUNTED) return
        db.insertOrThrow("registration_counters", null, ContentValues().apply {
            put("generation", generation); put("captured_at", now); put("kind", kind.wire)
        })
    }

    companion object {
        private const val MAX_COUNTED = 16
        private const val RETENTION_MS = 48L * 60 * 60 * 1000
        private const val COUNT_ROW_MS = 60L * 60 * 1000
        private const val MAX_ATTEMPT_BYTES = 1_800_000
        private const val DAY_MS = 24L * 60 * 60 * 1000
        // Server keeps a report 90 days after first receipt (diagnostics-store.ts).
        private const val SERVER_EXPIRY_MS = 90L * DAY_MS
        // Local content life + server life + its cleanup hour + its 60 s acceptance window.
        private const val RECEIPT_MS = RETENTION_MS + SERVER_EXPIRY_MS + 60 * 60 * 1000 + 60_000
        // Generous size of everything in a report but its attempts.
        private const val ENVELOPE_BYTES = 2048
        private const val DISABLED = -1L
        // The attempts a freeze packages, and so the only ones counted as waiting.
        // Unfinished attempts are sent once finished, silent alerts once their buzz ended or
        // can no longer come. Args from sendableArgs.
        private const val AWAITS_BUZZ = "IFNULL(buzz='pending' AND posted_at>?,0)"
        private const val SENDABLE_ATTEMPTS =
            "FROM attempts WHERE generation=? AND captured_at>=? AND captured_at<=? AND finished=1 AND NOT $AWAITS_BUZZ"
        private fun sendableArgs(generation: Long, now: Long) =
            arrayOf(generation.toString(), (now - RETENTION_MS).toString(), now.toString(), buzzWindowStart(now))
        /** An alert, and so its buzz, lives no longer than this. */
        private fun buzzWindowStart(now: Long) = (now - NotificationHelper.ARRIVAL_TTL_MS).toString()
        private const val UNKNOWN = -2L
        // Shared by next() and canStartClaim; args from claimableArgs. One-shot reports
        // outlive a generation change (turning sharing on); automatic ones do not.
        private const val CLAIMABLE = """FROM outbox o JOIN receipts r ON r.report_id=o.report_id
            WHERE o.captured_at<=? AND o.expires_at>? AND r.delete_requested=0 AND length(r.capability)=32
            AND ((o.one_shot=1 AND o.one_shot_disclosure=?) OR
                 (o.one_shot=0 AND o.generation=? AND CAST(? AS INTEGER)=1))"""
        @Volatile private var instance: DiagnosticsController? = null

        /** One-line hook for receivers: counts [kind] and never throws. */
        fun count(context: Context, kind: RegistrationCount) {
            try {
                get(context).countRegistration(kind)
            } catch (_: Exception) {
                // Diagnostics never affect the caller.
            }
        }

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
