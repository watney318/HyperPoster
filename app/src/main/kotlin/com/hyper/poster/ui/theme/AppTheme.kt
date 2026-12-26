package com.hyper.poster.ui.theme

import android.app.Activity
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.hyper.poster.ui.util.LocalCardGlass
import com.hyper.poster.ui.util.LocalOs4Ui
import com.hyper.poster.ui.util.LocalPageBackdrop
import com.hyper.poster.ui.util.isInDarkTheme
import com.hyper.poster.ui.util.rememberSurfaceBackdrop
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

@Composable
fun AppTheme(
    themeMode: ColorSchemeMode = ColorSchemeMode.System,
    useOs4Ui: Boolean = true,
    cardGlass: Boolean = true,
    content: @Composable () -> Unit,
) {
    val controller = remember(themeMode) { ThemeController(themeMode) }
    val os4Ui = remember(useOs4Ui) { useOs4Ui && isRuntimeShaderSupported() }
    MiuixTheme(
        controller = controller,
        content = {
            val isDark = isInDarkTheme()
            val view = LocalView.current
            if (!view.isInEditMode) {
                SideEffect {
                    val window = (view.context as? Activity)?.window ?: return@SideEffect
                    val insetsController = WindowCompat.getInsetsController(window, view)
                    insetsController.isAppearanceLightStatusBars = !isDark
                    insetsController.isAppearanceLightNavigationBars = !isDark
                }
            }
            CompositionLocalProvider(
                LocalOs4Ui provides os4Ui,
                LocalCardGlass provides cardGlass,
            ) {
                if (os4Ui) {
                    val rootBackdrop = rememberSurfaceBackdrop()
                    CompositionLocalProvider(LocalPageBackdrop provides rootBackdrop) {
                        Scaffold(contentWindowInsets = WindowInsets(0)) { content() }
                    }
                } else {
                    content()
                }
            }
        },
    )
}
