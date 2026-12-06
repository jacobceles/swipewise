package com.appsoflife.swipewise

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Native side of the `diagnostics.*` channel methods. All controller calls do disk I/O,
 * so they run on one background thread; replies go back on the main thread. Only the State map
 * crosses to Dart (v2 README): counts, categories and local display times; no IDs,
 * capabilities, generations or content.
 */
internal object DiagnosticsChannel {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun handles(method: String) = method.startsWith("diagnostics.")

    /** Queued on the same thread as channel calls, so it can't overtake a later re-consent. */
    fun revokeForSignOut(context: Context) {
        val app = context.applicationContext
        io.execute { try { DiagnosticsController.get(app).revokeForSignOut() } catch (_: Exception) {} }
    }

    fun handle(context: Context, call: MethodCall, result: MethodChannel.Result) {
        val app = context.applicationContext
        io.execute {
            // Never forward exception text: it could contain local state.
            val (value, error) = try {
                dispatch(app, call) to null
            } catch (_: IllegalArgumentException) {
                null to "INVALID_ARGUMENT"
            } catch (_: ClassCastException) {
                null to "INVALID_ARGUMENT"
            } catch (_: Exception) {
                null to "UNAVAILABLE"
            }
            main.post {
                if (error == null) result.success(value)
                else result.error(error, "Diagnostics request failed", null)
            }
        }
    }

    private fun dispatch(context: Context, call: MethodCall): Any? {
        val controller = DiagnosticsController.get(context)
        return when (call.method) {
            "diagnostics.getState" -> controller.getState().toMap()
            "diagnostics.configure" -> {
                val version = int(call, "disclosureVersion")
                val origin = call.argument<String>("trustedR2Origin") ?: throw IllegalArgumentException()
                val action = enumArg<DiagnosticsController.DisclosureAction>(call, "disclosureAction")
                val preference = call.argument<Boolean?>("sharingPreference")
                controller.configure(version, origin, action, preference).also {
                    if (action == DiagnosticsController.DisclosureAction.CONTINUE_WITH) DiagnosticsWorker.schedule(context)
                }.toMap()
            }
            "diagnostics.setSharing" -> {
                val enabled = call.argument<Boolean>("enabled") ?: throw IllegalArgumentException()
                controller.setSharing(enabled).also { if (enabled) DiagnosticsWorker.schedule(context) }.toMap()
            }
            "diagnostics.reportIssue" -> {
                val label = enumArg<DiagnosticsReport.FeedbackLabel>(call, "label")
                val offset = call.argument<String>("arrivalOffsetBucket")?.let { enumValue<DiagnosticsReport.Offset>(it) }
                val oneShot = call.argument<Boolean>("authorizeOneShot") ?: throw IllegalArgumentException()
                val ref = call.argument<Any>("attemptRef")?.let { (it as? Number)?.toLong() ?: throw IllegalArgumentException() }
                controller.reportIssue(label, offset, oneShot, ref).also { DiagnosticsWorker.requestNow(context) }.toMap()
            }
            "diagnostics.deleteSent" -> controller.deleteSent().also { DiagnosticsWorker.requestNow(context) }.toMap()
            // Only queues the serialized run; nothing is persisted here.
            "diagnostics.sendNow" -> controller.getState().also { DiagnosticsWorker.requestNow(context) }.toMap()
            "diagnostics.observeHealth" -> {
                controller.observeHealth(
                    wire(DiagnosticsController.Discovery.entries, call, "discovery") { it.wire },
                    wire(DiagnosticsController.Registration.entries, call, "registration") { it.wire },
                    wire(DiagnosticsController.Cache.entries, call, "cache") { it.wire },
                    call.argument<Boolean>("incomplete") ?: throw IllegalArgumentException(),
                    DiagnosticsReport.RegistrationHealth(optionalEnum(call, "registrationTrigger"),
                        optionalEnum(call, "registrationOutcome"), optionalEnum(call, "coverageBucket"),
                        optionalEnum(call, "registrationFix"), optionalEnum(call, "refinementUsed"),
                        optionalEnum(call, "coverageLimiter"), optionalEnum(call, "fenceCountBucket"),
                    ).takeIf { it != DiagnosticsReport.RegistrationHealth() },
                )
                null
            }
            else -> throw IllegalArgumentException()
        }
    }

    private fun int(call: MethodCall, key: String): Int =
        (call.argument<Any>(key) as? Int) ?: throw IllegalArgumentException()

    private inline fun <reified E : Enum<E>> enumValue(wire: String): E =
        enumValues<E>().firstOrNull { it.name == wire.uppercase(Locale.ROOT) && it.name.lowercase(Locale.ROOT) == wire }
            ?: throw IllegalArgumentException()

    private inline fun <reified E : Enum<E>> enumArg(call: MethodCall, key: String): E =
        enumValue(call.argument<String>(key) ?: throw IllegalArgumentException())

    private inline fun <reified E : Enum<E>> optionalEnum(call: MethodCall, key: String): E? =
        call.argument<String>(key)?.let { enumValue<E>(it) }

    private fun <E> wire(values: List<E>, call: MethodCall, key: String, wireOf: (E) -> String): E {
        val raw = call.argument<String>(key) ?: throw IllegalArgumentException()
        return values.firstOrNull { wireOf(it) == raw } ?: throw IllegalArgumentException()
    }
}
