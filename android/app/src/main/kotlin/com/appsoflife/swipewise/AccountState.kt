package com.appsoflife.swipewise

import android.content.Context

/// The signed-in user, mirrored from Dart so native never opens `swipewise.db`.
/// Its own prefs file: [GeofenceMetadataStore.clear] never touches it.
/// Written only inside [GeofencePlugin]'s serialized queue.
object AccountState {
    private const val PREFS = "swipewise_account_state"
    private const val KEY_USER = "current_user_id"
    private const val KEY_SIGNED_OUT = "signedOut"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isCurrentUser(context: Context, userId: String?): Boolean =
        userId != null && prefs(context).getString(KEY_USER, null) == userId

    fun isSignedOut(context: Context): Boolean = prefs(context).getBoolean(KEY_SIGNED_OUT, false)

    /// The UI isolate, on sign-in and app start.
    fun sync(context: Context, userId: String) {
        prefs(context).edit().putString(KEY_USER, userId).putBoolean(KEY_SIGNED_OUT, false).commit()
    }

    /// Background isolates: fills the mirror once after an upgrade, before the UI opens.
    /// Never after a sign-out or an account change since [accountEpoch] was read.
    fun seedIfUnset(context: Context, userId: String, accountEpoch: Long): Boolean {
        val p = prefs(context)
        if (p.contains(KEY_USER) || p.getBoolean(KEY_SIGNED_OUT, false) ||
            accountEpoch != GeofencePlugin.currentAccountEpoch(context)) return false
        return p.edit().putString(KEY_USER, userId).commit()
    }

    fun signOut(context: Context) {
        prefs(context).edit().clear().putBoolean(KEY_SIGNED_OUT, true).commit()
    }
}
