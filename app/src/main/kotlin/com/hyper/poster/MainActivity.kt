package com.hyper.poster

import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.animate
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hyper.poster.system.AppNightMode
import com.hyper.poster.system.AppSettings
import com.hyper.poster.system.LaunchBackground
import com.hyper.poster.ui.component.PagerNavigationSpringSpec
import com.hyper.poster.ui.screen.HomeScreen
import com.hyper.poster.ui.screen.LibraryScreen
import com.hyper.poster.ui.screen.SettingsScreen
import com.hyper.poster.ui.theme.AppTheme
import com.hyper.poster.ui.util.LocalOs4Ui
import com.hyper.poster.ui.util.LocalPageBackdrop
import com.hyper.poster.ui.util.isInDarkTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.FloatingNavigationBar
import top.yukonga.miuix.kmp.basic.FloatingNavigationBarItem
import top.yukonga.miuix.kmp.basic.FloatingToolbarDefaults
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurDefaults
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen as HomeSymbol
import top.yukonga.miuix.kmp.icon.symbol.Settings as SettingsSymbol
import top.yukonga.miuix.kmp.icon.symbol.Wallpaper as WallpaperSymbol
import top.yukonga.miuix.kmp.material.EdgeStrokes
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.edgeStroke
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

class MainActivity : ComponentActivity() {

    private var resumeEpoch by mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        resumeEpoch++
    }

    override fun onStop() {
        super.onStop()
        AppNightMode.apply(this, AppSettings.load(this).themeMode)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        val initialSettings = AppSettings.load(this)
        LaunchBackground.peek(this, initialSettings.themeMode)?.let {
            window.setBackgroundDrawable(ColorDrawable(it))
        }
        AppNightMode.apply(this, initialSettings.themeMode)

        setContent {
            val settings = remember(resumeEpoch) { AppSettings.load(this@MainActivity) }
            val themeMode = remember(settings.themeMode) { settings.resolveColorSchemeMode() }

            AppTheme(
                themeMode = themeMode,
                useOs4Ui = settings.useOs4Ui,
                cardGlass = settings.cardGlass,
            ) {
                val surface = MiuixTheme.colorScheme.surface
                LaunchedEffect(surface, settings.themeMode) {
                    LaunchBackground.remember(this@MainActivity, settings.themeMode, surface.toArgb())
                }

                MainShell(
                    settings = settings,
                    resumeKey = resumeEpoch,
                )
            }
        }
    }
}

@Composable
private fun MainShell(
    settings: AppSettings,
    resumeKey: Int,
) {
    val pagerState = rememberPagerState(pageCount = { 3 })
    var selectedIndex by remember { mutableIntStateOf(0) }
    var isNavigating by remember { mutableStateOf(false) }
    var navJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    val tabLabels = listOf(
        stringResource(R.string.tab_home),
        stringResource(R.string.tab_library),
        stringResource(R.string.tab_settings),
    )
    val tabIcons = remember {
        listOf(
            MiuixIcons.Symbol.HomeSymbol.toImageVector(),
            MiuixIcons.Symbol.WallpaperSymbol.toImageVector(),
            MiuixIcons.Symbol.SettingsSymbol.toImageVector(),
        )
    }

    val onHomePage = remember { derivedStateOf { pagerState.currentPage == 0 } }
    val isHomeCurrent: () -> Boolean = remember(onHomePage) { { onHomePage.value } }

    LaunchedEffect(pagerState.currentPage) {
        if (!isNavigating && selectedIndex != pagerState.currentPage) {
            selectedIndex = pagerState.currentPage
        }
    }

    val surfaceColor = MiuixTheme.colorScheme.surface
    val os4 = LocalOs4Ui.current
    val backdropActive = settings.isBlurEnabled || os4
    val backdrop = rememberLayerBackdrop {
        drawRect(surfaceColor)
        drawContent()
    }

    fun goToPage(index: Int) {
        if (index == selectedIndex) return
        navJob?.cancel()
        selectedIndex = index
        isNavigating = true
        navJob = scope.launch {
            val myJob = coroutineContext.job
            try {
                pagerState.scroll(MutatePriority.UserInput) {
                    val layoutInfo = pagerState.layoutInfo
                    val pageSize = layoutInfo.pageSize + layoutInfo.pageSpacing
                    val distance = index - pagerState.currentPage - pagerState.currentPageOffsetFraction
                    val scrollPixels = distance * pageSize
                    var prev = 0f
                    animate(
                        initialValue = 0f,
                        targetValue = scrollPixels,
                        animationSpec = PagerNavigationSpringSpec,
                    ) { current, _ ->
                        prev += scrollBy(current - prev)
                    }
                }
                if (pagerState.currentPage != index) {
                    pagerState.scrollToPage(index)
                }
            } finally {
                if (navJob == myJob) {
                    isNavigating = false
                    if (pagerState.currentPage != index) {
                        selectedIndex = pagerState.currentPage
                    }
                }
            }
        }
    }

    BackHandler(enabled = selectedIndex != 0) {
        goToPage(0)
    }

    Scaffold(
        bottomBar = {
            AppBottomNavigationBar(
                items = tabLabels,
                icons = tabIcons,
                selectedIndex = selectedIndex,
                backdrop = backdrop,
                isFloatingNavbar = settings.isFloatingNavbar,
                blurActive = settings.isBlurEnabled,
                onItemSelected = ::goToPage,
            )
        },
    ) { globalPadding ->
        val navBarHeight = globalPadding.calculateBottomPadding()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (backdropActive) Modifier.layerBackdrop(backdrop) else Modifier)
                .background(surfaceColor),
        ) {
            CompositionLocalProvider(
                LocalPageBackdrop provides backdrop.takeIf { backdropActive },
            ) {
                HorizontalPager(
                    state = pagerState,
                    beyondViewportPageCount = 1,
                    overscrollEffect = null,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    when (page) {
                        0 -> HomeScreen(
                            isBlurEnabled = settings.isBlurEnabled,
                            isCurrent = isHomeCurrent,
                            resumeKey = resumeKey,
                            extraBottomPadding = navBarHeight,
                            onNavigateToLibrary = { goToPage(1) },
                            onNavigateToSettings = { goToPage(2) },
                        )

                        1 -> LibraryScreen(
                            isBlurEnabled = settings.isBlurEnabled,
                            extraBottomPadding = navBarHeight,
                        )

                        else -> SettingsScreen(
                            settings = settings,
                            isBlurEnabled = settings.isBlurEnabled,
                            extraBottomPadding = navBarHeight,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppBottomNavigationBar(
    items: List<String>,
    icons: List<ImageVector>,
    selectedIndex: Int,
    backdrop: LayerBackdrop?,
    isFloatingNavbar: Boolean,
    blurActive: Boolean,
    onItemSelected: (Int) -> Unit,
) {
    if (LocalOs4Ui.current) {
        val glassItems = remember(items, icons) {
            List(items.size) { i ->
                GlassNavigationItem(
                    icon = icons[i],
                    label = items[i],
                )
            }
        }
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            GlassNavigationBar(
                items = glassItems,
                selectedIndex = selectedIndex,
                onSelect = onItemSelected,
                backdrop = backdrop,
                modifier = Modifier.width((items.size * 84).dp + 16.dp),
                style = GlassDefaults.style(isInDarkTheme()),
            )
        }
        return
    }

    if (isFloatingNavbar) {
        val floatingBarColor =
            if (blurActive) Color.Transparent else MiuixTheme.colorScheme.surfaceContainer
        val floatingBarShape = RoundedCornerShape(FloatingToolbarDefaults.CornerRadius)
        val isDark = isInDarkTheme()
        val floatingStroke = remember(isDark) {
            if (isDark) EdgeStrokes.MiddleDark else EdgeStrokes.MiddleLight
        }
        FloatingNavigationBar(
            modifier = if (blurActive && backdrop != null) {
                Modifier.textureBlur(
                    backdrop = backdrop,
                    shape = floatingBarShape,
                    blurRadius = 25f,
                    colors = BlurDefaults.blurColors(
                        blendColors = listOf(
                            BlendColorEntry(color = MiuixTheme.colorScheme.surfaceContainer.copy(0.4f)),
                        ),
                    ),
                ).edgeStroke(floatingBarShape, floatingStroke)
            } else {
                Modifier
            },
            color = floatingBarColor,
        ) {
            items.forEachIndexed { index, label ->
                FloatingNavigationBarItem(
                    selected = selectedIndex == index,
                    onClick = { onItemSelected(index) },
                    icon = icons[index],
                    label = label,
                    enabled = true,
                )
            }
        }
    } else {
        val barColor = if (blurActive) Color.Transparent else MiuixTheme.colorScheme.surface
        Box(
            modifier = Modifier
                .then(
                    if (blurActive && backdrop != null) {
                        Modifier.textureBlur(
                            backdrop = backdrop,
                            shape = RectangleShape,
                            blurRadius = 25f,
                            colors = BlurDefaults.blurColors(
                                blendColors = listOf(
                                    BlendColorEntry(color = MiuixTheme.colorScheme.surface.copy(0.5f)),
                                ),
                            ),
                        )
                    } else {
                        Modifier
                    },
                )
                .background(barColor)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            NavigationBar(color = barColor) {
                items.forEachIndexed { index, label ->
                    NavigationBarItem(
                        selected = selectedIndex == index,
                        onClick = { onItemSelected(index) },
                        icon = icons[index],
                        label = label,
                        enabled = true,
                    )
                }
            }
        }
    }
}
