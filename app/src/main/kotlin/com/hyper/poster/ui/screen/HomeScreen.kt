package com.hyper.poster.ui.screen

import android.content.Intent
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hyper.poster.BuildConfig
import com.hyper.poster.ChannelDiagnostics
import com.hyper.poster.HyperPosterEngineHub
import com.hyper.poster.R
import com.hyper.poster.XposedStatusHolder
import com.hyper.poster.caml.PosterAppearance
import com.hyper.poster.caml.PosterRenderSnapshot
import com.hyper.poster.caml.PosterState
import com.hyper.poster.library.PosterLibraryItem
import com.hyper.poster.library.PosterLibraryRepository
import com.hyper.poster.renderer.GyroParallaxController
import com.hyper.poster.system.ScopeRestarter
import com.hyper.poster.ui.component.RestartMenuGlassPopup
import com.hyper.poster.ui.component.RestartMenuGlassTrigger
import com.hyper.poster.ui.component.RestartMenuOs3
import com.hyper.poster.ui.component.StatusIcons
import com.hyper.poster.ui.util.AppCard
import com.hyper.poster.ui.util.AppDialog
import com.hyper.poster.ui.util.AppDialogButton
import com.hyper.poster.ui.util.AppDialogButtonRole
import com.hyper.poster.ui.util.AppTabRow
import com.hyper.poster.ui.util.LocalCardGlass
import com.hyper.poster.ui.util.LocalOs4Ui
import com.hyper.poster.ui.util.PageScaffold
import com.hyper.poster.ui.util.firstCard
import com.hyper.poster.ui.util.isInDarkTheme
import com.hyper.poster.ui.util.nextCard
import com.hyper.poster.wallpaper.SuperWallpaperApplier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.material.GlassEdgeStrokes
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.utils.TiltFeedback
import top.yukonga.miuix.kmp.utils.pressable

@Composable
fun HomeScreen(
    isBlurEnabled: Boolean,
    isCurrent: () -> Boolean,
    resumeKey: Int,
    extraBottomPadding: Dp,
    onNavigateToLibrary: () -> Unit,
    onNavigateToSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val diag by HyperPosterEngineHub.diagnostics.collectAsState()
    val xposedService by XposedStatusHolder.service.collectAsState()
    val libraryItems by PosterLibraryRepository.items.collectAsState()
    val activePosterId by PosterLibraryRepository.activeId.collectAsState()
    val syncingBuiltins by PosterLibraryRepository.syncingBuiltins.collectAsState()

    var isWallpaperActive by remember { mutableStateOf(SuperWallpaperApplier.isCurrentlyActive(context)) }
    var staleTargets by remember { mutableStateOf(XposedStatusHolder.StaleTargets.NONE) }
    var confirmStaleRestart by remember { mutableStateOf(false) }

    var restartMenuOpen by remember { mutableStateOf(false) }
    val restartAnchor = rememberGlassPopupAnchor()

    val current = isCurrent()
    suspend fun refreshStatus() {
        isWallpaperActive = SuperWallpaperApplier.isCurrentlyActive(context)
        staleTargets = withContext(Dispatchers.IO) { XposedStatusHolder.staleTargets() }
    }

    LaunchedEffect(current, resumeKey, xposedService, diag.wallpaperEngineActive) {
        if (current) {
            refreshStatus()
        }
    }

    val activeItem = remember(libraryItems, activePosterId) {
        libraryItems.firstOrNull { it.id == activePosterId } ?: libraryItems.firstOrNull()
    }

    PageScaffold(
        title = stringResource(R.string.app_name),
        isBlurEnabled = isBlurEnabled,
        extraBottomPadding = extraBottomPadding,
        actions = {
            if (LocalOs4Ui.current) {
                RestartMenuGlassTrigger(restartAnchor) { restartMenuOpen = true }
            } else {
                RestartMenuOs3(onRestarted = { scope.launch { refreshStatus() } })
            }
        },
        dialogs = {
            if (LocalOs4Ui.current) {
                Box(Modifier.fillMaxSize()) {
                    RestartMenuGlassPopup(
                        show = restartMenuOpen,
                        anchor = restartAnchor,
                        onDismiss = { restartMenuOpen = false },
                        onRestarted = { scope.launch { refreshStatus() } },
                    )
                }
            }
            AppDialog(
                show = confirmStaleRestart,
                title = stringResource(R.string.restart_stale),
                summary = stringResource(R.string.restart_confirm_summary),
                onDismissRequest = { confirmStaleRestart = false },
            ) {
                val dismiss = LocalDismissState.current
                Row(horizontalArrangement = Arrangement.SpaceBetween) {
                    AppDialogButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.action_cancel),
                        onClick = { dismiss?.invoke() },
                    )
                    Spacer(Modifier.width(16.dp))
                    AppDialogButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.restart_action),
                        role = AppDialogButtonRole.Primary,
                        onClick = {
                            confirmStaleRestart = false
                            scope.launch {
                                val taken = staleTargets
                                val res = withContext(Dispatchers.IO) { ScopeRestarter.restartStale(taken) }
                                if (res.success) {
                                    staleTargets = XposedStatusHolder.StaleTargets.NONE
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.restart_triggered, res.label),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                } else {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.restart_root_failed),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                    staleTargets = withContext(Dispatchers.IO) { XposedStatusHolder.staleTargets() }
                                }
                            }
                        },
                    )
                }
            }
        },
    ) {
        item(key = "hero_status") {
            HeroStatusCard(
                diag = diag,
                xposedFrameworkLabel = xposedService?.let { svc ->
                    val fw = runCatching { svc.frameworkName }.getOrDefault("LSPosed")
                    val api = runCatching { svc.apiVersion }.getOrDefault(102)
                    "$fw · API $api"
                },
                wallpaperActive = isWallpaperActive || diag.wallpaperEngineActive,
                stale = staleTargets,
                onClick = {
                    if (staleTargets.hasStale) {
                        confirmStaleRestart = true
                    } else {
                        scope.launch { refreshStatus() }
                    }
                },
            )
        }

        item(key = "preview_card") {
            SmallTitle(text = stringResource(R.string.section_preview))
            LivePreviewCard(
                activeItem = activeItem,
                diag = diag,
                isVisible = current,
                onOpenLibrary = onNavigateToLibrary,
            )
        }

        item(key = "quick_entries") {
            SmallTitle(text = stringResource(R.string.section_quick_entries))
            AppCard(modifier = Modifier.nextCard()) {
                val librarySummary = if (syncingBuiltins) {
                    "正在同步内置壁纸资源…"
                } else {
                    "当前：${activeItem?.name ?: "加载中"} · 共 ${libraryItems.size} 款"
                }
                ArrowPreference(
                    title = stringResource(R.string.tab_library),
                    summary = librarySummary,
                    onClick = onNavigateToLibrary,
                )
                ArrowPreference(
                    title = stringResource(R.string.settings_engine),
                    summary = buildString {
                        append(if (diag.showForegroundOverlay) "双层景深开" else "双层景深关")
                        append(" · ")
                        append(if (diag.gyroEnabled) "陀螺仪开" else "陀螺仪关")
                    },
                    onClick = onNavigateToSettings,
                )
                val activeCount = countConnectedChannels(diag)
                ArrowPreference(
                    title = stringResource(R.string.settings_diagnostics),
                    summary = "$activeCount/3 作用域已连接 · 前景层${if (diag.foregroundAttached) "已挂载" else "待机"} · ${diag.recentLogs.size} 条日志",
                    onClick = {
                        context.startActivity(Intent(context, DiagnosticsActivity::class.java))
                    },
                )
            }
        }
    }
}

internal fun isChannelConnected(status: String): Boolean =
    !status.startsWith("未收到心跳") && !status.contains("正在重启")

internal fun countConnectedChannels(diag: ChannelDiagnostics): Int =
    listOf(diag.systemUiHookStatus, diag.miWallpaperHookStatus, diag.aodEditorHookStatus)
        .count(::isChannelConnected)

@Composable
private fun HeroStatusCard(
    diag: ChannelDiagnostics,
    xposedFrameworkLabel: String?,
    wallpaperActive: Boolean,
    stale: XposedStatusHolder.StaleTargets,
    onClick: () -> Unit,
) {
    val darkTheme = isInDarkTheme()
    val dynamicColor = MiuixTheme.isDynamicColor
    val connectedCount = countConnectedChannels(diag)
    val activated = xposedFrameworkLabel != null || connectedCount > 0
    val staleHere = activated && stale.hasStale
    val problem = !activated || staleHere

    val statusColor = if (problem) {
        when {
            dynamicColor -> MiuixTheme.colorScheme.errorContainer
            darkTheme -> Color(0xFF3D1C1C)
            else -> Color(0xFFFDE8E8)
        }
    } else {
        when {
            dynamicColor -> MiuixTheme.colorScheme.secondaryContainer
            darkTheme -> Color(0xFF1A3825)
            else -> Color(0xFFDFFAE4)
        }
    }
    val iconTint = if (problem) {
        if (dynamicColor) MiuixTheme.colorScheme.error.copy(alpha = 0.8f)
        else Color(0xFFDC3545)
    } else {
        if (dynamicColor) MiuixTheme.colorScheme.primary.copy(alpha = 0.8f)
        else Color(0xFF36D167)
    }

    val titleText = when {
        !activated -> stringResource(R.string.home_status_inactive)
        staleHere -> stringResource(R.string.home_stale_title)
        connectedCount in 1..2 -> stringResource(R.string.home_status_partial)
        else -> stringResource(R.string.home_status_active)
    }
    val subtitleText = when {
        !activated -> stringResource(R.string.home_status_inactive_hint)
        staleHere -> stringResource(R.string.home_stale_summary, stale.count)
        else -> "v${BuildConfig.VERSION_NAME} · $connectedCount/3 通道已连接 · ${if (wallpaperActive) "超级壁纸运行中" else "未应用超级壁纸"}"
    }
    val bottomBadge = when {
        !activated -> null
        staleHere -> stringResource(R.string.home_stale_action)
        else -> xposedFrameworkLabel ?: stringResource(R.string.app_name)
    }

    val statusShape = remember { GlassShape(CardDefaults.CornerRadius) }
    val statusFrame = if (LocalOs4Ui.current && LocalCardGlass.current) {
        Modifier.glassPanel(
            backdrop = null,
            shape = statusShape,
            stroke = GlassEdgeStrokes.forTheme(darkTheme),
            shadow = GlassShadows.Regular,
            fallback = Modifier,
        )
    } else {
        Modifier
    }

    val statusContent: @Composable ColumnScope.() -> Unit = {
        Box {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .offset(27.dp, 31.dp),
                contentAlignment = Alignment.BottomEnd,
            ) {
                Icon(
                    modifier = Modifier.size(110.dp),
                    imageVector = if (problem) StatusIcons.ErrorOutline else StatusIcons.CheckCircleOutline,
                    tint = iconTint,
                    contentDescription = null,
                )
            }
            if (bottomBadge != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    contentAlignment = Alignment.BottomStart,
                ) {
                    MiuixText(
                        text = bottomBadge,
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                contentAlignment = Alignment.TopStart,
            ) {
                Column(modifier = Modifier.padding(bottom = if (bottomBadge != null) 42.dp else 8.dp)) {
                    MiuixText(
                        text = titleText,
                        style = MiuixTheme.textStyles.title3,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    MiuixText(
                        text = subtitleText,
                        style = MiuixTheme.textStyles.body2,
                    )
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .firstCard(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (LocalOs4Ui.current) {
                val interaction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pressable(
                            interactionSource = interaction,
                            indication = TiltFeedback(),
                            delay = null,
                        )
                        .combinedClickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = onClick,
                        ),
                ) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(statusFrame)
                            .clip(statusShape)
                            .indication(interaction, LocalIndication.current),
                        colors = CardDefaults.defaultColors(color = statusColor),
                        pressFeedbackType = PressFeedbackType.None,
                        showIndication = false,
                        content = statusContent,
                    )
                }
            } else {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.defaultColors(color = statusColor),
                    onClick = onClick,
                    showIndication = true,
                    pressFeedbackType = PressFeedbackType.Tilt,
                    content = statusContent,
                )
            }
        }
    }
}

@Composable
private fun LivePreviewCard(
    activeItem: PosterLibraryItem?,
    diag: ChannelDiagnostics,
    isVisible: Boolean,
    onOpenLibrary: () -> Unit,
) {
    val context = LocalContext.current
    var previewStage by remember { mutableFloatStateOf(0f) }
    var previewDark by remember { mutableStateOf(true) }
    var previewTick by remember { mutableLongStateOf(0L) }

    val previewScene = remember(activeItem?.id, activeItem?.bundle) {
        PosterLibraryRepository.createSceneFor(activeItem, useHardwareBitmaps = false)
    }
    DisposableEffect(previewScene) {
        onDispose { previewScene.dispose() }
    }

    LaunchedEffect(previewScene) {
        withContext(Dispatchers.IO) {
            runCatching { previewScene.preloadAssets() }
        }
        previewTick = System.nanoTime()
    }

    val previewState = when {
        previewStage < -0.4f -> PosterState.SLEEP
        previewStage > 0.5f -> PosterState.UNLOCK
        else -> PosterState.LOCKED
    }
    val previewAppearance = if (previewDark) PosterAppearance.DARK else PosterAppearance.LIGHT

    LaunchedEffect(previewScene, previewState, previewAppearance) {
        previewScene.onStateTransition(previewState, previewAppearance, immediate = false)
    }

    val gyroController = remember(context, previewScene) {
        GyroParallaxController(context) { pitch, roll ->
            previewScene.setGyroTilt(pitch, roll)
            previewTick = System.nanoTime()
        }
    }
    DisposableEffect(gyroController, previewScene, isVisible, previewState, diag.gyroEnabled) {
        previewScene.setGyroEnabled(diag.gyroEnabled)
        val shouldSense = isVisible && diag.gyroEnabled && previewState != PosterState.SLEEP
        gyroController.setActive(shouldSense)
        onDispose {
            gyroController.setActive(false)
        }
    }

    // Pause frame ticking when user is on another tab to avoid background GPU load.
    LaunchedEffect(previewScene, isVisible) {
        if (!isVisible) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                val dt = if (lastNanos == 0L) 1f / 60f
                else ((frameNanos - lastNanos) / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.05f)
                lastNanos = frameNanos
                if (previewScene.step(dt)) {
                    previewTick = frameNanos
                }
            }
        }
    }

    val activeThumb = remember(activeItem?.thumbnailPath) {
        activeItem?.thumbnailPath?.let { path ->
            runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()
        }
    }

    AppCard(modifier = Modifier.nextCard()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Active poster header row (tapping jumps directly to Wallpaper Library tab)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f))
                    .clickable(onClick = onOpenLibrary)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(34.dp)
                        .height(64.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0xFF4E222A), Color(0xFF2E1219), Color(0xFF16090E)),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (activeThumb != null) {
                        Image(
                            bitmap = activeThumb,
                            contentDescription = activeItem?.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        MiuixText(
                            text = "HP",
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    MiuixText(
                        text = activeItem?.name ?: "加载中…",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    MiuixText(
                        text = activeItem?.subtitle ?: "iOS 多状态交互壁纸",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                MiuixText(
                    text = "切换 ›",
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.primary,
                )
            }

            // Dual-layer lockscreen preview canvas
            val clockAlpha = (1f - previewStage.coerceIn(0f, 1f) * 1.4f).coerceIn(0f, 1f)
            val previewSplitFg = diag.showForegroundOverlay &&
                previewStage >= -0.05f &&
                clockAlpha > 0.02f
            val snapshot = PosterRenderSnapshot(
                state = previewState,
                appearance = previewAppearance,
                stageValue = previewStage,
                rawUnlockRatio = previewStage.coerceIn(0f, 1f),
                foregroundAttached = true,
                showForegroundOverlay = diag.showForegroundOverlay,
                showTelemetryHud = diag.showTelemetryHud,
                fgOverlayAlpha = if (previewSplitFg) 1f else 0f,
                fgSplitSettled = previewSplitFg,
                keepForegroundOnBackground = false,
                measuredFps = 120f,
                lastSignalSource = "preview",
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth(0.54f)
                    .aspectRatio(9f / 19.5f)
                    .align(Alignment.CenterHorizontally)
                    .clip(RoundedCornerShape(26.dp))
                    .border(
                        width = 1.dp,
                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.35f),
                        shape = RoundedCornerShape(26.dp),
                    )
                    .background(Color.Black),
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    @Suppress("UNUSED_EXPRESSION")
                    previewTick
                    val w = size.width.toInt()
                    val h = size.height.toInt()
                    if (w > 0 && h > 0) {
                        previewScene.drawBackground(
                            drawContext.canvas.nativeCanvas,
                            w,
                            h,
                            snapshot,
                        )
                    }
                }

                if (clockAlpha > 0.02f) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        MiuixText(
                            text = "12月26日 周六",
                            fontSize = 11.sp,
                            color = Color.White.copy(alpha = 0.85f * clockAlpha),
                        )
                        MiuixText(
                            text = "09:41",
                            fontSize = 54.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White.copy(alpha = 0.96f * clockAlpha),
                        )
                    }
                }

                if (previewScene.hasForegroundContent(snapshot)) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        @Suppress("UNUSED_EXPRESSION")
                        previewTick
                        val w = size.width.toInt()
                        val h = size.height.toInt()
                        if (w > 0 && h > 0) {
                            previewScene.drawForeground(
                                drawContext.canvas.nativeCanvas,
                                w,
                                h,
                                snapshot,
                                clearCanvas = false,
                            )
                        }
                    }
                }
            }

            // State segmented control (OS4 GlassSegmentedTabRow / OS3 TabRow)
            val stateTabs = listOf(
                stringResource(R.string.preview_state_aod),
                stringResource(R.string.preview_state_lock),
                stringResource(R.string.preview_state_home),
            )
            val selectedStateIdx = when {
                previewStage < -0.5f -> 0
                previewStage > 0.5f -> 2
                else -> 1
            }
            AppTabRow(
                tabs = stateTabs,
                selectedTabIndex = selectedStateIdx,
                onTabSelected = { idx ->
                    when (idx) {
                        0 -> {
                            previewStage = -1f
                            previewScene.onStateTransition(PosterState.SLEEP, previewAppearance, immediate = false)
                        }
                        1 -> {
                            previewStage = 0f
                            previewScene.onStateTransition(PosterState.LOCKED, previewAppearance, immediate = false)
                        }
                        else -> {
                            previewStage = 1f
                            previewScene.onStateTransition(PosterState.UNLOCK, previewAppearance, immediate = false)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            // Appearance pill + scrub ratio label & slider
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MiuixText(
                        text = "连续跟手进度：${"%.2f".format(previewStage)}",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(MiuixTheme.colorScheme.secondaryContainer)
                            .clickable { previewDark = !previewDark }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        MiuixText(
                            text = if (previewDark) {
                                stringResource(R.string.preview_appearance_dark)
                            } else {
                                stringResource(R.string.preview_appearance_light)
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
                Slider(
                    value = previewStage,
                    onValueChange = { v ->
                        previewStage = v
                        if (v >= 0f) {
                            previewScene.onScrubUnlockRatio(v, previewAppearance, 1f / 60f)
                        }
                        previewTick = System.nanoTime()
                    },
                    valueRange = -1f..1f,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Primary / Secondary apply buttons
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    text = stringResource(R.string.apply_super_wallpaper),
                    onClick = {
                        SuperWallpaperApplier.applyAsSuperWallpaperDirect(context)
                        Toast.makeText(
                            context,
                            context.getString(R.string.apply_super_wallpaper_toast),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    text = stringResource(R.string.open_super_wallpaper_list),
                    onClick = {
                        if (!SuperWallpaperApplier.openHyperOsSuperWallpaperSettings(context)) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.open_super_wallpaper_list_missing),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
