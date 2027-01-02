package com.appsoflife.swipewise

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.telephony.TelephonyManager
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingClient
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler

class GeofencePlugin : FlutterPlugin, MethodCallHandler {
    private lateinit var channel: MethodChannel
    private lateinit var context: Context
    private lateinit var client: GeofencingClient
    private lateinit var store: GeofenceMetadataStore
    internal var playServicesStatus: (Context) -> Int = {
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(it)
    }

    private val merchantPendingIntent: PendingIntent by lazy {
        val intent = Intent(context, MerchantGeofenceReceiver::class.java).apply {
            action = MerchantGeofenceReceiver.ACTION
        }
        PendingIntent.getBroadcast(
            context,
            REQ_MERCHANT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    }

    private val boundaryPendingIntent: PendingIntent by lazy {
        val intent = Intent(context, BoundaryGeofenceReceiver::class.java).apply {
            action = BoundaryGeofenceReceiver.ACTION
        }
        PendingIntent.getBroadcast(
            context,
            REQ_BOUNDARY,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    }

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        initialize(binding.applicationContext, LocationServices.getGeofencingClient(binding.applicationContext))
        channel = MethodChannel(binding.binaryMessenger, CHANNEL)
        channel.setMethodCallHandler(this)
    }

    internal fun initialize(context: Context, client: GeofencingClient) {
        this.context = context
        this.client = client
        store = GeofenceMetadataStore(context)
        WalkinLog.attach(context)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (DiagnosticsChannel.handles(call.method)) {
            DiagnosticsChannel.handle(context, call, result)
            return
        }
        when (call.method) {
            "registerSet" -> {
                WalkinLog.deleteLegacyFile(context)
                registerSet(call, result)
            }
            "unregisterAll" -> unregisterAll(result, call.arguments as? Map<*, *>)
            "clearAccountState" -> {
                // At once, also behind an in-flight registration: that one and a queued seed or
                // sync are stale from here on and write nothing any more.
                incrementAccountEpoch(context)
                signOuts++
                PendingMerchantStore.consume()
                ArrivalDiagnostics.clear(context)
                WalkinLog.clear(context)
                // Pending alert labels keep store names for Undo: gone now, not after the revoke.
                AlertFeedback.clear(context)
                ArrivalObserver.clearCarSpeed(context)
                // Sign-out stops collection and clears pending content; privacy receipts and an
                // explicit off choice survive. Disk I/O, so off the main thread.
                DiagnosticsChannel.revokeForSignOut(context)
                clearRegistrationState()
                for (name in listOf("swipewise_visit_lock", "swipewise_resident", "swipewise_reregister",
                    "swipewise_recent_motion", "swipewise_arrival", AlertOffers.PREFS)) {
                    context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
                }
                optionPatches.clear()
                ActivityState.clear(context)
                CooldownStore.clear(context)
                AccountState.signOut(context)
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).cancelAll()
                result.success(null)
                // The fences are Play services' to remove, in their own time and in the queue: with
                // their stored data gone they alert nobody.
                unregisterAll(NoReply, advanceEpoch = false)
            }
            "syncUser" -> {
                val userId = (call.arguments as Map<*, *>)["user_id"] as String
                val before = signOuts
                runSerialized(result) { done ->
                    // Not one that waited here while its user signed out. (The epoch also counts
                    // turning alerts off, which changes no user.)
                    if (before == signOuts) {
                        // Pending mutes and picks belong to the user who made them.
                        if (!AccountState.isCurrentUser(context, userId)) optionPatches.clear()
                        AccountState.sync(context, userId)
                    }
                    result.success(null)
                    done()
                }
            }
            "seedUserIfUnset" -> {
                val args = call.arguments as Map<*, *>
                val userId = args["user_id"] as String
                val epoch = (args["account_epoch"] as Number).toLong()
                runSerialized(result) { done ->
                    result.success(AccountState.seedIfUnset(context, userId, epoch))
                    done()
                }
            }
            "isIgnoringBatteryOptimizations" -> result.success(
                (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .isIgnoringBatteryOptimizations(context.packageName))
            "openBatterySettings" -> {
                openBatterySettings(context)
                result.success(null)
            }
            "batterySaverStopsLocation" -> result.success(batterySaverStopsLocation(context))
            "openBatterySaverSettings" -> {
                openFirst(context, Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS), Intent(Settings.ACTION_SETTINGS))
                result.success(null)
            }
            // Needs no permission. Empty in airplane mode or without a radio.
            "networkCountry" -> result.success(
                context.getSystemService(TelephonyManager::class.java)?.networkCountryIso)
            "getRegisteredCount" -> result.success(store.count())
            "registeredBoundary" -> result.success(store.readBoundary()?.let {
                mapOf("lat" to it.lat, "lng" to it.lng, "radius_m" to it.radiusM.toDouble())
            })
            "accountEpoch" -> result.success(currentAccountEpoch(context))
            "recoveryGeneration" -> result.success(PendingReregister.generation(context))
            "requestRefresh" -> {
                val args = call.arguments as Map<*, *>
                val owner = (args["account_epoch"] as? Number)?.toLong() == currentAccountEpoch(context) &&
                    AccountState.isCurrentUser(context, args["user_id"] as? String)
                if (!owner) result.error("STALE_ACCOUNT", "Recovery owner changed", null)
                else {
                    PendingReregister.retryLater(context, (args["recovery_generation"] as? Number)?.toLong() ?: -1L)
                    result.success(null)
                }
            }
            "updateOption" -> updateOption(call.arguments as Map<*, *>, result)
            "optionRevision" -> result.success(optionRevision)
            "currentOffers" -> {
                val args = call.arguments as Map<*, *>
                AlertOffers.set(context, args["user_id"] as String, (args["keys"] as List<*>).map { it as String })
                result.success(null)
            }
            "consumePendingMerchant" -> result.success(PendingMerchantStore.consume())
            "startActivityUpdates" -> {
                ActivitySubscriber.start(context)
                result.success(null)
            }
            "fireTestNotification" -> if (testNotificationsEnabled) fireTestNotification(call, result) else result.notImplemented()
            "walkinLog" -> {
                WalkinLog.w(call.arguments as? String ?: "")
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    /// A mute or pick, applied in place to every stored fence with that store: no search, fix
    /// or registration. Dart has already committed it to its own database. Only the fields
    /// present change.
    private fun updateOption(args: Map<*, *>, result: MethodChannel.Result) {
        runSerialized(result) { done ->
            // A tap from an account that has since left, also when the next one is already in.
            if (!AccountState.isCurrentUser(context, args["user_id"] as? String)) {
                result.success(null)
                done()
                return@runSerialized
            }
            val merchantId = args["merchant_id"] as String
            optionRevision += 1
            val revision = optionRevision
            val patch = optionPatches.getOrPut(merchantId) { OptionPatch() }
            if (args.containsKey("muted")) patch.muted = (args["muted"] == true) to revision
            if (args.containsKey("picked_at")) patch.pickedAt = (args["picked_at"] as? Number)?.toLong() to revision
            for (meta in store.readAll()) {
                if (meta.options.none { it.merchantId == merchantId }) continue
                store.write(meta.copy(options = meta.options.map {
                    if (it.merchantId == merchantId) patched(it, revision - 1) else it
                }))
            }
            result.success(null)
            done()
        }
    }

    private fun registerSet(call: MethodCall, result: MethodChannel.Result) {
        runSerialized(result) { done ->
            registerSetLocked(call, result, done)
        }
    }

    private fun registerSetLocked(
        call: MethodCall,
        result: MethodChannel.Result,
        done: () -> Unit,
    ) {
        // Without Google Play services the GeofencingClient silently no-ops:
        // addGeofences never fires and no error surfaces. Fail loudly with a
        // dedicated error code so the Dart side records the geofence_degraded
        // non-fatal instead of the miss being invisible.
        val gmsStatus = playServicesStatus(context)
        if (gmsStatus != ConnectionResult.SUCCESS) {
            result.error(
                "GMS_UNAVAILABLE",
                "Google Play services unavailable (status=$gmsStatus)",
                gmsStatus,
            )
            done()
            return
        }

        @Suppress("UNCHECKED_CAST")
        val args = call.arguments as Map<String, Any?>
        // A background isolate may finish a Places request after logout. Check
        // the owner inside the native registration queue, not just in Dart.
        val currentOwner = (args["account_epoch"] as? Number)?.toLong() == currentAccountEpoch(context) &&
            AccountState.isCurrentUser(context, args["user_id"] as? String)
        if (!currentOwner) {
            result.error("STALE_ACCOUNT", "Could not validate registration owner", null)
            done()
            return
        }
        @Suppress("UNCHECKED_CAST")
        val zones = ((args["zones"] as List<Map<String, Any?>>?) ?: emptyList()).map { zone ->
            // Missing context is a degraded discovery, not proof of sparse streets.
            val searched = zone["dense"] as? Boolean
            val existing = if (searched == null) store.read(zone["geofence_id"] as String) else null
            val dense = searched ?: existing?.dense ?: false
            // Diagnostics only, outside registrationSignature: where that context came from.
            val source = when {
                searched != null -> ContextSource.SEARCH
                existing == null || existing.contextSource == ContextSource.DEFAULT -> ContextSource.DEFAULT
                else -> ContextSource.STORED
            }
            val dwell = (zone["dwell_seconds"] as Number).toInt()
            zone + mapOf("dense" to dense, "context_source" to source,
                "dwell_seconds" to if (dense) maxOf(dwell, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS) else dwell)
        }
        @Suppress("UNCHECKED_CAST")
        val boundary = args["boundary"] as Map<String, Any?>?
        // The option updates Dart had seen when it read mutes and picks for this payload.
        val optionRevisionRead = (args["option_revision"] as? Number)?.toLong() ?: 0L

        val hash = registrationSignature(zones, boundary, RESPONSIVENESS_MS)
        val merchantHash = registrationSignature(zones, null, RESPONSIVENESS_MS)
        val recoveryGeneration = (args["recovery_generation"] as? Number)?.toLong() ?: -1L
        // After a partial search, a stale fallback or a rough fix the search stays owed.
        val healthy = args["needs_refresh"] != true
        val epoch = currentAccountEpoch(context)
        val force = PendingReregister.forceRecovery(context)
        val keepMerchants = merchantHash == store.readLastMerchantHash() && !force
        val unchanged = hash == store.readLastHash() &&
            !force && (store.count() > 0 || zones.isEmpty())

        val incomingIds = mutableSetOf<String>()
        val metas = mutableListOf<MerchantMeta>()
        val merchantGeofences = mutableListOf<Geofence>()
        for (z in zones) {
            val gid = z["geofence_id"] as String
            @Suppress("UNCHECKED_CAST")
            val rawOptions = (z["options"] as List<Map<String, Any?>>?) ?: emptyList()
            if (rawOptions.isEmpty()) continue
            val options = rawOptions.map(MerchantOption::fromChannelMap).filter { it.walkinEligible }
                .map { patched(it, optionRevisionRead) }
            if (options.isEmpty()) continue

            incomingIds.add(gid)
            val lat = (z["lat"] as Number).toDouble()
            val lng = (z["lng"] as Number).toDouble()
            val radius = (z["radius_m"] as Number).toFloat()
            val dwellSeconds = (z["dwell_seconds"] as Number).toInt()
            metas.add(
                MerchantMeta(
                    geofenceId = gid,
                    options = options,
                    lat = lat,
                    lng = lng,
                    radiusM = radius,
                    dwellSeconds = dwellSeconds,
                    dense = z["dense"] == true,
                    contextSource = z["context_source"] as? ContextSource,
                ),
            )

            // ENTER/EXIT instead of the OS DWELL transition: the OS evaluates
            // loitering lazily on its own location cadence, so DWELL can fire
            // minutes late. Instead the receiver arms an exact alarm on ENTER
            // (cancelled on EXIT); DwellCheckReceiver then verifies with a
            // fresh fix before posting. Deterministic dwell timing.
            merchantGeofences.add(
                Geofence.Builder()
                    .setRequestId(gid)
                    .setCircularRegion(lat, lng, radius)
                    .setExpirationDuration(Geofence.NEVER_EXPIRE)
                    .setNotificationResponsiveness(RESPONSIVENESS_MS)
                    .setTransitionTypes(
                        Geofence.GEOFENCE_TRANSITION_ENTER or
                            Geofence.GEOFENCE_TRANSITION_EXIT,
                    )
                    .build(),
            )
        }
        // Dropped ids, kept-fence updates and the boundary only once the OS has the set.
        fun applyMetadata() {
            metas.forEach(store::write)
            val existingIds = store.readAll().map { it.geofenceId }.toSet()
            for (removedId in existingIds - incomingIds) {
                store.remove(removedId)
            }
            if (boundary != null) {
                store.writeBoundary((boundary["lat"] as Number).toDouble(),
                    (boundary["lng"] as Number).toDouble(), (boundary["radius_m"] as Number).toFloat())
            } else {
                store.removeBoundary()
            }
        }

        fun accepted() {
            store.writeHashes(hash, merchantHash)
            if (healthy) PendingReregister.complete(context, recoveryGeneration)
            else PendingReregister.registeredPartly(context, recoveryGeneration)
            ActivitySubscriber.start(context)
            result.success(merchantGeofences.size)
        }

        // Kept merchant fences are still in the OS, so their metadata stays; the old boundary
        // was removed before the add. Otherwise an add that half succeeded is undone, so
        // the OS and the store both hold nothing; the queue waits for the rollback, so a
        // queued registration can't race it.
        fun failed(code: String, message: String?) {
            ArrivalDiagnostics.record(context, ArrivalDiagnostics.Event.REGISTRATION_FAILED)
            if (keepMerchants) {
                store.writeHashes(null, null)
                result.error(code, message, null)
                done()
                return
            }
            val rollbacks = listOf(merchantPendingIntent, boundaryPendingIntent).mapNotNull { pi ->
                try {
                    client.removeGeofences(pi)
                } catch (_: SecurityException) {
                    null // Best effort: without the permission the OS delivers nothing to them.
                }
            }
            Tasks.whenAllComplete(rollbacks).addOnCompleteListener { guarded(result, done) {
                store.clear()
                result.error(code, message, null)
                done()
            } }
        }

        fun staleAccount() {
            result.error("STALE_ACCOUNT", "Account changed during registration", null)
            done()
        }

        if (unchanged) {
            applyMetadata() // Advice and mute updates.
            WalkinLog.w("registerSet unchanged zones=${merchantGeofences.size} -> kept OS fences",
            )
            accepted()
            done()
            return
        }

        WalkinLog.w("registerSet zones=${merchantGeofences.size} ids=" +
                merchantGeofences.take(8).joinToString(",") { it.requestId } +
                (if (merchantGeofences.size > 8) ",…" else "") +
                " boundary_m=${(boundary?.get("radius_m") as? Number)?.toInt()}",
        )
        // Before the OS loses them: a process death between the removal and the add must not
        // leave a stored boundary or signature claiming fences the OS no longer has.
        store.removeBoundary()
        store.writeHashes(null, if (keepMerchants) store.readLastMerchantHash() else null)
        val removals = mutableListOf<Task<Void>>()
        if (!keepMerchants) removals.add(client.removeGeofences(merchantPendingIntent))
        removals.add(client.removeGeofences(boundaryPendingIntent))
        Tasks.whenAllComplete(removals).addOnCompleteListener { guarded(result, done) {
            if (currentAccountEpoch(context) != epoch) return@guarded staleAccount()
            // New merchant fences need their metadata before the add: the initial ENTER
            // (user already inside) can arrive before the success callback. A failed add
            // clears it again; kept fences wait for success so a failure keeps their state.
            if (!keepMerchants) metas.forEach(store::write)
            val adds = mutableListOf<Task<Void>>()
            try {
                if (!keepMerchants && merchantGeofences.isNotEmpty()) {
                    // INITIAL_TRIGGER_ENTER: if the device is already inside a
                    // geofence when it's registered (e.g. the user is standing
                    // in the store when the re-register lands), deliver an
                    // ENTER right away so the dwell alarm gets armed. Without
                    // this, an already-inside geofence only fires after an
                    // explicit boundary crossing, so on-arrival registrations
                    // would never notify.
                    val req = GeofencingRequest.Builder()
                        .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
                        .addGeofences(merchantGeofences)
                        .build()
                    adds.add(client.addGeofences(req, merchantPendingIntent))
                }
                if (boundary != null) {
                    val blat = (boundary["lat"] as Number).toDouble()
                    val blng = (boundary["lng"] as Number).toDouble()
                    val brad = (boundary["radius_m"] as Number).toFloat()
                    val bgid = boundary["geofence_id"] as String
                    val bGeofence = Geofence.Builder()
                        .setRequestId(bgid)
                        .setCircularRegion(blat, blng, brad)
                        .setExpirationDuration(Geofence.NEVER_EXPIRE)
                        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_EXIT)
                        .setNotificationResponsiveness(RESPONSIVENESS_MS)
                        .build()
                    // EXIT at once when the user already left the area during the search.
                    val bReq = GeofencingRequest.Builder()
                        .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_EXIT)
                        .addGeofences(listOf(bGeofence))
                        .build()
                    adds.add(client.addGeofences(bReq, boundaryPendingIntent))
                }
            } catch (e: SecurityException) {
                return@guarded failed("PERMISSION_DENIED", e.message)
            } catch (e: Exception) {
                return@guarded failed("ADD_FAILED", e.message)
            }
            if (adds.isEmpty()) {
                applyMetadata()
                accepted()
                done()
                return@guarded
            }
            // addGeofences() is asynchronous: returning normally only means the
            // request was accepted for delivery, not that the OS took the fences.
            // Reporting success here (as this did) hands Dart a count for a
            // registration Play services may still reject — GEOFENCE_NOT_AVAILABLE
            // when location is off, GEOFENCE_TOO_MANY_GEOFENCES at the per-app cap.
            // Dart would then log "registered N", stamp `geofence_last_register`
            // and never retry, leaving the device with no fences and no signal:
            // the same silent-miss class the Play-services check above exists to
            // prevent, one branch later. Await the tasks and report what happened.
            Tasks.whenAllComplete(adds).addOnCompleteListener { completed -> guarded(result, done) {
                if (currentAccountEpoch(context) != epoch) return@guarded staleAccount()
                val failedTask = completed.result.firstOrNull { !it.isSuccessful }
                if (failedTask == null) {
                    applyMetadata()
                    if (!keepMerchants) merchantGeofences.forEach {
                        QualificationObserver.emit(QualificationObserver.Event(
                            QualificationObserver.Stage.REGISTERED, it.requestId, null))
                    }
                    ArrivalDiagnostics.record(context, ArrivalDiagnostics.Event.REGISTRATION_OK, merchantGeofences.size.toLong())
                    accepted()
                    done()
                } else {
                    failed("ADD_FAILED", failedTask.exception?.message)
                }
            } }
        } }
    }

    private fun clearRegistrationState() {
        Looks.clear(context)
        ActivitySubscriber.stop(context)
        NotificationHelper.cancelDwell(context)
        // Cancels the fallback alarm too.
        PendingReregister.complete(context, PendingReregister.generation(context))
        store.writeHashes(null, null)
        // The fences' data and the dwell alarms.
        store.clear()
    }

    private fun unregisterAll(
        result: MethodChannel.Result,
        owner: Map<*, *>? = null,
        advanceEpoch: Boolean = true,
    ) {
        runSerialized(result) { done ->
            if (owner != null) {
                val currentOwner = (owner["account_epoch"] as? Number)?.toLong() == currentAccountEpoch(context) &&
                    AccountState.isCurrentUser(context, owner["user_id"] as? String)
                if (!currentOwner) {
                    result.success(null)
                    done()
                    return@runSerialized
                }
            }
            // Invalidates an enabled search/fix that finishes after disable.
            if (advanceEpoch) incrementAccountEpoch(context)
            clearRegistrationState()
            try {
                Tasks.whenAllComplete(
                    client.removeGeofences(merchantPendingIntent),
                    client.removeGeofences(boundaryPendingIntent),
                ).addOnCompleteListener { completed -> guarded(result, done) {
                    val failed = completed.result.firstOrNull { !it.isSuccessful }
                    if (failed == null) result.success(null)
                    else result.error("REMOVE_FAILED", failed.exception?.message, null)
                    done()
                } }
            } catch (e: SecurityException) {
                result.error("PERMISSION_DENIED", e.message, null)
                done()
            }
        }
    }

    private fun fireTestNotification(call: MethodCall, result: MethodChannel.Result) {
        @Suppress("UNCHECKED_CAST")
        val args = (call.arguments as? Map<String, Any?>) ?: emptyMap()
        @Suppress("UNCHECKED_CAST")
        val rawOptions = (args["options"] as List<Map<String, Any?>>?) ?: emptyList()
        val options = if (rawOptions.isEmpty()) {
            // Fall back to a single-option default so callers can fire
            // without a payload.
            listOf(
                MerchantOption(
                    merchantId = args["merchant_id"] as? String ?: "test-merchant",
                    name = args["name"] as? String ?: "Five Guys",
                    category = args["category"] as? String ?: "Dining",
                    bestCardName = args["best_card_name"] as? String
                        ?: "Chase Sapphire Preferred",
                    bestRate = (args["best_rate"] as? Number)?.toDouble() ?: 3.0,
                    brandId = args["brand_id"] as? String,
                    mainStore = args["main_store"] == true,
                ),
            )
        } else {
            rawOptions.map(MerchantOption::fromChannelMap)
        }
        NotificationHelper(context).postDwell(
            MerchantMeta(geofenceId = "test", options = options, approximate = args["approximate"] == true),
        )
        result.success(null)
    }

    companion object {
        @Volatile var accountEpoch: Long = 0

        /// A mute or pick sent by [updateOption], with the [optionRevision] it took. A
        /// registration whose payload was read before that revision keeps it. Changed only in
        /// the registration queue; kept for the process lifetime, cleared at sign-out.
        internal class OptionPatch {
            var muted: Pair<Boolean, Long>? = null
            var pickedAt: Pair<Long?, Long>? = null
        }
        @Volatile internal var optionRevision: Long = 0
        internal val optionPatches = mutableMapOf<String, OptionPatch>()

        /// [option] with every update newer than the payload's [revision].
        private fun patched(option: MerchantOption, revision: Long): MerchantOption {
            val patch = optionPatches[option.merchantId] ?: return option
            var out = option
            patch.muted?.let { (value, rev) -> if (rev > revision) out = out.copy(muted = value) }
            patch.pickedAt?.let { (value, rev) -> if (rev > revision) out = out.copy(pickedAt = value) }
            return out
        }

        fun currentAccountEpoch(context: Context): Long {
            val prefs = context.getSharedPreferences("swipewise_geofence_meta", Context.MODE_PRIVATE)
            val stored = prefs.getLong("_account_epoch", 0L)
            val current = maxOf(accountEpoch, stored)
            if (stored != current) {
                prefs.edit().putLong("_account_epoch", current).apply()
            }
            accountEpoch = current
            return current
        }

        fun incrementAccountEpoch(context: Context): Long {
            val next = currentAccountEpoch(context) + 1L
            accountEpoch = next
            context.getSharedPreferences("swipewise_geofence_meta", Context.MODE_PRIVATE)
                .edit().putLong("_account_epoch", next).commit()
            return next
        }

        /// Debug builds only: a release build must not post fabricated store advice.
        @Volatile internal var testNotificationsEnabled: Boolean = BuildConfig.DEBUG

        const val CHANNEL = "com.appsoflife/geofence"
        private const val REQ_MERCHANT = 1001
        private const val REQ_BOUNDARY = 1002
        // No batching delay: a minute late is a missed short visit.
        private const val RESPONSIVENESS_MS = 0

        private val registerLock = Any()
        private var registerInFlight = false
        private val registerQueue = ArrayDeque<() -> Unit>()

        /// Sign-outs in this process; main thread only, like the queue.
        private var signOuts = 0

        /// An exception must neither leave the caller unanswered nor wedge the queue
        /// for the process (the next account's registration waits behind it). [done] is idempotent.
        private fun runSerialized(result: MethodChannel.Result, action: (done: () -> Unit) -> Unit) {
            val run = {
                val advanced = java.util.concurrent.atomic.AtomicBoolean(false)
                val done = { if (advanced.compareAndSet(false, true)) advanceQueue() }
                guarded(result, done) { action(done) }
            }
            synchronized(registerLock) {
                if (!registerInFlight) {
                    registerInFlight = true
                } else {
                    registerQueue.addLast(run)
                    return
                }
            }
            run()
        }

        /// Runs [block]; on an exception replies an error (if no reply was sent yet) and advances.
        private fun guarded(result: MethodChannel.Result, done: () -> Unit, block: () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                try { result.error("NATIVE_ERROR", e.message, null) } catch (_: Exception) { }
                done()
            }
        }

        private fun advanceQueue() {
            val next = synchronized(registerLock) {
                if (registerQueue.isEmpty()) {
                    registerInFlight = false
                    null
                } else {
                    registerQueue.removeFirst()
                }
            }
            next?.invoke()
        }

        /// SHA-256 of the full registration geometry. The skip decision must not
        /// rest on a 32-bit hash: a collision would keep the wrong OS fences.
        fun registrationSignature(
            zones: List<Map<String, Any?>>,
            boundary: Map<String, Any?>?,
            responsivenessMs: Int = RESPONSIVENESS_MS,
        ): String {
            val zoneSig = zones.mapNotNull { z ->
                @Suppress("UNCHECKED_CAST")
                val rawOptions = (z["options"] as List<Map<String, Any?>>?) ?: emptyList()
                // Matches registerSet, which registers no zone without an eligible option.
                if (rawOptions.none { MerchantOption.isWalkinEligible(it["place_type"] as? String, it["category"] as? String) }) {
                    return@mapNotNull null
                }
                val gid = z["geofence_id"] as String
                val lat = (z["lat"] as Number).toDouble()
                val lng = (z["lng"] as Number).toDouble()
                val radius = (z["radius_m"] as Number).toFloat()
                val dwell = (z["dwell_seconds"] as Number).toInt()
                val dense = z["dense"] == true
                "$gid:$lat:$lng:$radius:$dwell:$dense"
            }.sorted().joinToString("|")
            val boundarySig = if (boundary == null) {
                ""
            } else {
                val bgid = boundary["geofence_id"] as String
                val blat = (boundary["lat"] as Number).toDouble()
                val blng = (boundary["lng"] as Number).toDouble()
                val brad = (boundary["radius_m"] as Number).toFloat()
                "$bgid:$blat:$blng:$brad"
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest("$responsivenessMs#$zoneSig#$boundarySig".toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/// For work nobody waits for.
private object NoReply : MethodChannel.Result {
    override fun success(result: Any?) = Unit
    override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) = Unit
    override fun notImplemented() = Unit
}

/// SwipeWise's "App battery usage" page, else its app page, else the battery optimization list.
/// The first is an undocumented Settings action (present on Pixel, Android 17), so a phone may lack
/// it or refuse it. One Settings page per tap; from the application context, so a new task.
internal fun openBatterySettings(context: Context) {
    val app = Uri.parse("package:${context.packageName}")
    openFirst(context, Intent("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL", app),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app),
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
}

/// Whether Battery Saver is on and, on this phone, keeps the location from an app that is not on
/// screen: then no store is noticed, whatever the app's own battery setting. Each maker chooses: with
/// it on, 12 of 14 checks on a Pixel got no fix, and most on a OnePlus did (January 2027). Android says so since 9.
internal fun batterySaverStopsLocation(context: Context): Boolean {
    if (android.os.Build.VERSION.SDK_INT < 28) return false
    val power = context.getSystemService(PowerManager::class.java)
    return power.isPowerSaveMode && power.locationPowerSaveMode in
        setOf(PowerManager.LOCATION_MODE_FOREGROUND_ONLY, PowerManager.LOCATION_MODE_ALL_DISABLED_WHEN_SCREEN_OFF)
}

/// The first of [intents] this phone has a page for.
private fun openFirst(context: Context, vararg intents: Intent) {
    for (intent in intents) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: ActivityNotFoundException) {
            // Next page.
        } catch (_: SecurityException) {
            // Next page.
        }
    }
}
