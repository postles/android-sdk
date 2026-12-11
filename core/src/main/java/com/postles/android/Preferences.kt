package com.postles.android

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager

class Preferences(context: Context) {

    var anonymousId: String?
        get() = getString("POSTLES_ANONYMOUS_ID")
        set(value) {
            setString("POSTLES_ANONYMOUS_ID", value)
        }

    var deviceUuid: String?
        get() = getString("POSTLES_DEVICE_UUID")
        set(value) {
            setString("POSTLES_DEVICE_UUID", value)
        }

    private val manager: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    internal fun getString(key: String, default: String? = null): String? =
        manager.getString(key, default)

    internal fun setString(key: String, value: String?) {
        manager.edit().putString(key, value).apply()
    }
}