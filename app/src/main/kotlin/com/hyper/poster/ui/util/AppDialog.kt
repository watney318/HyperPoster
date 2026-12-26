package com.hyper.poster.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassDialogDefaults
import top.yukonga.miuix.kmp.material.GlassEdgeStrokes
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
fun AppDialog(
    show: Boolean,
    title: String? = null,
    summary: String? = null,
    modifier: Modifier = Modifier,
    onDismissRequest: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    if (LocalOs4Ui.current) {
        GlassDialog(
            onDismissRequest = { onDismissRequest?.invoke() },
            show = show,
            backdrop = LocalPageBackdrop.current,
            modifier = modifier,
            title = title,
            summary = summary,
            material = GlassDialogDefaults.material(),
            stroke = GlassEdgeStrokes.forTheme(
                isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f,
                light = GlassEdgeStrokes.MiddleLight,
                dark = GlassEdgeStrokes.MiddleDark,
            ),
            content = content,
        )
    } else {
        WindowDialog(
            show = show,
            modifier = modifier,
            title = title,
            summary = summary,
            onDismissRequest = onDismissRequest,
            content = content,
        )
    }
}

enum class AppDialogButtonRole { Normal, Primary, Destructive }

@Composable
fun AppDialogButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    role: AppDialogButtonRole = AppDialogButtonRole.Normal,
) {
    if (LocalOs4Ui.current) {
        GlassDialogButton(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            role = when (role) {
                AppDialogButtonRole.Normal -> GlassDialogButtonRole.Normal
                AppDialogButtonRole.Primary -> GlassDialogButtonRole.Primary
                AppDialogButtonRole.Destructive -> GlassDialogButtonRole.Destructive
            },
        ) {
            Text(text = text, style = MiuixTheme.textStyles.button)
        }
    } else {
        TextButton(
            modifier = modifier,
            text = text,
            onClick = onClick,
            enabled = enabled,
            colors = when (role) {
                AppDialogButtonRole.Normal -> ButtonDefaults.textButtonColors()
                AppDialogButtonRole.Primary -> ButtonDefaults.textButtonColorsPrimary()
                AppDialogButtonRole.Destructive ->
                    ButtonDefaults.textButtonColors(textColor = MiuixTheme.colorScheme.error)
            },
        )
    }
}
