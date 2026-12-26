package com.hyper.poster.ui.screen

import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hyper.poster.R
import com.hyper.poster.library.PosterLibraryItem
import com.hyper.poster.library.PosterLibraryRepository
import com.hyper.poster.ui.util.AppCard
import com.hyper.poster.ui.util.AppDialog
import com.hyper.poster.ui.util.AppDialogButton
import com.hyper.poster.ui.util.AppDialogButtonRole
import com.hyper.poster.ui.util.FoldUnder
import com.hyper.poster.ui.util.LocalOs4Ui
import com.hyper.poster.ui.util.PageScaffold
import com.hyper.poster.ui.util.firstCard
import com.hyper.poster.ui.util.nextCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun LibraryScreen(
    isBlurEnabled: Boolean,
    extraBottomPadding: Dp,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val libraryItems by PosterLibraryRepository.items.collectAsState()
    val activePosterId by PosterLibraryRepository.activeId.collectAsState()
    val syncingBuiltins by PosterLibraryRepository.syncingBuiltins.collectAsState()

    var importing by remember { mutableStateOf(false) }
    var selectedSeries by remember { mutableStateOf("全部") }
    var pendingDelete by remember { mutableStateOf<PosterLibraryItem?>(null) }

    val addIcon = remember { MiuixIcons.Symbol.Add.toImageVector() }
    val refreshIcon = remember { MiuixIcons.Symbol.Refresh.toImageVector() }

    LaunchedEffect(Unit) {
        PosterLibraryRepository.syncBuiltins(context, force = false)
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                PosterLibraryRepository.importAllFromUri(context, uri, activateImmediately = true)
            }
            importing = false
            result.onSuccess { items ->
                val msg = if (items.size > 1) {
                    "已自动拆分导入 ${items.size} 款壁纸，并切换至 ${items.first().name}"
                } else {
                    "已导入并切换至 ${items.first().name}"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(context, "导入失败：${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    val seriesTabs = remember(libraryItems) {
        val baseOrder = listOf(
            "全部",
            PosterLibraryRepository.SERIES_IMPORTED,
            PosterLibraryRepository.SERIES_IOS_27,
            PosterLibraryRepository.SERIES_IOS_26,
            PosterLibraryRepository.SERIES_IOS_18,
            PosterLibraryRepository.SERIES_IOS_17,
            PosterLibraryRepository.SERIES_IOS_16,
            PosterLibraryRepository.SERIES_IOS_15,
            PosterLibraryRepository.SERIES_IOS_PRIDE,
            PosterLibraryRepository.SERIES_IPHONE_17_PRO,
            PosterLibraryRepository.SERIES_IPHONE_16_PRO,
            PosterLibraryRepository.SERIES_DIAGNOSTIC,
        )
        baseOrder.filter { tab ->
            tab == "全部" || libraryItems.any { it.series == tab }
        }
    }

    LaunchedEffect(seriesTabs) {
        if (selectedSeries !in seriesTabs) {
            selectedSeries = "全部"
        }
    }

    val filteredGroups = remember(libraryItems, selectedSeries) {
        val itemsToShow = if (selectedSeries == "全部") {
            libraryItems
        } else {
            libraryItems.filter { it.series == selectedSeries }
        }
        val groupOrder = listOf(
            PosterLibraryRepository.SERIES_IMPORTED,
            PosterLibraryRepository.SERIES_IOS_27,
            PosterLibraryRepository.SERIES_IOS_26,
            PosterLibraryRepository.SERIES_IOS_18,
            PosterLibraryRepository.SERIES_IOS_17,
            PosterLibraryRepository.SERIES_IOS_16,
            PosterLibraryRepository.SERIES_IOS_15,
            PosterLibraryRepository.SERIES_IOS_PRIDE,
            PosterLibraryRepository.SERIES_IPHONE_17_PRO,
            PosterLibraryRepository.SERIES_IPHONE_16_PRO,
            PosterLibraryRepository.SERIES_DIAGNOSTIC,
        )
        itemsToShow.groupBy { it.series }
            .entries
            .sortedBy { (series, _) ->
                val idx = groupOrder.indexOf(series)
                if (idx >= 0) idx else Int.MAX_VALUE
            }
    }

    PageScaffold(
        title = stringResource(R.string.library_title),
        isBlurEnabled = isBlurEnabled,
        extraBottomPadding = extraBottomPadding,
        actions = {
            val onImport = {
                if (!importing) {
                    importLauncher.launch(arrayOf("*/*"))
                }
            }
            val onRebuild = {
                if (!syncingBuiltins) {
                    PosterLibraryRepository.syncBuiltins(context, force = true)
                    Toast.makeText(
                        context,
                        context.getString(R.string.library_syncing_toast),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            if (LocalOs4Ui.current) {
                GlassIconButton(onClick = onImport) {
                    Icon(
                        imageVector = addIcon,
                        contentDescription = stringResource(R.string.library_import),
                        tint = MiuixTheme.colorScheme.onBackground,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(6.dp))
                GlassIconButton(onClick = onRebuild) {
                    Icon(
                        imageVector = refreshIcon,
                        contentDescription = stringResource(R.string.library_rebuild),
                        tint = MiuixTheme.colorScheme.onBackground,
                        modifier = Modifier.size(22.dp),
                    )
                }
            } else {
                IconButton(onClick = onImport) {
                    Icon(
                        imageVector = addIcon,
                        contentDescription = stringResource(R.string.library_import),
                        tint = MiuixTheme.colorScheme.onBackground,
                    )
                }
                IconButton(onClick = onRebuild) {
                    Icon(
                        imageVector = refreshIcon,
                        contentDescription = stringResource(R.string.library_rebuild),
                        tint = MiuixTheme.colorScheme.onBackground,
                    )
                }
            }
        },
        dialogs = {
            val target = pendingDelete
            AppDialog(
                show = target != null,
                title = stringResource(R.string.library_delete_title),
                summary = target?.let { stringResource(R.string.library_delete_confirm, it.name) },
                onDismissRequest = { pendingDelete = null },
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
                        text = stringResource(R.string.action_delete),
                        role = AppDialogButtonRole.Destructive,
                        onClick = {
                            target?.let { PosterLibraryRepository.deletePoster(it.id) }
                            pendingDelete = null
                        },
                    )
                }
            }
        },
    ) {
        // Transient status banner when importing or rebuilding builtins
        item(key = "library_status_banner") {
            FoldUnder(visible = importing || syncingBuiltins) {
                AppCard(modifier = Modifier.firstCard()) {
                    MiuixText(
                        text = if (importing) {
                            "正在解析并导入本地 .tendies 壁纸包…"
                        } else {
                            "正在同步内置官方 iOS 15–27 与 iPhone 16–17 Pro 壁纸资源…"
                        },
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }

        // Series filter strip
        item(key = "series_tabs") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                items(seriesTabs, key = { it }) { tab ->
                    val active = tab == selectedSeries
                    val count = if (tab == "全部") libraryItems.size else libraryItems.count { it.series == tab }
                    val bg = if (active) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.surfaceContainer
                    }
                    val fg = if (active) {
                        MiuixTheme.colorScheme.onPrimary
                    } else {
                        MiuixTheme.colorScheme.onSurface
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(bg)
                            .clickable { selectedSeries = tab }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        MiuixText(
                            text = if (tab == "全部") "$tab ($count)" else tab,
                            color = fg,
                            fontSize = 13.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        )
                    }
                }
            }
        }

        // Grouped 2-column visual poster gallery
        filteredGroups.forEach { (series, itemsInSeries) ->
            item(key = "group_$series") {
                SmallTitle(text = "$series（${itemsInSeries.size}）")
                AppCard(modifier = Modifier.nextCard()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        itemsInSeries.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                pair.forEach { item ->
                                    PosterGalleryTile(
                                        item = item,
                                        selected = item.id == activePosterId,
                                        onSelect = {
                                            PosterLibraryRepository.selectPoster(item.id)
                                            Toast.makeText(
                                                context,
                                                context.getString(R.string.library_switched, item.name),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        },
                                        onDelete = if (!item.isBuiltIn) {
                                            { pendingDelete = item }
                                        } else {
                                            null
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                if (pair.size == 1) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private object PosterThumbnailCache {
    private val cache = object : LruCache<String, ImageBitmap>(48) {}

    fun get(path: String): ImageBitmap? = synchronized(cache) { cache.get(path) }

    fun put(path: String, bitmap: ImageBitmap) {
        synchronized(cache) { cache.put(path, bitmap) }
    }
}

@Composable
private fun PosterGalleryTile(
    item: PosterLibraryItem,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val path = item.thumbnailPath
    val thumbBitmap by produceState<ImageBitmap?>(
        initialValue = path?.let(PosterThumbnailCache::get),
        key1 = path,
    ) {
        if (path == null) {
            value = null
            return@produceState
        }
        val cached = PosterThumbnailCache.get(path)
        if (cached != null) {
            value = cached
            return@produceState
        }
        val decoded = withContext(Dispatchers.IO) {
            runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()
        }
        if (decoded != null) {
            PosterThumbnailCache.put(path, decoded)
            value = decoded
        }
    }
    val deleteIcon = remember { MiuixIcons.Symbol.Delete.toImageVector() }
    val tileShape = RoundedCornerShape(16.dp)
    val borderColor = if (selected) {
        MiuixTheme.colorScheme.primary
    } else {
        MiuixTheme.colorScheme.outline.copy(alpha = 0.2f)
    }

    Box(
        modifier = modifier
            .aspectRatio(0.58f)
            .clip(tileShape)
            .border(
                width = if (selected) 2.5.dp else 0.75.dp,
                color = borderColor,
                shape = tileShape,
            )
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF1D2947), Color(0xFF3A1D56), Color(0xFF0E1320)),
                ),
            )
            .clickable(onClick = onSelect),
    ) {
        val bmp = thumbBitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            MiuixText(
                text = "HP",
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        // Bottom readable scrim
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.Transparent,
                            Color.Black.copy(alpha = 0.55f),
                            Color.Black.copy(alpha = 0.85f),
                        ),
                    ),
                )
                .padding(horizontal = 10.dp, vertical = 10.dp),
        ) {
            Column {
                MiuixText(
                    text = item.name.substringAfter(" · ", item.name),
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                val compactTag = buildList {
                    if (item.hasDualLayerDepth) add("景深")
                    if (item.appearanceAware) add("6态")
                    else if (item.hasThreeState) add("3态")
                    if (item.nativeScene != null) add("原生")
                }.joinToString(" · ").ifEmpty { item.subtitle }
                MiuixText(
                    text = compactTag,
                    color = Color.White.copy(alpha = 0.78f),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Active badge top-right
        if (selected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MiuixTheme.colorScheme.primary)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                MiuixText(
                    text = "当前",
                    color = MiuixTheme.colorScheme.onPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        // Delete action top-left for imported items
        if (onDelete != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = deleteIcon,
                    contentDescription = stringResource(R.string.action_delete),
                    tint = Color.White,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}
