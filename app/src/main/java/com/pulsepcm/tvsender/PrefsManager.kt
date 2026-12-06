package com.pulsepcm.tvsender

import android.content.Context

object PrefsManager {
    private const val PREFS_NAME = "pulsepcm_tv_prefs"
    private const val KEY_SERVER_URL = "ws_server_url"
    const val DEFAULT_SERVER_URL = "wss://pulsepcm-relay.onrender.com/ws?role=sender"

    fun getServerUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_SERVER_URL, null)?.trim()
        return if (saved.isNullOrEmpty()) DEFAULT_SERVER_URL else saved
    }

    fun setServerUrl(context: Context, url: String) {
        val cleaned = url.trim().ifEmpty { DEFAULT_SERVER_URL }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER_URL, cleaned)
            .apply()
    }
}
