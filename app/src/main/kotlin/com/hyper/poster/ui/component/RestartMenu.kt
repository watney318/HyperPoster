package com.hyper.poster.ui.component

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hyper.poster.R
import com.hyper.poster.system.ScopeRestarter
import com.hyper.poster.ui.util.LocalPageBackdrop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.DropdownEntry as MiuixDropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem as MiuixDropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.overlay.OverlayListPopup
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

fun launchScopeRestart(
    context: Context,
    scope: CoroutineScope,
    target: ScopeRestarter.Target,
    onCompleted: ((Boolean) -> Unit)? = null,
) {
    val appCtx = context.applicationContext
    scope.launch {
        val result = withContext(Dispatchers.IO) { ScopeRestarter.restart(target) }
        val msg = if (result.success) {
            appCtx.getString(R.string.restart_triggered, result.label)
        } else {
            appCtx.getString(R.string.restart_root_failed)
        }
        Toast.makeText(appCtx, msg, if (result.success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
        onCompleted?.invoke(result.success)
    }
}

@Composable
private fun restartEntries(): List<Pair<String, ScopeRestarter.Target>> = listOf(
    stringResource(R.string.restart_scope) to ScopeRestarter.Target.ALL_SCOPE,
    stringResource(R.string.restart_systemui) to ScopeRestarter.Target.SYSTEM_UI,
    stringResource(R.string.restart_wallpaper) to ScopeRestarter.Target.MI_WALLPAPER,
    stringResource(R.string.restart_aod) to ScopeRestarter.Target.MIUI_AOD,
)

@Composable
fun RestartMenuOs3(
    onRestarted: ((Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showMenu by remember { mutableStateOf(false) }
    val entries = restartEntries()
    val refreshIcon = remember { MiuixIcons.Symbol.Refresh.toImageVector() }

    Box {
        IconButton(onClick = { showMenu = true }, holdDownState = showMenu) {
            Icon(
                imageVector = refreshIcon,
                contentDescription = stringResource(R.string.restart_menu),
                tint = MiuixTheme.colorScheme.onBackground,
            )
        }
        OverlayListPopup(
            show = showMenu,
            popupPositionProvider = MenuPopupDefaults.MenuPositionProvider,
            alignment = PopupPositionProvider.Align.TopEnd,
            onDismissRequest = { showMenu = false },
        ) {
            ListPopupColumn {
                entries.forEachIndexed { index, (label, target) ->
                    DropdownItem(
                        text = label,
                        optionSize = entries.size,
                        index = index,
                        onSelectedIndexChange = {
                            showMenu = false
                            launchScopeRestart(context, scope, target, onRestarted)
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun RestartMenuGlassTrigger(
    anchor: GlassPopupAnchor,
    onOpen: () -> Unit,
) {
    val refreshIcon = remember { MiuixIcons.Symbol.Refresh.toImageVector() }
    GlassIconButton(
        onClick = onOpen,
        modifier = Modifier.glassPopupAnchor(anchor, cornerRadius = 22.dp),
    ) {
        Icon(
            imageVector = refreshIcon,
            contentDescription = stringResource(R.string.restart_menu),
            tint = MiuixTheme.colorScheme.onBackground,
            modifier = Modifier
                .size(24.dp)
                .glassPopupAnchorContent(anchor),
        )
    }
}

@Composable
fun BoxScope.RestartMenuGlassPopup(
    show: Boolean,
    anchor: GlassPopupAnchor,
    onDismiss: () -> Unit,
    onRestarted: ((Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries = restartEntries()
    val refreshIcon = remember { MiuixIcons.Symbol.Refresh.toImageVector() }

    GlassIconDropdownMenu(
        show = show,
        onDismissRequest = onDismiss,
        anchor = anchor,
        anchorContent = {
            Icon(
                imageVector = refreshIcon,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onBackground,
            )
        },
        backdrop = LocalPageBackdrop.current,
        entries = listOf(
            MiuixDropdownEntry(
                entries.map { (label, target) ->
                    MiuixDropdownItem(
                        text = label,
                        onClick = {
                            onDismiss()
                            launchScopeRestart(context, scope, target, onRestarted)
                        },
                    )
                },
            ),
        ),
    )
}
