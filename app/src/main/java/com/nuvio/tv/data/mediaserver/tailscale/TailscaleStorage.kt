package com.nuvio.tv.data.mediaserver.tailscale

import android.content.Context
import android.content.SharedPreferences

object TailscaleStorage {
    private const val KEY_AUTO_CONNECT = "auto_connect"
    private const val KEY_AUTH_KEY = "auth_key"
    private var prefs: SharedPreferences? = null

    fun initialize(context: Context) {
        prefs = context.applicationContext.getSharedPreferences("nuvio_tailscale", Context.MODE_PRIVATE)
    }

    fun readAutoConnect(): Boolean = prefs?.getBoolean(KEY_AUTO_CONNECT, false) ?: false

    fun writeAutoConnect(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_AUTO_CONNECT, enabled)?.apply()
    }

    fun readSavedAuthKey(): String = prefs?.getString(KEY_AUTH_KEY, "").orEmpty()

    fun writeSavedAuthKey(authKey: String) {
        val trimmed = authKey.trim()
        prefs?.edit()?.apply {
            if (trimmed.isEmpty()) remove(KEY_AUTH_KEY) else putString(KEY_AUTH_KEY, trimmed)
        }?.apply()
    }
}
