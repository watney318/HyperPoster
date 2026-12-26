package com.hyper.poster.ui.util

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.hyper.poster.R
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.GlassEdgeStrokes
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun PageScaffold(
    title: String,
    isBlurEnabled: Boolean,
    extraBottomPadding: Dp = 0.dp,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    dialogs: @Composable () -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        if (LocalOs4Ui.current) {
            PageScaffoldOs4(
                title = title,
                extraBottomPadding = extraBottomPadding,
                onBack = onBack,
                actions = actions,
                floatingActionButton = floatingActionButton,
                dialogs = dialogs,
                content = content,
            )
        } else {
            PageScaffoldOs3(
                title = title,
                isBlurEnabled = isBlurEnabled,
                extraBottomPadding = extraBottomPadding,
                onBack = onBack,
                actions = actions,
                floatingActionButton = floatingActionButton,
                dialogs = dialogs,
                content = content,
            )
        }
    }
}

@Composable
private fun PageScaffoldOs4(
    title: String,
    extraBottomPadding: Dp,
    onBack: (() -> Unit)?,
    actions: @Composable RowScope.() -> Unit,
    floatingActionButton: @Composable () -> Unit,
    dialogs: @Composable () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop()

    CompositionLocalProvider(LocalPageBackdrop provides backdrop) {
        Scaffold(
            floatingActionButton = floatingActionButton,
            topBar = {
                GlassPageBar(
                    title = title,
                    backdrop = backdrop,
                    scrollBehavior = scrollBehavior,
                    onBack = onBack,
                    actions = actions,
                )
            },
            contentWindowInsets = pageContentWindowInsets(),
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier),
            ) {
                PageList(
                    scrollBehavior = scrollBehavior,
                    contentPadding = PaddingValues(
                        top = innerPadding.calculateTopPadding(),
                        bottom = maxOf(innerPadding.calculateBottomPadding(), extraBottomPadding) + pageEndGap,
                    ),
                    content = content,
                )
            }
        }
        dialogs()
    }
}

@Composable
private fun PageScaffoldOs3(
    title: String,
    isBlurEnabled: Boolean,
    extraBottomPadding: Dp,
    onBack: (() -> Unit)?,
    actions: @Composable RowScope.() -> Unit,
    floatingActionButton: @Composable () -> Unit,
    dialogs: @Composable () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop()
    val blurActive = isBlurEnabled && backdrop != null
    val barColor = if (blurActive) Color.Transparent else MiuixTheme.colorScheme.surface

    Scaffold(
        popupHost = { },
        floatingActionButton = floatingActionButton,
        topBar = {
            BlurredBar(backdrop, blurActive, scrollBehavior) {
                TopAppBar(
                    title = title,
                    color = barColor,
                    scrollBehavior = scrollBehavior,
                    navigationIcon = { if (onBack != null) PageBackButton(onBack) },
                    actions = actions,
                )
            }
        },
        contentWindowInsets = pageContentWindowInsets(),
    ) { innerPadding ->
        Box(modifier = if (blurActive) Modifier.layerBackdrop(backdrop) else Modifier) {
            val bottom =
                maxOf(innerPadding.calculateBottomPadding(), extraBottomPadding) + pageEndGap
            PageList(
                scrollBehavior = scrollBehavior,
                contentPadding = PaddingValues(
                    top = innerPadding.calculateTopPadding(),
                    bottom = bottom,
                ),
                content = content,
            )
        }
    }
    dialogs()
}

@Composable
private fun PageList(
    scrollBehavior: ScrollBehavior,
    contentPadding: PaddingValues,
    content: LazyListScope.() -> Unit,
) {
    LazyColumn(
        overscrollEffect = null,
        modifier = Modifier
            .fillMaxSize()
            .pageScrollModifiers(showTopAppBar = true, topAppBarScrollBehavior = scrollBehavior),
        contentPadding = contentPadding,
        content = content,
    )
}

@Composable
fun PageBackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) {
        val layoutDirection = LocalLayoutDirection.current
        val icon = remember { MiuixIcons.Symbol.Back.toImageVector() }
        Icon(
            modifier = Modifier.graphicsLayer {
                if (layoutDirection == LayoutDirection.Rtl) scaleX = -1f
            },
            imageVector = icon,
            contentDescription = stringResource(R.string.action_back),
            tint = MiuixTheme.colorScheme.onBackground,
        )
    }
}

@Composable
fun GlassPageBar(
    title: String,
    backdrop: LayerBackdrop?,
    scrollBehavior: ScrollBehavior?,
    onBack: (() -> Unit)? = null,
    expandable: Boolean = true,
    defaultWindowInsetsPadding: Boolean = true,
    titleAlpha: () -> Float = { 1f },
    actions: @Composable RowScope.() -> Unit = {},
) {
    GlassTopAppBar(
        title = title,
        scrollBehavior = scrollBehavior,
        backdrop = backdrop,
        progressiveBlur = true,
        style = GlassDefaults.style(isInDarkTheme()),
        stroke = GlassEdgeStrokes.forTheme(
            isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f,
            light = GlassEdgeStrokes.MiddleLight,
            dark = GlassEdgeStrokes.MiddleDark,
        ),
        expandable = expandable,
        defaultWindowInsetsPadding = defaultWindowInsetsPadding,
        titleAlpha = titleAlpha,
        navigationIcon = { if (onBack != null) PageBackButtonOs4(onBack) },
        actions = actions,
    )
}

@Composable
private fun PageBackButtonOs4(onBack: () -> Unit) {
    GlassIconButton(onClick = onBack) {
        val layoutDirection = LocalLayoutDirection.current
        val icon = remember { MiuixIcons.Symbol.ChevronBackward.toImageVector() }
        Icon(
            modifier = Modifier
                .size(24.dp)
                .graphicsLayer {
                    if (layoutDirection == LayoutDirection.Rtl) scaleX = -1f
                },
            imageVector = icon,
            contentDescription = stringResource(R.string.action_back),
            tint = MiuixTheme.colorScheme.onSurface,
        )
    }
}
