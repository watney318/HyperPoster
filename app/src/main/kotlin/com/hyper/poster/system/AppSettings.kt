package com.hyper.poster.system

import android.content.Context
import androidx.core.content.edit
import top.yukonga.miuix.kmp.theme.ColorSchemeMode

/**
 * UI appearance preferences for HyperPoster, modeled after HyperMusicCover's OS4/OS3 settings.
 */
data class AppSettings(
    val themeMode: String = ColorSchemeMode.System.name,
    val useOs4Ui: Boolean = true,
    val cardGlass: Boolean = true,
    val isFloatingNavbar: Boolean = false,
    val isBlurEnabled: Boolean = true,
) {
    fun resolveColorSchemeMode(): ColorSchemeMode = runCatching {
        ColorSchemeMode.valueOf(themeMode)
    }.getOrDefault(ColorSchemeMode.System)

    companion object {
        private const val PREFS_NAME = "hyperposter_ui_settings"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_OS4_UI = "os4_ui"
        private const val KEY_CARD_GLASS = "card_glass"
        private const val KEY_FLOATING_NAVBAR = "floating_navbar"
        private const val KEY_BLUR_ENABLED = "blur_enabled"

        fun load(context: Context): AppSettings {
            val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return AppSettings(
                themeMode = sp.getString(KEY_THEME_MODE, ColorSchemeMode.System.name)
                    ?: ColorSchemeMode.System.name,
                useOs4Ui = sp.getBoolean(KEY_OS4_UI, true),
                cardGlass = sp.getBoolean(KEY_CARD_GLASS, true),
                isFloatingNavbar = sp.getBoolean(KEY_FLOATING_NAVBAR, false),
                isBlurEnabled = sp.getBoolean(KEY_BLUR_ENABLED, true),
            )
        }

        fun save(context: Context, settings: AppSettings) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                putString(KEY_THEME_MODE, settings.themeMode)
                putBoolean(KEY_OS4_UI, settings.useOs4Ui)
                putBoolean(KEY_CARD_GLASS, settings.cardGlass)
                putBoolean(KEY_FLOATING_NAVBAR, settings.isFloatingNavbar)
                putBoolean(KEY_BLUR_ENABLED, settings.isBlurEnabled)
            }
        }
    }
}
