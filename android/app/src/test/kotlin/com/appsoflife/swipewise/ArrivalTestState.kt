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
