package com.appsoflife.swipewise

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/// What the visit says about one evaluated check.
internal sealed interface VisitDecision {
    /// No visit holds this check: it may alert (cooldown and posting still apply).
    /// [ended]: what ended a visit that still held; null when none did.
    data class NewVisit(val ended: DiagnosticsReport.VisitBreak?) : VisitDecision

    /// A confirmation whose two readings don't pair yet: look once more. [update] as in [Held].
    data class Recheck(val update: VisitLock.Visit) : VisitDecision

    /// Held back as the current visit. [update]: the visit to persist; null when the check
    /// learned nothing about it. [confirmNextDoor]: another store was named, look again.
    data class Held(
        val rule: HoldRule,
        val update: VisitLock.Visit? = null,
        val confirmNextDoor: Boolean = false,
    ) : VisitDecision
}

/// Why a check was held; the names are also what a report sends.
enum class HoldRule {
    /// A reading from before the last alert's own cannot say what happened since.
    NOT_NEWER_THAN_ANCHOR,
    /// Two readings naming the store next door did not pair.
    UNSTABLE_CANDIDATE,
    /// Uncertain advice at or near the last alert's stores.
    UNCERTAIN_NEAR_ANCHOR,
    /// Still at the alerted store, or another store's first reading.
    SAME_VISIT,
}

/// "One walk-in, one notification". After an alert, every check asks one question of its own
/// measured position: is the phone still **at** the stores that alert named, **near** them, or
/// **away**? Only a reading changes the answer: a check that got none leaves the visit untouched
/// (2026-12-23: a store named once and never confirmed held a whole plaza for 2 h).
///
/// | The fix is | verified | verified, dense | uncertain, <= 50 m | uncertain, 50-75 m |
/// |---|---|---|---|---|
/// | no visit, departed, or unseen for [HOLD_MS] | alert | alert | alert | alert |
/// | not newer than the anchor | hold | hold | hold | hold |
/// | [RADIUS_M] away | alert | alert | alert | alert |
/// | AT | hold, seen | hold, seen | hold | hold |
/// | AWAY, slow, [NEXT_STORE_WAIT_MS] after the alert | alert | pair | alert | hold |
/// | anything else | pair | pair | hold | hold |
///
/// *Pair*: a second reading 10-150 s later whose nearest store the first one named. A verified
/// fix that contradicts an uncertain alert does not wait: a guess must be easy to correct.
///
/// Indoor drift can't fake AWAY easily: the fix must be past every named store's own reach
/// ([StoreResolver.AT_STORE_M] past its footprint, plus the accuracy) and past the anchor by
/// more than both fixes can be wrong. A raw fence EXIT is not a departure (it is often drift).
object VisitLock {
    /// A visit ends this long after its store was last seen.
    const val HOLD_MS = 140L * 60L * 1000L
    const val RADIUS_M = 250.0
    /// Owner, 2026-12-24: absorbs the burst while parking and walking in, lets coffee, then
    /// the supermarket 100 m on, alert twice.
    const val NEXT_STORE_WAIT_MS = 5L * 60L * 1000L
    /// How long after its post a visible alert's list may still be corrected.
    const val CORRECTION_MS = 5L * 60L * 1000L
    private const val MAX_SIGHTINGS = 3
    /// 1.5 takes Android's 68% accuracy radius to about 95%.
    private const val ACCURACY_MARGIN = 1.5

    /// A departure fix must be at least this sharp and this recent. Late is fine: when it was
    /// taken decides what it shows (2026-12-23: Android delivered fixes 18-205 s late).
    const val DEPARTURE_MAX_ACCURACY_M = 100f
    const val DEPARTURE_MAX_FIX_AGE_NANOS = 120_000L * 1_000_000L

    /// How a visit ended: a fix well outside it, or one that shows its alert drove off.
    enum class Departure { FAR, CAR_SPEED }

    /// A store the last alert named, with its own position: its fence may be replaced meanwhile.
    data class NamedStore(val id: String, val brandId: String?, val lat: Double?, val lng: Double?, val footprintM: Double)

    /// A sharp reading that named other stores.
    data class Sighting(val storeIds: List<String>, val fix: FixObservation)

    /// The last alert's visit. The anchor ([lat], [lng], [accuracyM]) is where the phone was
    /// measured, not a fence; its sample time [anchorNanos], [postedElapsedNanos], the
    /// [sightings], [shownSampleMillis] and [quiet] are only valid in the boot that wrote
    /// them (0, empty, null or false otherwise).
    data class Visit(
        val lat: Double,
        val lng: Double,
        /// Null only for a visit saved before 1.0.54 without its fix.
        val accuracyM: Float?,
        /// When the store was last seen, and when its alert was posted.
        val seenAtMillis: Long,
        val postedAtMillis: Long,
        val fenceId: String?,
        val stores: List<NamedStore>,
        /// The alert was uncertain advice, and no verified fix has agreed with it since.
        val uncertain: Boolean = false,
        val departed: Boolean = false,
        val anchorNanos: Long = 0L,
        val postedElapsedNanos: Long = 0L,
        val sightings: List<Sighting> = emptyList(),
        /// The attempt whose alert this is (diagnostics: was it withdrawn).
        val attemptToken: Long? = null,
        /// What the alert says now; [stores] stays what it first named. Null from 1.0.56 or older.
        val shown: MerchantMeta? = null,
        /// The sample its lifetime and displayed time count from ([anchorNanos] moves on).
        val shownSampleMillis: Long? = null,
        /// The alert was posted quietly and still owes its buzz ([Looks]).
        val quiet: Boolean = false,
    ) {
        val merchantIds: List<String> get() = stores.map { it.id }
    }

    /// One evaluated check. [stores]: what [fix] names, nearest first. [verified]: a check's own
    /// fix proved the stop; false is uncertain advice, whose fix is the support behind it.
    data class Check(
        val fix: FixObservation,
        val stores: List<MerchantOption>,
        val verified: Boolean,
        val dense: Boolean,
        val confirmation: Boolean,
        val isRecheck: Boolean,
        val latestMotionNanos: Long,
        val fenceId: String,
    )

    private enum class Where { AT, NEAR, AWAY }

    fun holds(visit: Visit?, nowMillis: Long): Boolean =
        visit != null && !visit.departed && nowMillis - visit.seenAtMillis in 0 until HOLD_MS

    private fun distanceFromAnchor(visit: Visit, fix: FixObservation) = distanceM(visit.lat, visit.lng, fix.lat, fix.lng)

    /// [fix] is somewhere else than the anchor, whatever the two accuracies hide.
    fun leftSpot(visit: Visit, fix: FixObservation): Boolean {
        val moved = distanceFromAnchor(visit, fix)
        return moved >= RADIUS_M || visit.accuracyM != null &&
            moved > StoreResolver.MAX_AMBIGUITY_M + ACCURACY_MARGIN * (visit.accuracyM + fix.accuracyM)
    }

    private fun where(visit: Visit, check: Check): Where {
        val fix = check.fix
        if (check.stores.any { s -> visit.stores.any { it.id == s.merchantId || it.brandId != null && it.brandId == s.brandId } })
            return Where.AT
        val outside = visit.stores.all {
            it.lat != null && it.lng != null &&
                distanceM(it.lat, it.lng, fix.lat, fix.lng) > it.footprintM + StoreResolver.AT_STORE_M + fix.accuracyM
        }
        val corrects = visit.uncertain && check.verified && visit.accuracyM != null && fix.accuracyM <= visit.accuracyM
        return if (outside && (corrects || leftSpot(visit, fix))) Where.AWAY else Where.NEAR
    }

    /// The visit's verdict on [check]: the table above. Pure; the caller persists the update.
    internal fun decide(visit: Visit?, check: Check, nowMillis: Long): VisitDecision {
        if (visit == null || !holds(visit, nowMillis)) return VisitDecision.NewVisit(null)
        val fix = check.fix
        if (fix.elapsedRealtimeNanos <= visit.anchorNanos) return VisitDecision.Held(HoldRule.NOT_NEWER_THAN_ANCHOR)
        if (distanceFromAnchor(visit, fix) >= RADIUS_M) return VisitDecision.NewVisit(DiagnosticsReport.VisitBreak.AWAY)

        val where = where(visit, check)
        val corrects = visit.uncertain && check.verified
        if (where == Where.AWAY && !check.dense && fix.accuracyM <= ArrivalPolicy.MAX_ACCURACY_M &&
            (fix.speedMps == null || fix.speedMps <= ArrivalPolicy.NEXT_DOOR_PAIR_SPEED_MPS) &&
            (corrects || nowMillis - visit.postedAtMillis !in 0 until NEXT_STORE_WAIT_MS)
        ) return VisitDecision.NewVisit(
            if (corrects) DiagnosticsReport.VisitBreak.OVER_UNCERTAIN else DiagnosticsReport.VisitBreak.AWAY)
        if (!check.verified) return VisitDecision.Held(HoldRule.UNCERTAIN_NEAR_ANCHOR)
        if (where == Where.AT) return VisitDecision.Held(HoldRule.SAME_VISIT, seen(visit, check, nowMillis))

        if (visit.sightings.any { pairs(it, check) }) return VisitDecision.NewVisit(DiagnosticsReport.VisitBreak.PAIR)
        val update = sighted(visit, check)
        return when {
            !check.confirmation -> VisitDecision.Held(HoldRule.SAME_VISIT, update, confirmNextDoor = true)
            !check.isRecheck -> VisitDecision.Recheck(update)
            else -> VisitDecision.Held(HoldRule.UNSTABLE_CANDIDATE, update)
        }
    }

    /// Two independent readings of the store next door. Dense: stable, with no motion since the
    /// first. Elsewhere two slow ones: walking in from the car moves 40 m (2026-12-21).
    private fun pairs(first: Sighting, check: Check): Boolean {
        if (check.stores.firstOrNull()?.merchantId !in first.storeIds) return false
        if (!check.dense) return ArrivalPolicy.nextDoorPair(first.fix, check.fix)
        return ArrivalPolicy.independentlyStable(first.fix, check.fix) &&
            check.latestMotionNanos < first.fix.elapsedRealtimeNanos
    }

    /// The same stores again keep their earlier reading: it is the one a later look can pair with.
    private fun sighted(visit: Visit, check: Check): Visit {
        val ids = check.stores.map { it.merchantId }
        val recent = visit.sightings.filter {
            check.fix.elapsedRealtimeNanos - it.fix.elapsedRealtimeNanos <= ArrivalPolicy.MAX_BASELINE_INTERVAL_NANOS
        }
        val known = check.fix.accuracyM > ArrivalPolicy.MAX_STABLE_FIX_ACCURACY_M ||
            recent.any { it.storeIds.toSet() == ids.toSet() }
        return visit.copy(sightings = if (known) recent else (recent + Sighting(ids, check.fix)).takeLast(MAX_SIGHTINGS))
    }

    /// A verified fix at the alerted store. The anchor moves only to a fix at least as sharp, so
    /// one blurry reading can't make AWAY harder to reach; its time always moves.
    private fun seen(visit: Visit, check: Check, nowMillis: Long): Visit {
        val fix = check.fix
        val sharper = visit.uncertain || visit.accuracyM == null || fix.accuracyM <= visit.accuracyM
        return visit.copy(
            lat = if (sharper) fix.lat else visit.lat,
            lng = if (sharper) fix.lng else visit.lng,
            accuracyM = if (sharper) fix.accuracyM else visit.accuracyM,
            seenAtMillis = nowMillis, fenceId = check.fenceId, uncertain = false,
            anchorNanos = fix.elapsedRealtimeNanos, sightings = emptyList(),
        )
    }

    /// What a visible alert should list after a verified check at its stores named [check], or null
    /// to leave it. The [original] first store first: the check's list. Another first: it leads and
    /// the rest follow, since indoor drift, however often, must not delete the right one. A store the
    /// alert never named blocks it, and a usual store first ([usualFirst]) is never moved.
    /// [showable]: known and not muted.
    internal fun corrected(original: List<String>, shown: List<String>, check: List<String>, showable: Set<String>,
        usualFirst: Boolean): List<String>? {
        if (original.size < 2 || check.any { it !in original || it !in showable }) return null
        if (usualFirst && (check.first() != shown.first() || check.size >= shown.size)) return null
        val list = if (check.first() == original.first()) check else check + original.filter { it !in check && it in showable }
        return list.takeIf { it != shown }
    }

    /// An alert posted: a new visit anchored where [fix] measured the phone.
    fun anchored(fix: FixObservation, nowMillis: Long, fenceId: String, options: List<MerchantOption>, uncertain: Boolean,
        postedElapsedNanos: Long = 0L, attemptToken: Long? = null): Visit = Visit(
        fix.lat, fix.lng, fix.accuracyM, nowMillis, nowMillis, fenceId,
        options.map { NamedStore(it.merchantId, it.brandId, it.lat, it.lng, it.footprintM) },
        uncertain = uncertain, anchorNanos = fix.elapsedRealtimeNanos,
        postedElapsedNanos = postedElapsedNanos, attemptToken = attemptToken,
    )

    /// A departure fix must be sampled after this: the anchor's own sample, and for an uncertain
    /// alert also its post (crossing the lot after the support fix is not leaving). 0 after a reboot.
    fun departureFloor(visit: Visit): Long =
        if (visit.uncertain || visit.anchorNanos == 0L) maxOf(visit.anchorNanos, visit.postedElapsedNanos) else visit.anchorNanos

    /// The visit ends on a sharp fix sampled after [departureFloor] that is well outside it, or
    /// (policy 12) at car speed: drove off from a red light or a quick stop. A quiet alert also
    /// goes on wheels once [leftFence]: slow traffic pulling away, not a lap of the parking lot.
    /// Far is checked first. With no floor, speed fails closed.
    fun departure(visit: Visit, fix: FixObservation, nowNanos: Long, leftFence: Boolean = false): Departure? {
        if (visit.departed) return null
        if (!fix.hasAccuracy || !fix.accuracyM.isFinite() || fix.accuracyM <= 0f ||
            !fix.lat.isFinite() || !fix.lng.isFinite()) return null
        val floor = departureFloor(visit)
        if (nowNanos - fix.elapsedRealtimeNanos !in 0..DEPARTURE_MAX_FIX_AGE_NANOS ||
            fix.elapsedRealtimeNanos <= floor) return null
        if (fix.accuracyM <= DEPARTURE_MAX_ACCURACY_M &&
            distanceFromAnchor(visit, fix) > RADIUS_M + fix.accuracyM) return Departure.FAR
        val speed = fix.speedMps
        if (floor > 0L && !ArrivalPolicy.isInvalidFix(fix) && fix.accuracyM <= Arrival.SHARP_M && speed != null &&
            speed >= (if (visit.quiet && leftFence) Arrival.WHEELS_MPS else ArrivalPolicy.CAR_SPEED_MPS)) return Departure.CAR_SPEED
        return null
    }

    /// [fix], when it was taken, was reliably outside the store area the visit's alert came from (if
    /// that is still registered).
    fun leftFence(context: Context, visit: Visit, fix: FixObservation): Boolean {
        val meta = visit.fenceId?.let { GeofenceMetadataStore(context).read(it) } ?: return false
        if (meta.lat == null || meta.lng == null || meta.radiusM == null) return false
        return ArrivalPolicy.reliableExit(fix, FenceGeometry(meta.lat, meta.lng, meta.radiusM), fix.elapsedRealtimeNanos)
    }

    /// Any fix the app receives (fence ENTER/EXIT, boundary EXIT, every check): ends the visit
    /// when it shows the phone leaving, withdrawing the alert.
    fun observeDeparture(context: Context, fix: android.location.Location?) {
        if (fix == null) return
        val visit = read(context) ?: return
        val observation = fix.observation()
        val now = SystemClock.elapsedRealtimeNanos()
        val kind = departure(visit, observation, now, visit.quiet && leftFence(context, visit, observation)) ?: return
        ArrivalObserver.buzzWithdrawn(context, visit) // Reads the alert, so before it goes.
        write(context, visit.copy(departed = true, sightings = emptyList()))
        // Never coordinates: how it ended, when, and the fix's speed and accuracy.
        val afterS = if (visit.postedElapsedNanos > 0L) (now - visit.postedElapsedNanos) / 1_000_000_000L
            else (System.currentTimeMillis() - visit.postedAtMillis) / 1000L
        WalkinLog.w("visit ended ${kind.name.lowercase(java.util.Locale.ROOT)} after_s=$afterS " +
            "speed=${observation.speedMps} acc=${observation.accuracyM}")
        // When it was taken, never before the alert it ends.
        CooldownStore(context).departed(visit.merchantIds, maxOf(visit.postedAtMillis,
            System.currentTimeMillis() - (now - observation.elapsedRealtimeNanos) / 1_000_000L))
        NotificationHelper.cancelDwell(context)
        ArrivalObserver.leftAlert(context, observation)
        visit.attemptToken?.let { ArrivalObserver.healed(context, it, kind == Departure.CAR_SPEED, observation) }
    }

    private const val PREFS = "swipewise_visit_lock"
    private const val KEY = "visit"

    /// The stored visit; null when there is none or it belongs to another account episode.
    fun read(context: Context): Visit? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val epoch = GeofencePlugin.currentAccountEpoch(context)
        val boot = BootIdentity.getBootCount(context)
        fun sameBoot(stored: Int) = boot != BootIdentity.UNKNOWN_BOOT_COUNT && stored == boot
        return try {
            val o = JSONObject(p.getString(KEY, null) ?: return readBefore54(context, p, epoch, ::sameBoot))
            if (o.getLong("epoch") != epoch) return null
            val visit = fromJson(o)
            if (sameBoot(o.getInt("boot"))) visit
            else visit.copy(anchorNanos = 0L, postedElapsedNanos = 0L, sightings = emptyList(), shownSampleMillis = null,
                quiet = false)
        } catch (_: Exception) { null }
    }

    /// commit(), not apply(): two checks can end back to back, and the second must see the
    /// first one's visit.
    fun write(context: Context, visit: Visit) {
        val o = toJson(visit).put("boot", BootIdentity.getBootCount(context))
            .put("epoch", GeofencePlugin.currentAccountEpoch(context))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().putString(KEY, o.toString()).commit()
    }

    private fun toJson(v: Visit) = JSONObject().apply {
        put("lat", v.lat); put("lng", v.lng); v.accuracyM?.let { put("accuracy", it.toDouble()) }
        put("seenAt", v.seenAtMillis); put("postedAt", v.postedAtMillis); v.fenceId?.let { put("fence", it) }
        put("stores", JSONArray(v.stores.map { s ->
            JSONObject().put("id", s.id).put("footprint", s.footprintM).apply {
                s.brandId?.let { put("brand", it) }; s.lat?.let { put("lat", it) }; s.lng?.let { put("lng", it) }
            }
        }))
        put("uncertain", v.uncertain); put("departed", v.departed)
        put("anchorNanos", v.anchorNanos); put("postedNanos", v.postedElapsedNanos)
        put("sightings", JSONArray(v.sightings.map {
            JSONObject().put("stores", JSONArray(it.storeIds)).put("fix", it.fix.json())
        }))
        v.attemptToken?.let { put("attemptToken", it) }
        v.shown?.let { put("shown", AlertFeedback.metaJson(it)) }
        v.shownSampleMillis?.let { put("shownSample", it) }
        put("quiet", v.quiet)
    }

    private fun <T> JSONArray.map(read: (Int) -> T) = (0 until length()).map(read)

    private fun fromJson(o: JSONObject): Visit = Visit(
        o.getDouble("lat"), o.getDouble("lng"), if (o.has("accuracy")) o.getDouble("accuracy").toFloat() else null,
        o.getLong("seenAt"), o.getLong("postedAt"), if (o.has("fence")) o.getString("fence") else null,
        o.getJSONArray("stores").let { a -> a.map { i -> a.getJSONObject(i) } }.map { s ->
            NamedStore(s.getString("id"), if (s.has("brand")) s.getString("brand") else null,
                if (s.has("lat")) s.getDouble("lat") else null, if (s.has("lng")) s.getDouble("lng") else null,
                s.getDouble("footprint"))
        },
        o.getBoolean("uncertain"), o.getBoolean("departed"), o.getLong("anchorNanos"), o.getLong("postedNanos"),
        o.getJSONArray("sightings").let { a -> a.map { i -> a.getJSONObject(i) } }.mapNotNull { s ->
            val ids = s.getJSONArray("stores")
            observationFromJson(s.getJSONObject("fix"))?.let { Sighting(ids.map(ids::getString), it) }
        },
        if (o.has("attemptToken")) o.getLong("attemptToken") else null,
        if (o.has("shown")) AlertFeedback.metaFrom(o.getString("shown")) else null,
        if (o.has("shownSample")) o.getLong("shownSample") else null,
        // 1.0.59 kept when its buzz was due.
        o.optBoolean("quiet") || o.optLong("buzzDue") > 0L,
    )

    /// A visit saved by 1.0.53 or older, so an update mid-visit doesn't alert again: its anchor
    /// and stores (positions from the live fences), nothing else. One that named no store is dropped.
    private fun readBefore54(context: Context, p: android.content.SharedPreferences, epoch: Long,
        sameBoot: (Int) -> Boolean): Visit? {
        val ids = p.getString("ids", "")!!.split(',').filter { it.isNotEmpty() }
        if (!p.contains("at") || ids.isEmpty() || !p.getBoolean("confirmed", false) ||
            p.getLong("sample_epoch", Long.MIN_VALUE) != epoch) return null
        val brands = p.getString("brands", "")!!.split(',').filter { it.isNotEmpty() }
        val known = GeofenceMetadataStore(context).readAll().flatMap { it.options }.associateBy { it.merchantId }
        val anchor = p.getString("anchor_observation", null)?.let { observationFromJson(JSONObject(it)) }
        val live = sameBoot(p.getInt("sample_boot", -1))
        val at = p.getLong("at", 0L)
        return Visit(
            anchor?.lat ?: Double.fromBits(p.getLong("lat", 0L)), anchor?.lng ?: Double.fromBits(p.getLong("lng", 0L)),
            anchor?.accuracyM, at, p.getLong("created", at), p.getString("fence", null),
            ids.map { id -> known[id].let { NamedStore(id, it?.brandId ?: brands.singleOrNull(), it?.lat, it?.lng, it?.footprintM ?: 0.0) } },
            departed = p.getBoolean("departed", false),
            anchorNanos = if (live) anchor?.elapsedRealtimeNanos ?: 0L else 0L,
            postedElapsedNanos = if (live) p.getLong("posted_nanos", 0L) else 0L,
            attemptToken = if (p.contains("attempt_token")) p.getLong("attempt_token", 0L) else null,
        )
    }
}
