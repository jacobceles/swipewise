package com.appsoflife.swipewise

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/// One candidate merchant inside a geofence. A registered geofence has at
/// least one option (single merchant) and can have several when nearby
/// merchants were clustered into a shared zone (mall food court, strip mall).
data class MerchantOption(
    val merchantId: String,
    val name: String,
    val category: String?,
    val bestCardName: String?,
    val bestRate: Double?,
    // The store's own position — a cluster fence is centred on one store, so
    // without these the dwell check can't tell which of its stores is closest.
    // Null for fences written by older builds.
    val lat: Double? = null,
    val lng: Double? = null,
    // How far the store's floor reaches past its pin (big-box stores), so
    // the user standing inside is measured as being at the store.
    val footprintM: Double = 0.0,
    // Google's pin for a whole shopping plaza ("JPA Plaza"), not a store.
    val plaza: Boolean = false,
    // "USD" (any cash back) | "POINTS" | "MILES"; null from older builds,
    // read as cash back.
    val bestCurrency: String? = null,
    // The store's brand, and whether this pin is the brand's main store
    // (Costco Wholesale) rather than a counter inside it (Costco Pharmacy).
    val brandId: String? = null,
    val mainStore: Boolean = false,
    // Muted stores stay in the option list so StoreResolver still resolves to
    // the muted store when the user is standing at it (instead of naming an
    // unmuted neighbour), then DwellCheckReceiver suppresses at post time.
    val muted: Boolean = false,
    val placeType: String? = null,
    // When the user last chose this store from a "one of these" list; Dart
    // sends it with each registration, so the last pick goes first.
    val pickedAt: Long? = null,
    // What the best card costs here, in percent, when its fee takes more than it
    // earns; 0 when it is named only for its missing foreign fee, with no rate (Dart's
    // unratedLine). Null otherwise and from older builds.
    val bestCost: Double? = null,
    // Why no card is named here ("Costco takes Visa only"). Null otherwise and from older builds.
    val noCardReason: String? = null,
    // A bank offer that surely works at this store ("10% back, up to $5, on the same card"), and
    // when it ends (epoch ms). Null when there is none and from older builds.
    val offer: String? = null,
    val offerEndsAt: Long? = null,
    // Named only while [AlertOffers] still has it.
    val offerKey: String? = null,
) {
    val walkinEligible: Boolean get() = isWalkinEligible(placeType, category)
    companion object {
        // Old native metadata did not retain place type. Conservatively suppress
        // legacy Transit options until the next registration supplies precise types.
        fun isWalkinEligible(placeType: String?, category: String?): Boolean =
            placeType !in setOf("atm", "bus_stop", "lodging", "apartment_building", "apartment_complex") &&
                !(placeType == null && category in setOf("Transit", "Transportation", "ATMs", "Hotels"))

        fun fromChannelMap(opt: Map<String, Any?>): MerchantOption = MerchantOption(
            merchantId = opt["merchant_id"] as String,
            name = opt["name"] as String,
            category = opt["category"] as String?,
            bestCardName = opt["best_card_name"] as String?,
            bestRate = (opt["best_rate"] as? Number)?.toDouble(),
            lat = (opt["lat"] as? Number)?.toDouble(),
            lng = (opt["lng"] as? Number)?.toDouble(),
            footprintM = (opt["footprint_m"] as? Number)?.toDouble() ?: 0.0,
            plaza = opt["plaza"] == true,
            bestCurrency = opt["best_currency"] as String?,
            brandId = opt["brand_id"] as String?,
            mainStore = opt["main_store"] == true,
            muted = opt["muted"] == true,
            placeType = opt["place_type"] as String?,
            pickedAt = (opt["picked_at"] as? Number)?.toLong(),
            bestCost = (opt["best_cost"] as? Number)?.toDouble(),
            noCardReason = opt["no_card_reason"] as String?,
            offer = opt["offer"] as String?,
            offerKey = opt["offer_key"] as String?,
            offerEndsAt = (opt["offer_ends_at"] as? Number)?.toLong(),
        )
    }
}

data class MerchantMeta(
    val geofenceId: String,
    val options: List<MerchantOption>,
    // Fence geometry + dwell, needed by DwellCheckReceiver to time the
    // app-side dwell alarm and verify a fresh fix against the fence circle.
    // Nullable so metas written by older builds still parse; arrivals fail
    // closed until the next registerSet supplies geometry.
    val lat: Double? = null,
    val lng: Double? = null,
    val radiusM: Float? = null,
    val dwellSeconds: Int = DEFAULT_DWELL_SECONDS,
    // Not stored: set at post time when the first option is the user's past
    // pick, so the notification says "probably" rather than "one of these".
    val usualFirst: Boolean = false,
    // Not persisted: the live fence survived dwell, but no precise current fix did.
    val approximate: Boolean = false,
    val dense: Boolean = false,
    // Diagnostics only: where [dense] came from. Null in metas written by 1.0.38 and older.
    val contextSource: ContextSource? = null,
) {
    val primary: MerchantOption get() = options.first()
    val isCluster: Boolean get() = options.size > 1

    companion object {
        /** Mirrors the indoor wait in `settings_repository.dart`. */
        const val DEFAULT_DWELL_SECONDS = 10
    }
}

class GeofenceMetadataStore(private val context: Context) {
    private val prefs =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun read(geofenceId: String): MerchantMeta? {
        val raw = prefs.getString(geofenceId, null) ?: return null
        return try {
            val o = JSONObject(raw)
            val options = parseOptions(o)
            if (options.isEmpty()) null
            else MerchantMeta(
                geofenceId = geofenceId,
                options = options,
                lat = if (o.has("lat") && !o.isNull("lat")) o.getDouble("lat") else null,
                lng = if (o.has("lng") && !o.isNull("lng")) o.getDouble("lng") else null,
                radiusM = if (o.has("radius_m") && !o.isNull("radius_m")) {
                    o.getDouble("radius_m").toFloat()
                } else null,
                dwellSeconds = o.optInt(
                    "dwell_seconds",
                    MerchantMeta.DEFAULT_DWELL_SECONDS,
                ),
                dense = o.optBoolean("dense", false),
                // Never fails the read: an unknown value is no source.
                contextSource = ContextSource.entries.firstOrNull { it.name.equals(o.optString("context_source"), ignoreCase = true) },
            )
        } catch (e: Exception) {
            null
        }
    }

    fun write(meta: MerchantMeta) {
        val existing = read(meta.geofenceId)
        val unchanged = existing != null &&
            existing.lat == meta.lat &&
            existing.lng == meta.lng &&
            existing.radiusM == meta.radiusM &&
            existing.dwellSeconds == meta.dwellSeconds &&
            existing.dense == meta.dense
        // contextSource is diagnostics only: it never replaces the fence or its countdown.

        val currentFenceGen = prefs.getLong(genKey(meta.geofenceId), 0L)
        val newFenceGen = if (unchanged) currentFenceGen else currentFenceGen + 1L

        if (!unchanged && existing != null) {
            // Only geometry/dwell replacement invalidates the countdown. Advice
            // is refreshed at posting without removing the unchanged OS fence.
            DwellAlarms.cancel(context, meta.geofenceId)
            if (existing.lat != meta.lat || existing.lng != meta.lng || existing.radiusM != meta.radiusM)
                ArrivalObserver.fencesRemoved(context, listOf(meta.geofenceId))
        }

        val arr = JSONArray()
        for (opt in meta.options) arr.put(opt.toJson())
        val o = JSONObject().put("options", arr)
        if (meta.lat != null) o.put("lat", meta.lat)
        if (meta.lng != null) o.put("lng", meta.lng)
        if (meta.radiusM != null) o.put("radius_m", meta.radiusM.toDouble())
        o.put("dwell_seconds", meta.dwellSeconds)
        o.put("dense", meta.dense)
        meta.contextSource?.let { o.put("context_source", it.name.lowercase(java.util.Locale.ROOT)) }
        prefs.edit()
            .putString(meta.geofenceId, o.toString())
            .putLong(genKey(meta.geofenceId), newFenceGen)
            .commit()
    }

    fun remove(geofenceId: String) {
        DwellAlarms.cancel(context, geofenceId)
        ArrivalObserver.fencesRemoved(context, listOf(geofenceId))
        val next = prefs.getLong(genKey(geofenceId), 0L) + 1L
        prefs.edit()
            .remove(geofenceId)
            .putLong(genKey(geofenceId), next)
            .commit()
    }

    /// Every registered merchant fence.
    fun readAll(): List<MerchantMeta> = prefs.all.keys
        .filter { !it.startsWith("_") }
        .mapNotNull { read(it) }

    fun clear() {
        DwellAlarms.cancelAll(context)
        ArrivalObserver.allFencesRemoved(context)
        val next = globalGeneration() + 1L
        val epoch = prefs.getLong(KEY_ACCOUNT_EPOCH, 0L)
        prefs.edit()
            .clear()
            .putLong(KEY_GLOBAL_GENERATION, next)
            .putLong(KEY_ACCOUNT_EPOCH, epoch)
            .commit()
    }

    fun count(): Int = prefs.all.keys.count { !it.startsWith("_") }

    fun writeBoundary(lat: Double, lng: Double, radiusM: Float) {
        val o = JSONObject().apply {
            put("lat", lat)
            put("lng", lng)
            put("radius_m", radiusM.toDouble())
        }
        prefs.edit().putString(KEY_BOUNDARY, o.toString()).commit()
    }

    /// The OS holds no boundary fence: alerts-on checks must not see one.
    fun removeBoundary() {
        prefs.edit().remove(KEY_BOUNDARY).commit()
    }

    fun readBoundary(): FenceGeometry? {
        val raw = prefs.getString(KEY_BOUNDARY, null) ?: return null
        return try {
            val o = JSONObject(raw)
            FenceGeometry(
                lat = o.getDouble("lat"),
                lng = o.getDouble("lng"),
                radiusM = o.getDouble("radius_m").toFloat(),
            )
        } catch (_: Exception) {
            null
        }
    }

    /// The single source of the last accepted registration signatures. Legacy
    /// 32-bit hash keys are dropped, so an upgrade re-adds the OS fences once.
    fun writeHashes(lastHash: String?, lastMerchantHash: String?) {
        val edit = prefs.edit().remove(LEGACY_KEY_LAST_HASH).remove(LEGACY_KEY_LAST_MERCHANT_HASH)
        if (lastHash != null) edit.putString(KEY_LAST_HASH, lastHash) else edit.remove(KEY_LAST_HASH)
        if (lastMerchantHash != null) edit.putString(KEY_LAST_MERCHANT_HASH, lastMerchantHash) else edit.remove(KEY_LAST_MERCHANT_HASH)
        edit.commit()
    }

    fun readLastHash(): String? = prefs.getString(KEY_LAST_HASH, null)

    fun readLastMerchantHash(): String? = prefs.getString(KEY_LAST_MERCHANT_HASH, null)

    fun generation(geofenceId: String): Long =
        globalGeneration() * 1_000_000L + prefs.getLong(genKey(geofenceId), 0L)

    fun globalGeneration(): Long = prefs.getLong(KEY_GLOBAL_GENERATION, 0L)

    private fun genKey(geofenceId: String) = "$GEN_PREFIX$geofenceId"

    companion object {
        private const val PREFS = "swipewise_geofence_meta"
        private const val GEN_PREFIX = "_gen_"
        private const val KEY_GLOBAL_GENERATION = "_global_gen"
        private const val KEY_ACCOUNT_EPOCH = "_account_epoch"
        private const val KEY_LAST_HASH = "_last_reg_signature"
        private const val KEY_LAST_MERCHANT_HASH = "_last_merchant_signature"
        private const val LEGACY_KEY_LAST_HASH = "_last_reg_hash"
        private const val LEGACY_KEY_LAST_MERCHANT_HASH = "_last_merchant_hash"
        private const val KEY_BOUNDARY = "_boundary_meta"

        fun parseOptions(o: JSONObject): List<MerchantOption> {
            val arr = o.optJSONArray("options") ?: return emptyList()
            val out = mutableListOf<MerchantOption>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val option = item.toMerchantOption()
                if (option.walkinEligible) out.add(option)
            }
            return out
        }
    }
}

fun MerchantOption.toJson(): JSONObject = JSONObject().apply {
    put("merchant_id", merchantId)
    put("name", name)
    put("category", category)
    put("best_card_name", bestCardName)
    if (bestRate != null) put("best_rate", bestRate) else put("best_rate", JSONObject.NULL)
    if (lat != null) put("lat", lat)
    if (lng != null) put("lng", lng)
    if (footprintM > 0) put("footprint_m", footprintM)
    if (plaza) put("plaza", true)
    if (bestCurrency != null) put("best_currency", bestCurrency)
    if (brandId != null) put("brand_id", brandId)
    if (mainStore) put("main_store", true)
    if (muted) put("muted", true)
    if (placeType != null) put("place_type", placeType)
    if (pickedAt != null) put("picked_at", pickedAt)
    if (bestCost != null) put("best_cost", bestCost)
    if (noCardReason != null) put("no_card_reason", noCardReason)
    if (offer != null) put("offer", offer)
    if (offerKey != null) put("offer_key", offerKey)
    if (offerEndsAt != null) put("offer_ends_at", offerEndsAt)
}

fun JSONObject.toMerchantOption(): MerchantOption = MerchantOption(
    merchantId = getString("merchant_id"),
    name = getString("name"),
    category = nullableString("category"),
    bestCardName = nullableString("best_card_name"),
    bestRate = if (isNull("best_rate")) null else getDouble("best_rate"),
    lat = if (has("lat") && !isNull("lat")) getDouble("lat") else null,
    lng = if (has("lng") && !isNull("lng")) getDouble("lng") else null,
    footprintM = optDouble("footprint_m", 0.0),
    plaza = optBoolean("plaza", false),
    bestCurrency = nullableString("best_currency"),
    brandId = nullableString("brand_id"),
    mainStore = optBoolean("main_store", false),
    muted = optBoolean("muted", false),
    placeType = nullableString("place_type"),
    pickedAt = if (has("picked_at") && !isNull("picked_at")) getLong("picked_at") else null,
    bestCost = if (has("best_cost") && !isNull("best_cost")) getDouble("best_cost") else null,
    noCardReason = nullableString("no_card_reason"),
    offer = nullableString("offer"),
    offerKey = nullableString("offer_key"),
    offerEndsAt = if (has("offer_ends_at") && !isNull("offer_ends_at")) getLong("offer_ends_at") else null,
)

private fun JSONObject.nullableString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return getString(key)
}

/// Merchant cooldowns: the same Kohl's stays quiet for 6 h. Native's own
/// prefs (sqflite owns `swipewise.db`); entries older than 6 h go on each write.
/// (`category_notification_cooldown` is no longer used: its 30-min strip-mall
/// suppression is [VisitLock]'s job now, and it silenced real second visits
/// such as dinner, then dessert across the road.)
/// When each store last alerted, and when the phone last left it (`ended:<id>`). A store
/// alerts again after [TTL_MS], or after [REALERT_MS] once the phone was measured leaving it
/// (2026-12-21: a store revisited 2 h later stayed silent). Another store alerting is not
/// enough: two in one building would trade alerts. A visit ended within
/// [DRIVE_BY_MS] of the alert was a drive-by: its stores may alert again at once.
class CooldownStore(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lastMerchantNotified(merchantId: String): Long? =
        if (prefs.contains(merchantId)) prefs.getLong(merchantId, 0L) else null

    fun mayAlert(merchantId: String, nowMillis: Long): Boolean {
        val alerted = lastMerchantNotified(merchantId) ?: return true
        val since = nowMillis - alerted
        if (since >= TTL_MS) return true
        if (since < REALERT_MS) return false // a clock set back stays blocked, as before
        return prefs.getLong(ENDED + merchantId, Long.MIN_VALUE) >= alerted
    }

    /// A new visit began at [atMillis], measured away from the spot that alerted for [merchantIds].
    fun left(merchantIds: List<String>, atMillis: Long) {
        val edit = prefs.edit()
        for (id in merchantIds) if (lastMerchantNotified(id) != null) edit.putLong(ENDED + id, atMillis)
        edit.commit()
    }

    /// A visit naming [merchantIds] ended at [atMillis] (VisitLock.observeDeparture).
    fun departed(merchantIds: List<String>, atMillis: Long) {
        val edit = prefs.edit()
        for (id in merchantIds) {
            val alerted = lastMerchantNotified(id) ?: continue
            when (atMillis - alerted) {
                in 0 until DRIVE_BY_MS -> edit.remove(id).remove(ENDED + id)
                in DRIVE_BY_MS until TTL_MS -> edit.putLong(ENDED + id, atMillis)
            }
        }
        edit.commit()
    }

    fun markNotified(option: MerchantOption, atMillis: Long) {
        val edit = prefs.edit()
        for ((key, value) in prefs.all) {
            if (value !is Long || atMillis - value >= TTL_MS) edit.remove(key)
        }
        // An older departure is not this alert's, even if the clock was set back since.
        edit.remove(ENDED + option.merchantId)
        if (!edit.putLong(option.merchantId, atMillis).commit()) {
            // The posted notification stands, but a missing cooldown is visible.
            WalkinLog.w("cooldown write failed")
            ArrivalDiagnostics.record(context, ArrivalDiagnostics.Event.COOLDOWN_WRITE_FAILED)
        }
    }

    companion object {
        private const val PREFS = "swipewise_cooldowns"
        private const val ENDED = "ended:"
        private const val TTL_MS = 6L * 60L * 60L * 1000L
        private const val REALERT_MS = 30L * 60L * 1000L
        private const val DRIVE_BY_MS = 3L * 60L * 1000L

        fun clear(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }
}
