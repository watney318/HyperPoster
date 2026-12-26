package com.hyper.poster.ui.screen

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hyper.poster.BuildConfig
import com.hyper.poster.HyperPosterEngineHub
import com.hyper.poster.R
import com.hyper.poster.XposedStatusHolder
import com.hyper.poster.system.AppSettings
import com.hyper.poster.system.LaunchBackground
import com.hyper.poster.ui.component.RestartMenuGlassPopup
import com.hyper.poster.ui.component.RestartMenuGlassTrigger
import com.hyper.poster.ui.component.RestartMenuOs3
import com.hyper.poster.ui.theme.AppTheme
import com.hyper.poster.ui.util.AppCard
import com.hyper.poster.ui.util.LocalOs4Ui
import com.hyper.poster.ui.util.PageScaffold
import com.hyper.poster.ui.util.nextCard
import com.hyper.poster.wallpaper.SuperWallpaperApplier
import io.github.libxposed.service.HookedTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.theme.MiuixTheme

class DiagnosticsActivity : ComponentActivity() {

    private var resumeEpoch by mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        resumeEpoch++
    }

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
            val settings = remember(resumeEpoch) { AppSettings.load(this@DiagnosticsActivity) }
            AppTheme(
                themeMode = settings.resolveColorSchemeMode(),
                useOs4Ui = settings.useOs4Ui,
                cardGlass = settings.cardGlass,
            ) {
                DiagnosticsContent(
                    isBlurEnabled = settings.isBlurEnabled,
                    resumeKey = resumeEpoch,
                    onBack = { finish() },
                )
            }
        }
    }
}

@Composable
private fun DiagnosticsContent(
    isBlurEnabled: Boolean,
    resumeKey: Int,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val diag by HyperPosterEngineHub.diagnostics.collectAsState()
    val xposedService by XposedStatusHolder.service.collectAsState()

    var activeWallpaperSummary by remember { mutableStateOf(SuperWallpaperApplier.currentWallpaperSummary(context)) }
    var isActive by remember { mutableStateOf(SuperWallpaperApplier.isCurrentlyActive(context)) }
    var runningTargets by remember { mutableStateOf<List<HookedTarget>?>(null) }

    var restartMenuOpen by remember { mutableStateOf(false) }
    val restartAnchor = rememberGlassPopupAnchor()

    suspend fun refreshTargets() {
        activeWallpaperSummary = SuperWallpaperApplier.currentWallpaperSummary(context)
        isActive = SuperWallpaperApplier.isCurrentlyActive(context)
        runningTargets = withContext(Dispatchers.IO) { XposedStatusHolder.runningTargets() }
    }

    LaunchedEffect(resumeKey, xposedService, diag.wallpaperEngineActive) {
        refreshTargets()
    }

    PageScaffold(
        title = stringResource(R.string.diagnostics_title),
        isBlurEnabled = isBlurEnabled,
        onBack = onBack,
        actions = {
            if (LocalOs4Ui.current) {
                RestartMenuGlassTrigger(restartAnchor) { restartMenuOpen = true }
            } else {
                RestartMenuOs3(onRestarted = { scope.launch { refreshTargets() } })
            }
        },
        dialogs = {
            if (LocalOs4Ui.current) {
                Box(Modifier.fillMaxSize()) {
                    RestartMenuGlassPopup(
                        show = restartMenuOpen,
                        anchor = restartAnchor,
                        onDismiss = { restartMenuOpen = false },
                        onRestarted = { scope.launch { refreshTargets() } },
                    )
                }
            }
        },
    ) {
        item(key = "channels") {
            SmallTitle(text = stringResource(R.string.diagnostics_section_channels))
            AppCard(modifier = Modifier.nextCard()) {
                val xposedSummary = xposedService?.let { svc ->
                    val fw = runCatching { svc.frameworkName }.getOrDefault("LSPosed")
                    val api = runCatching { svc.apiVersion }.getOrDefault(102)
                    val targetCount = runningTargets?.size?.let { " · $it 个活跃进程" } ?: ""
                    "已连接 ($fw · API $api$targetCount)"
                } ?: "未激活（请在 LSPosed 启用并勾选作用域）"

                BasicComponent(
                    title = "应用版本",
                    summary = "v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
                )
                BasicComponent(title = "LSPosed 框架状态", summary = xposedSummary)
                BasicComponent(title = "com.android.systemui 注入", summary = diag.systemUiHookStatus)
                BasicComponent(title = "com.miui.miwallpaper 注入", summary = diag.miWallpaperHookStatus)
                BasicComponent(
                    title = "com.miui.aod 注入（锁屏编辑 / 玻璃时钟 / 全屏AOD）",
                    summary = diag.aodEditorHookStatus,
                )
                BasicComponent(
                    title = "HyperOS 全屏 AOD 协同",
                    summary = if (diag.systemFullAodEnabled) {
                        "已开启（和锁屏一致）· 已自动协同防过暗与防双缩放"
                    } else {
                        "未开启或使用自定义息屏（可在 系统设置 → 息屏与锁屏 → 息屏样式 中切换“和锁屏一致”）"
                    },
                )
                BasicComponent(
                    title = "前景景深 Surface（时钟上方）",
                    summary = if (diag.foregroundAttached) {
                        "已挂载 ${diag.foregroundWidth}×${diag.foregroundHeight} · 零撕裂同步就绪"
                    } else {
                        "待机中（锁屏亮屏时自动挂载）"
                    },
                )
                BasicComponent(
                    title = "当前系统壁纸引擎",
                    summary = "$activeWallpaperSummary · ${if (isActive || diag.wallpaperEngineActive) "运行中" else "未激活"} · state=${diag.currentState.name}",
                )
            }
        }

        val targets = runningTargets
        if (!targets.isNullOrEmpty()) {
            item(key = "running_targets") {
                SmallTitle(text = "活跃作用域进程（${targets.size}）")
                AppCard(modifier = Modifier.nextCard()) {
                    targets.forEach { target ->
                        BasicComponent(
                            title = target.processName,
                            summary = "PID ${target.pid} · 状态 ${target.state} · 已加载 code ${target.loadedVersionCode}",
                        )
                    }
                }
            }
        }

        item(key = "logs") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SmallTitle(text = stringResource(R.string.diagnostics_section_logs))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MiuixText(
                        text = stringResource(R.string.action_copy),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                val text = diag.recentLogs.joinToString("\n")
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("HyperPoster Logs", text))
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.diagnostics_logs_copied),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                    MiuixText(
                        text = stringResource(R.string.action_clear),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                HyperPosterEngineHub.clearLogs()
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.diagnostics_logs_cleared),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                }
            }

            AppCard(modifier = Modifier.nextCard()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (diag.recentLogs.isEmpty()) {
                        MiuixText(
                            text = stringResource(R.string.diagnostics_logs_empty),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    } else {
                        diag.recentLogs.asReversed().forEach { line ->
                            MiuixText(
                                text = line,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}
