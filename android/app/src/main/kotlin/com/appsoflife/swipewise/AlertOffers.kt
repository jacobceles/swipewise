package com.appsoflife.swipewise

import android.content.Context

/// The bank offers an alert may name now, as Dart last sent them. The registered stores keep an
/// offer's text until the next registration, which needs a place and may need a search; one that
/// was used or disconnected meanwhile is not in here any more.
object AlertOffers {
    internal const val PREFS = "swipewise_alert_offers"

    fun set(context: Context, userId: String, keys: List<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("user", userId).putStringSet("keys", keys.toSet()).commit()
    }

    /// False for another account's offers, also when they were sent late.
    fun has(context: Context, key: String?): Boolean {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return key != null && AccountState.isCurrentUser(context, p.getString("user", null)) &&
            key in p.getStringSet("keys", emptySet())!!
    }
}
