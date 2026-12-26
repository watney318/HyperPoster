package com.hyper.poster.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme

val LocalOs4Ui = staticCompositionLocalOf { false }

val LocalPageBackdrop = staticCompositionLocalOf<Backdrop?> { null }

val LocalCardGlass = staticCompositionLocalOf { true }

private class SurfaceBackdrop(private val color: Color) : Backdrop {
    override val isCoordinatesDependent: Boolean = false

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
        downscaleFactor: Float,
    ) {
        drawRect(color)
    }
}

@Composable
fun rememberSurfaceBackdrop(): Backdrop {
    val surface = MiuixTheme.colorScheme.surface
    return remember(surface) { SurfaceBackdrop(surface) }
}
