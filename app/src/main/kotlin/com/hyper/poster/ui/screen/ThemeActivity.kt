package com.hyper.poster.ui.screen

import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.hyper.poster.R
import com.hyper.poster.system.AppSettings
import com.hyper.poster.system.LaunchBackground
import com.hyper.poster.ui.theme.AppTheme
import com.hyper.poster.ui.util.AppCard
import com.hyper.poster.ui.util.AppDropdownPreference
import com.hyper.poster.ui.util.FoldUnder
import com.hyper.poster.ui.util.PageScaffold
import com.hyper.poster.ui.util.firstCard
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.ColorSchemeMode

class ThemeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        val initial = AppSettings.load(this)
        LaunchBackground.peek(this, initial.themeMode)?.let {
            window.setBackgroundDrawable(ColorDrawable(it))
        }

        setContent {
            var settings by remember { mutableStateOf(AppSettings.load(this@ThemeActivity)) }
            val currentMode = settings.resolveColorSchemeMode()

            fun update(change: (AppSettings) -> AppSettings) {
                settings = change(settings).also { AppSettings.save(this@ThemeActivity, it) }
            }

            AppTheme(
                themeMode = currentMode,
                useOs4Ui = settings.useOs4Ui,
                cardGlass = settings.cardGlass,
            ) {
                ThemePageContent(
                    currentMode = currentMode,
                    onModeChange = { mode -> update { it.copy(themeMode = mode.name) } },
                    useOs4Ui = settings.useOs4Ui,
                    os4Supported = isRuntimeShaderSupported(),
                    onUseOs4UiChange = { on -> update { it.copy(useOs4Ui = on) } },
                    cardGlass = settings.cardGlass,
                    onCardGlassChange = { on -> update { it.copy(cardGlass = on) } },
                    isFloatingNavbar = settings.isFloatingNavbar,
                    onFloatingNavbarChange = { on -> update { it.copy(isFloatingNavbar = on) } },
                    isBlurEnabled = settings.isBlurEnabled,
                    onBlurEnabledChange = { on -> update { it.copy(isBlurEnabled = on) } },
                    onBack = { finish() },
                )
            }
        }
    }
}

@Composable
private fun ThemePageContent(
    currentMode: ColorSchemeMode,
    onModeChange: (ColorSchemeMode) -> Unit,
    useOs4Ui: Boolean,
    os4Supported: Boolean,
    onUseOs4UiChange: (Boolean) -> Unit,
    cardGlass: Boolean,
    onCardGlassChange: (Boolean) -> Unit,
    isFloatingNavbar: Boolean,
    onFloatingNavbarChange: (Boolean) -> Unit,
    isBlurEnabled: Boolean,
    onBlurEnabledChange: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    PageScaffold(
        title = stringResource(R.string.settings_theme),
        isBlurEnabled = isBlurEnabled,
        onBack = onBack,
    ) {
        item(key = "theme_card") {
            AppCard(modifier = Modifier.firstCard()) {
                Column {
                    if (os4Supported) {
                        val styles = listOf(
                            stringResource(R.string.ui_style_os4),
                            stringResource(R.string.ui_style_os3),
                        )
                        AppDropdownPreference(
                            title = stringResource(R.string.ui_style),
                            items = styles,
                            selectedIndex = if (useOs4Ui) 0 else 1,
                            onSelectedIndexChange = { onUseOs4UiChange(it == 0) },
                        )
                    }

                    val modesEnum = listOf(
                        ColorSchemeMode.System,
                        ColorSchemeMode.Light,
                        ColorSchemeMode.Dark,
                        ColorSchemeMode.MonetSystem,
                        ColorSchemeMode.MonetLight,
                        ColorSchemeMode.MonetDark,
                    )
                    val modeLabels = listOf(
                        stringResource(R.string.theme_system),
                        stringResource(R.string.theme_light),
                        stringResource(R.string.theme_dark),
                        stringResource(R.string.theme_monet_system),
                        stringResource(R.string.theme_monet_light),
                        stringResource(R.string.theme_monet_dark),
                    )
                    val currentIdx = modesEnum.indexOf(currentMode).coerceAtLeast(0)
                    AppDropdownPreference(
                        title = stringResource(R.string.theme_mode),
                        summary = modeLabels[currentIdx],
                        items = modeLabels,
                        selectedIndex = currentIdx,
                        onSelectedIndexChange = { onModeChange(modesEnum[it]) },
                    )

                    FoldUnder(visible = os4Supported && useOs4Ui) {
                        SwitchPreference(
                            title = stringResource(R.string.card_glass),
                            summary = stringResource(R.string.card_glass_summary),
                            checked = cardGlass,
                            onCheckedChange = onCardGlassChange,
                        )
                    }

                    FoldUnder(visible = !(os4Supported && useOs4Ui)) {
                        Column {
                            SwitchPreference(
                                title = stringResource(R.string.floating_navbar),
                                summary = stringResource(R.string.floating_navbar_summary),
                                checked = isFloatingNavbar,
                                onCheckedChange = onFloatingNavbarChange,
                            )
                            SwitchPreference(
                                title = stringResource(R.string.blur_enabled),
                                summary = stringResource(R.string.blur_enabled_summary),
                                checked = isBlurEnabled,
                                onCheckedChange = onBlurEnabledChange,
                            )
                        }
                    }
                }
            }
        }
    }
}
