package com.appsoflife.swipewise

import android.content.Context
import android.database.sqlite.SQLiteDatabase

/** Clears the persisted visit/resident state and gives the arrival tests an empty cooldown table. */
internal fun resetArrivalPersistence(context: Context) {
    context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE).edit().clear().commit()
    context.getSharedPreferences("swipewise_resident", Context.MODE_PRIVATE).edit().clear().commit()
    val path = context.getDatabasePath("swipewise.db")
    path.parentFile?.mkdirs()
    SQLiteDatabase.openOrCreateDatabase(path, null).use {
        it.execSQL("CREATE TABLE IF NOT EXISTS merchant_notification_cooldown (merchant_id TEXT PRIMARY KEY, last_notified_at INTEGER)")
        it.execSQL("DELETE FROM merchant_notification_cooldown")
    }
}
