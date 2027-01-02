package com.aritrashield.app.ui.components

import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeChild

/*
 * The glass look: soft colour behind everything, translucent sheets with a bright top edge on it,
 * and real backdrop blur where content scrolls underneath (the tab bar, dialogs). Blur needs
 * Android 12; older versions get the same shapes with a denser tint.
 */

private val isDark: Boolean
    @Composable get() = MaterialTheme.colorScheme.background.luminance() < 0.5f

/** Large soft pools of colour, which the translucent surfaces pick up. Drawn once, never animated. */
@Composable
fun AmbientBackground(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val strength = if (isDark) 0.34f else 0.26f
    Box(
        modifier
            .fillMaxSize()
            .background(scheme.background)
            .drawBehind {
                fun pool(color: Color, x: Float, y: Float, radius: Float) {
                    val center = Offset(size.width * x, size.height * y)
                    val r = size.width * radius
                    drawCircle(
                        Brush.radialGradient(listOf(color.copy(alpha = strength), Color.Transparent), center, r),
                        r,
                        center
                    )
                }
                pool(scheme.primary, 0.05f, 0.08f, 0.95f)
                pool(scheme.tertiary, 1.0f, 0.38f, 0.90f)
                pool(scheme.secondary, 0.15f, 0.90f, 1.05f)
            }
    )
}

@Composable
private fun glassBorder(): BorderStroke {
    val shine = if (isDark) Color.White else Color(0xFF7A8AA8)
    return BorderStroke(
        0.8.dp,
        Brush.verticalGradient(listOf(shine.copy(alpha = 0.28f), shine.copy(alpha = 0.06f)))
    )
}

/** A [Card] made of glass; takes the same arguments, with its colour thinned. */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.large,
    colors: CardColors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier,
        shape = shape,
        colors = colors.copy(containerColor = colors.containerColor.copy(alpha = if (isDark) 0.52f else 0.62f)),
        border = glassBorder(),
        content = content
    )
}

/** Frosts whatever the `haze(state)` source draws behind this element. */
@Composable
fun Modifier.frosted(state: HazeState): Modifier {
    val surface = MaterialTheme.colorScheme.surface
    return hazeChild(
        state = state,
        style = HazeStyle(
            backgroundColor = MaterialTheme.colorScheme.background,
            tint = HazeTint(surface.copy(alpha = if (isDark) 0.55f else 0.65f)),
            blurRadius = 28.dp,
            noiseFactor = 0.05f
        )
    )
}

/** An [AlertDialog] that blurs the screen behind it. */
@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null
) {
    val blurs = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            val view = LocalView.current
            SideEffect {
                val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    window.attributes = window.attributes.apply { blurBehindRadius = 60 }
                }
            }
            confirmButton()
        },
        dismissButton = dismissButton,
        title = title,
        text = text,
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = if (blurs) 0.78f else 0.97f),
        tonalElevation = 0.dp
    )
}
