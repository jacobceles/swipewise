package com.appsoflife.swipewise

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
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
) {
    // Old native metadata did not retain place type. Conservatively suppress
    // legacy Transit options until the next registration supplies precise types.
    val walkinEligible: Boolean get() = placeType !in setOf("atm", "bus_stop", "lodging", "apartment_building", "apartment_complex") &&
        !(placeType == null && category in setOf("Transit", "Transportation", "ATMs", "Hotels"))
    companion object {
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
) {
    val primary: MerchantOption get() = options.first()
    val isCluster: Boolean get() = options.size > 1

    companion object {
        const val DEFAULT_DWELL_SECONDS = 30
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

        val currentFenceGen = prefs.getLong(genKey(meta.geofenceId), 0L)
        val newFenceGen = if (unchanged) currentFenceGen else currentFenceGen + 1L

        if (!unchanged && existing != null) {
            // Only geometry/dwell replacement invalidates the countdown. Advice
            // is refreshed at posting without removing the unchanged OS fence.
            DwellAlarms.cancel(context, meta.geofenceId)
        }

        val arr = JSONArray()
        for (opt in meta.options) arr.put(opt.toJson())
        val o = JSONObject().put("options", arr)
        if (meta.lat != null) o.put("lat", meta.lat)
        if (meta.lng != null) o.put("lng", meta.lng)
        if (meta.radiusM != null) o.put("radius_m", meta.radiusM.toDouble())
        o.put("dwell_seconds", meta.dwellSeconds)
        o.put("dense", meta.dense)
        prefs.edit()
            .putString(meta.geofenceId, o.toString())
            .putLong(genKey(meta.geofenceId), newFenceGen)
            .apply()
    }

    fun remove(geofenceId: String) {
        DwellAlarms.cancel(context, geofenceId)
        val next = prefs.getLong(genKey(geofenceId), 0L) + 1L
        prefs.edit()
            .remove(geofenceId)
            .putLong(genKey(geofenceId), next)
            .apply()
    }

    /// Every registered merchant fence.
    fun readAll(): List<MerchantMeta> = prefs.all.keys
        .filter { !it.startsWith("_") }
        .mapNotNull { read(it) }

    fun clear() {
        DwellAlarms.cancelAll(context)
        val next = globalGeneration() + 1L
        val epoch = prefs.getLong(KEY_ACCOUNT_EPOCH, 0L)
        prefs.edit()
            .clear()
            .putLong(KEY_GLOBAL_GENERATION, next)
            .putLong(KEY_ACCOUNT_EPOCH, epoch)
            .apply()
    }

    fun count(): Int = prefs.all.keys.count { !it.startsWith("_") }

    fun writeBoundary(lat: Double, lng: Double, radiusM: Float) {
        val o = JSONObject().apply {
            put("lat", lat)
            put("lng", lng)
            put("radius_m", radiusM.toDouble())
        }
        prefs.edit().putString(KEY_BOUNDARY, o.toString()).apply()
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
        edit.apply()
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
)

private fun JSONObject.nullableString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return getString(key)
}

/// Cooldown bookkeeping, backed by the same SQLite file sqflite manages
/// (`swipewise.db`): `merchant_notification_cooldown` — same Kohl's stays quiet
/// for 6h. (`category_notification_cooldown` is no longer written: its 30-min
/// strip-mall suppression is [VisitLock]'s job now, and it silenced real
/// second visits such as dinner, then dessert across the road.)
class CooldownStore(private val context: Context) {

    fun lastMerchantNotified(merchantId: String): Long? =
        readTimestamp(MERCHANT_TABLE, MERCHANT_KEY, merchantId)

    /// Smart cooldown re-arm, called on boundary EXIT: leaving the whole
    /// mapped area makes the next visit to any of these merchants a new trip,
    /// so per-merchant cooldowns are cleared and a return re-notifies. In-area
    /// hops (walk to the car and back) never cross the boundary, so the 6h
    /// window still suppresses same-visit repeats.
    fun clearMerchantCooldowns(): Int =
        try {
            openDb().use { db ->
                db.compileStatement("DELETE FROM $MERCHANT_TABLE")
                    .executeUpdateDelete()
            }
        } catch (_: Exception) {
            0
        }

    fun markNotified(option: MerchantOption, atMillis: Long) {
        try {
            openDb().use { db ->
                writeRow(db, MERCHANT_TABLE, MERCHANT_KEY, option.merchantId, atMillis)
            }
        } catch (e: Exception) {
            // DB may not exist yet on a brand-new install (sqflite hasn't
            // run onCreate). The posted notification stands, but a missing
            // cooldown row is visible rather than silently swallowed.
            WalkinLog.w(context, "cooldown write failed ${e.javaClass.simpleName}")
            ArrivalDiagnostics.record(context, ArrivalDiagnostics.Event.COOLDOWN_WRITE_FAILED)
        }
    }

    private fun readTimestamp(table: String, keyCol: String, key: String): Long? {
        return try {
            openDb().use { db ->
                db.rawQuery(
                    "SELECT last_notified_at FROM $table WHERE $keyCol = ? LIMIT 1",
                    arrayOf(key),
                ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeRow(
        db: SQLiteDatabase,
        table: String,
        keyCol: String,
        key: String,
        atMillis: Long,
    ) {
        val values = ContentValues().apply {
            put(keyCol, key)
            put("last_notified_at", atMillis)
        }
        db.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun openDb(): SQLiteDatabase {
        val path = context.getDatabasePath(DB_NAME).absolutePath
        return SQLiteDatabase.openDatabase(
            path,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        )
    }

    companion object {
        private const val DB_NAME = "swipewise.db"
        private const val MERCHANT_TABLE = "merchant_notification_cooldown"
        private const val MERCHANT_KEY = "merchant_id"
    }
}

/// Read-only view of the per-store mute list (`muted_merchants`), backed by the
/// same SQLite file sqflite manages (`swipewise.db`). Mute/unmute writes happen
/// only in Dart; here we just check membership as a belt-and-braces guard so a
/// fence registered *before* the user muted the store still won't post a dwell
/// notification (until the next natural re-register drops the fence). Fail-safe:
/// any open/read failure returns "not muted", so a transient DB miss never eats
/// a legit notification.
class MutedStore(private val context: Context) {

    fun isMuted(merchantId: String): Boolean =
        try {
            openDb().use { db ->
                db.rawQuery(
                    "SELECT 1 FROM $TABLE WHERE $KEY = ? LIMIT 1",
                    arrayOf(merchantId),
                ).use { c -> c.moveToFirst() }
            }
        } catch (_: Exception) {
            false
        }

    private fun openDb(): SQLiteDatabase {
        val path = context.getDatabasePath(DB_NAME).absolutePath
        return SQLiteDatabase.openDatabase(
            path,
            null,
            SQLiteDatabase.OPEN_READONLY,
        )
    }

    companion object {
        private const val DB_NAME = "swipewise.db"
        private const val TABLE = "muted_merchants"
        private const val KEY = "merchant_id"
    }
}

/// Read-only view of `store_picks`: when the user last chose each store from a
/// "you may be at one of these" list (written by Dart's disambiguation sheet).
/// Two pins at one address (Patidar Supermarket and the pharmacy beside it)
/// can't be told apart by location, so the last pick goes first next time.
/// Fail-safe: any DB failure reads as "no picks".
class PickStore(private val context: Context) {

    fun picks(merchantIds: List<String>): Map<String, Long> {
        if (merchantIds.isEmpty()) return emptyMap()
        return try {
            SQLiteDatabase.openDatabase(
                context.getDatabasePath("swipewise.db").absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            ).use { db ->
                val marks = merchantIds.joinToString(",") { "?" }
                db.rawQuery(
                    "SELECT merchant_id, picked_at FROM store_picks WHERE merchant_id IN ($marks)",
                    merchantIds.toTypedArray(),
                ).use { c ->
                    buildMap { while (c.moveToNext()) put(c.getString(0), c.getLong(1)) }
                }
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
