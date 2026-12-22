package com.postles.android

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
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

    private val manager: SharedPreferences =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE).also { moveFromDefault(context, it) }

    internal fun getString(key: String, default: String? = null): String? =
        manager.getString(key, default)

    internal fun setString(key: String, value: String?) {
        manager.edit().putString(key, value).apply()
    }

    private fun moveFromDefault(context: Context, target: SharedPreferences) {
        val legacy = PreferenceManager.getDefaultSharedPreferences(context)
        val keys = legacy.all.keys.filter { it.startsWith(KEY_PREFIX) }
        if (keys.isEmpty()) return
        target.edit {
            keys.forEach { key -> if (!target.contains(key)) putString(key, legacy.getString(key, null)) }
        }
        legacy.edit { keys.forEach(::remove) }
    }

    companion object {
        const val FILE_NAME = "postles"
        private const val KEY_PREFIX = "POSTLES_"
    }
}
