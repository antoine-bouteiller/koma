package app.koma.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/**
 * A see-through glass circle around an icon, its corners rounding down while pressed. Given another
 * [shape] than the pill, it is a segment of a [GlassSplitButton].
 */
@Composable
fun GlassIconButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: CornerBasedShape = PillShape,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    // A segment's 48dp touch target would otherwise overlap its neighbor's across the 2dp split.
    val width = if (shape == PillShape) 40.dp else 48.dp
    Box(
        modifier
            .minimumInteractiveComponentSize()
            .size(width, 40.dp)
            .clip(morphingShape(shape, pressed))
            .background(colors.surfaceVariant.copy(alpha = if (dark) 0.35f else 0.6f))
            .clickable(
                source,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = contentDescription,
            tint = colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
            modifier = Modifier.size(24.dp),
        )
    }
}

/**
 * Glass icon buttons joined into one pill, split between their own actions. Each of [segments]
 * draws a [GlassIconButton] in the shape it is given.
 */
@Composable
fun GlassSplitButton(segments: List<@Composable (shape: CornerBasedShape) -> Unit>) {
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        segments.forEachIndexed { index, segment ->
            segment(ConnectedShapes.Pill.inRow(index, segments.size))
        }
    }
}
