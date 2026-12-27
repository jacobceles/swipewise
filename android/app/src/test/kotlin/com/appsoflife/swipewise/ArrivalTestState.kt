package com.appsoflife.swipewise

import android.content.Context

/** Clears the persisted visit, evidence, look and resident state and the merchant cooldowns. */
internal fun resetArrivalPersistence(context: Context) {
    context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE).edit().clear().commit()
    context.getSharedPreferences("swipewise_resident", Context.MODE_PRIVATE).edit().clear().commit()
    context.getSharedPreferences("swipewise_arrival", Context.MODE_PRIVATE).edit().clear().commit()
    Looks.clear(context)
    CooldownStore.clear(context)
}

/** A step counter that answers at once with [walked]; its last step is taken when that grew. */
internal class FakeSteps(private val context: Context) {
    var walked = 0L
    var readable = true
    private var last = 0L
    private var stepNanos = 1L

    fun install() {
        org.robolectric.Shadows.shadowOf(context.applicationContext as android.app.Application)
            .grantPermissions("android.permission.ACTIVITY_RECOGNITION")
        Steps.source = object : Steps.Source {
            override fun listen(context: Context, event: (Long, Long) -> Unit): (() -> Unit)? {
                if (!readable) return null
                if (walked != last) stepNanos = android.os.SystemClock.elapsedRealtimeNanos()
                last = walked
                android.os.Handler(android.os.Looper.getMainLooper()).post { event(100 + walked, stepNanos) }
                return {}
            }
        }
    }

    fun uninstall() { Steps.source = Steps.StepCounter }
}
