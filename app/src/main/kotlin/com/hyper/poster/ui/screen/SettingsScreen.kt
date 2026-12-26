package com.hyper.poster.ui.screen

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hyper.poster.BuildConfig
import com.hyper.poster.HyperPosterEngineHub
import com.hyper.poster.R
import com.hyper.poster.library.PosterLibraryRepository
import com.hyper.poster.system.AppSettings
import com.hyper.poster.system.ScopeRestarter
import com.hyper.poster.ui.component.launchScopeRestart
import com.hyper.poster.ui.util.AppCard
import com.hyper.poster.ui.util.AppDialog
import com.hyper.poster.ui.util.AppDialogButton
import com.hyper.poster.ui.util.AppDialogButtonRole
import com.hyper.poster.ui.util.PageScaffold
import com.hyper.poster.ui.util.nextCard
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.LocalDismissState

@Composable
fun SettingsScreen(
    settings: AppSettings,
    isBlurEnabled: Boolean,
    extraBottomPadding: Dp,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val diag by HyperPosterEngineHub.diagnostics.collectAsState()
    val syncingBuiltins by PosterLibraryRepository.syncingBuiltins.collectAsState()

    var showRestartDialog by remember { mutableStateOf(false) }

    PageScaffold(
        title = stringResource(R.string.tab_settings),
        isBlurEnabled = isBlurEnabled,
        extraBottomPadding = extraBottomPadding,
        dialogs = {
            AppDialog(
                show = showRestartDialog,
                title = stringResource(R.string.settings_restart_scope),
                summary = "选择要重启的作用域进程，重启系统界面会导致屏幕短暂黑屏。",
                onDismissRequest = { showRestartDialog = false },
            ) {
                val dismiss = LocalDismissState.current
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    AppDialogButton(
                        modifier = Modifier.fillMaxWidth(),
                        text = stringResource(R.string.restart_scope),
                        role = AppDialogButtonRole.Primary,
                        onClick = {
                            showRestartDialog = false
                            launchScopeRestart(context, scope, ScopeRestarter.Target.ALL_SCOPE)
                        },
                    )
                    AppDialogButton(
                        modifier = Modifier.fillMaxWidth(),
                        text = stringResource(R.string.restart_systemui),
                        onClick = {
                            showRestartDialog = false
                            launchScopeRestart(context, scope, ScopeRestarter.Target.SYSTEM_UI)
                        },
                    )
                    AppDialogButton(
                        modifier = Modifier.fillMaxWidth(),
                        text = stringResource(R.string.restart_wallpaper),
                        onClick = {
                            showRestartDialog = false
                            launchScopeRestart(context, scope, ScopeRestarter.Target.MI_WALLPAPER)
                        },
                    )
                    AppDialogButton(
                        modifier = Modifier.fillMaxWidth(),
                        text = stringResource(R.string.restart_aod),
                        onClick = {
                            showRestartDialog = false
                            launchScopeRestart(context, scope, ScopeRestarter.Target.MIUI_AOD)
                        },
                    )
                    AppDialogButton(
                        modifier = Modifier.fillMaxWidth(),
                        text = stringResource(R.string.action_cancel),
                        onClick = { dismiss?.invoke() },
                    )
                }
            }
        },
    ) {
        item(key = "engine_section") {
            SmallTitle(text = stringResource(R.string.settings_engine))
            AppCard(modifier = Modifier.nextCard()) {
                SwitchPreference(
                    title = "锁屏时钟前景景深层（Floating.ca）",
                    summary = "双层 .tendies 壁纸将前景主体渲染在锁屏时钟正上方",
                    checked = diag.showForegroundOverlay,
                    onCheckedChange = { checked ->
                        HyperPosterEngineHub.setOptions(
                            showForeground = checked,
                            showHud = diag.showTelemetryHud,
                            gyroEnabled = diag.gyroEnabled,
                            homeWallpaperZoomEnabled = diag.homeWallpaperZoomEnabled,
                        )
                    },
                )
                SwitchPreference(
                    title = "陀螺仪空间视差（Gyro Parallax）",
                    summary = "亮屏锁屏与桌面微倾手机呈现双层 3D 视差（息屏/AOD 自动关闭）",
                    checked = diag.gyroEnabled,
                    onCheckedChange = { checked ->
                        HyperPosterEngineHub.setOptions(
                            showForeground = diag.showForegroundOverlay,
                            showHud = diag.showTelemetryHud,
                            gyroEnabled = checked,
                            homeWallpaperZoomEnabled = diag.homeWallpaperZoomEnabled,
                        )
                    },
                )
                SwitchPreference(
                    title = "桌面打开应用壁纸缩放",
                    summary = "仅在桌面态开启 HyperOS 原生壁纸缩放动画，不影响锁屏景深对齐",
                    checked = diag.homeWallpaperZoomEnabled,
                    onCheckedChange = { checked ->
                        HyperPosterEngineHub.setOptions(
                            showForeground = diag.showForegroundOverlay,
                            showHud = diag.showTelemetryHud,
                            gyroEnabled = diag.gyroEnabled,
                            homeWallpaperZoomEnabled = checked,
                        )
                    },
                )
                SwitchPreference(
                    title = "显示底部调试 HUD",
                    summary = "在壁纸底部显示状态、双层模式与实时帧率（日常使用可关闭）",
                    checked = diag.showTelemetryHud,
                    onCheckedChange = { checked ->
                        HyperPosterEngineHub.setOptions(
                            showForeground = diag.showForegroundOverlay,
                            showHud = checked,
                            gyroEnabled = diag.gyroEnabled,
                            homeWallpaperZoomEnabled = diag.homeWallpaperZoomEnabled,
                        )
                    },
                )
            }
        }

        item(key = "interface_section") {
            SmallTitle(text = stringResource(R.string.settings_interface))
            AppCard(modifier = Modifier.nextCard()) {
                val styleLabel = if (settings.useOs4Ui) {
                    stringResource(R.string.ui_style_os4)
                } else {
                    stringResource(R.string.ui_style_os3)
                }
                val modeLabel = themeModeDisplayName(settings.resolveColorSchemeMode())
                ArrowPreference(
                    title = stringResource(R.string.settings_theme),
                    summary = "$styleLabel · $modeLabel",
                    onClick = {
                        context.startActivity(Intent(context, ThemeActivity::class.java))
                    },
                )
            }
        }

        item(key = "system_section") {
            SmallTitle(text = stringResource(R.string.settings_system))
            AppCard(modifier = Modifier.nextCard()) {
                ArrowPreference(
                    title = stringResource(R.string.settings_restart_scope),
                    summary = stringResource(R.string.settings_restart_scope_summary),
                    onClick = { showRestartDialog = true },
                )
                val activeCount = countConnectedChannels(diag)
                ArrowPreference(
                    title = stringResource(R.string.settings_diagnostics),
                    summary = "$activeCount/3 作用域通道已连接 · 状态 ${diag.currentState.name}",
                    onClick = {
                        context.startActivity(Intent(context, DiagnosticsActivity::class.java))
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.library_rebuild),
                    summary = if (syncingBuiltins) {
                        "正在同步内置官方壁纸资源…"
                    } else {
                        "重新释放并校验 ${PosterLibraryRepository.BUILTIN_CATALOG.size} 款官方内置壁纸"
                    },
                    onClick = {
                        if (!syncingBuiltins) {
                            PosterLibraryRepository.syncBuiltins(context, force = true)
                            Toast.makeText(
                                context,
                                context.getString(R.string.library_syncing_toast),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
            }
        }

        item(key = "about_section") {
            SmallTitle(text = stringResource(R.string.settings_about))
            AppCard(modifier = Modifier.nextCard()) {
                BasicComponent(
                    title = stringResource(R.string.app_name),
                    summary = "v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
                )
                BasicComponent(
                    title = "模块简介",
                    summary = stringResource(R.string.module_description),
                )
            }
        }
    }
}

@Composable
internal fun themeModeDisplayName(mode: ColorSchemeMode): String = when (mode) {
    ColorSchemeMode.System -> stringResource(R.string.theme_system)
    ColorSchemeMode.Light -> stringResource(R.string.theme_light)
    ColorSchemeMode.Dark -> stringResource(R.string.theme_dark)
    ColorSchemeMode.MonetSystem -> stringResource(R.string.theme_monet_system)
    ColorSchemeMode.MonetLight -> stringResource(R.string.theme_monet_light)
    ColorSchemeMode.MonetDark -> stringResource(R.string.theme_monet_dark)
}
