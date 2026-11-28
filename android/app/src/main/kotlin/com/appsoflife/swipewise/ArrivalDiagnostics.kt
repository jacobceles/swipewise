package com.appsoflife.swipewise

import android.content.Context

/** Compatibility adapter. Historical files are neither read nor modified. */
object ArrivalDiagnostics {
    enum class Event {
        BOOT, ACTIVITY_ACTIVE, ACTIVITY_FAILED, REGISTRATION_OK, REGISTRATION_FAILED,
        FRESH_RETRY,
        FALLBACK_STALE, FALLBACK_COARSE, FALLBACK_NO_FIX,
        COOLDOWN_WRITE_FAILED,
    }

    internal class Adapter(private val controller: DiagnosticsController) {
        fun record(event: Event) = controller.observeLegacy(event)
        fun outcome(outcome: DwellOutcome) = controller.observeLegacy(outcome)
        fun read(): String = controller.inspectLegacy()
        fun clear() = controller.clearInspection()
    }

    // Legacy arbitrary numeric values are deliberately not retained.
    @Suppress("UNUSED_PARAMETER")
    fun record(context: Context, event: Event, value: Long? = null) {
        try { Adapter(DiagnosticsController.get(context)).record(event) } catch (_: Exception) {}
    }

    fun outcome(context: Context, outcome: DwellOutcome) {
        try { Adapter(DiagnosticsController.get(context)).outcome(outcome) } catch (_: Exception) {}
    }

    fun read(context: Context): String = try {
        Adapter(DiagnosticsController.get(context)).read()
    } catch (_: Exception) {
        "Diagnostics unavailable\n"
    }

    fun clear(context: Context) {
        try { Adapter(DiagnosticsController.get(context)).clear() } catch (_: Exception) {}
    }
}
