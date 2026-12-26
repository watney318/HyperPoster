package com.hyper.poster.system

import android.content.Context
import android.content.res.Configuration
import androidx.core.content.edit

/**
 * Remembers the last surface color drawn for each (themeMode, systemDark) pair so MainActivity
 * can paint its window background before Compose renders its first frame (zero launch flash).
 */
object LaunchBackground {
    private const val PREFS_NAME = "hyperposter_launch_bg"

    private fun key(themeMode: String, systemDark: Boolean): String =
        "$themeMode/${if (systemDark) "night" else "day"}"

    private fun systemDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    fun peek(context: Context, themeMode: String): Int? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val k = key(themeMode, systemDark(context))
        return if (prefs.contains(k)) prefs.getInt(k, 0) else null
    }

    fun remember(context: Context, themeMode: String, color: Int) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val k = key(themeMode, systemDark(context))
        if (prefs.contains(k) && prefs.getInt(k, 0) == color) return
        prefs.edit { putInt(k, color) }
    }
}
