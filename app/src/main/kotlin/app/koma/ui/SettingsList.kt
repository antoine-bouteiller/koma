package app.koma.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.koma.R

/** A titled part of a settings page. */
@Composable
fun SettingsSection(
    title: String,
    @DrawableRes icon: Int,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp).semantics {
                heading()
            },
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                Icon(
                    painterResource(icon),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        content()
    }
}

/** A row of a [SettingsGroup], shown while [visible]. */
class GroupRow(val visible: Boolean = true, val content: @Composable (Shape) -> Unit)

/**
 * Rows that belong together, as one segmented card: rounded on the group's outer edges, nearly
 * square where two rows meet. Each row draws itself in the shape it is handed. A row unfolds into
 * the group as it shows and folds away as it hides, its neighbors' corners following.
 */
@Composable
fun SettingsGroup(rows: List<GroupRow>) {
    val motion = MaterialTheme.motionScheme
    val count = rows.count { it.visible }
    Column {
        var position = 0
        for (row in rows) {
            val at = position
            if (row.visible) position++
            AnimatedVisibility(
                row.visible,
                enter =
                    expandVertically(motion.defaultSpatialSpec(), Alignment.Top) +
                        fadeIn(motion.defaultEffectsSpec()),
                exit =
                    shrinkVertically(motion.fastSpatialSpec(), Alignment.Top) +
                        fadeOut(motion.fastEffectsSpec()),
            ) {
                val shape = morphingShape(ConnectedShapes.Card.inColumn(at, count), pressed = false)
                Box(Modifier.padding(top = if (at > 0) 2.dp else 0.dp)) { row.content(shape) }
            }
        }
    }
}

/** The surface of a settings row, or of a card standing on its own. */
@Composable
fun SettingsCard(
    shape: Shape,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val border by
        animateColorAsState(
            if (selected) colors.primary else colors.outlineVariant.copy(alpha = 0.6f),
            MaterialTheme.motionScheme.defaultEffectsSpec(),
        )
    Surface(
        modifier.fillMaxWidth(),
        shape = shape,
        color = colors.surfaceContainer,
        border = BorderStroke(1.dp, border),
        content = content,
    )
}

/** A row of a [SettingsGroup]: an icon, a title over a subtitle, and a [trailing] control. */
@Composable
fun SettingsRow(
    title: String,
    @DrawableRes icon: Int,
    shape: Shape,
    tag: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    /** Replaces the icon's and the title's colors, as the error color marks a destructive row. */
    color: Color? = null,
    trailing: @Composable () -> Unit = { if (onClick != null) Chevron() },
) {
    val colors = MaterialTheme.colorScheme
    SettingsCard(
        shape,
        modifier =
            modifier
                .clip(shape)
                .then(
                    if (onClick != null)
                        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                    else Modifier
                )
                .testTag(tag),
    ) {
        Row(
            Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val alpha = if (enabled) 1f else 0.38f
            Icon(
                painterResource(icon),
                contentDescription = null,
                tint = (color ?: colors.primary).copy(alpha = alpha),
                modifier = Modifier.size(24.dp),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = (color ?: colors.onSurface).copy(alpha = alpha),
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("$tag-title"),
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                    )
                }
            }
            trailing()
        }
    }
}

/** A [SettingsRow] that toggles [checked] wherever it is tapped. */
@Composable
fun SettingsSwitchRow(
    title: String,
    @DrawableRes icon: Int,
    shape: Shape,
    tag: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    SettingsRow(
        title = title,
        icon = icon,
        shape = shape,
        tag = tag,
        subtitle = subtitle,
        enabled = enabled,
        modifier =
            Modifier.clip(shape)
                .toggleable(
                    checked,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onCheckedChange,
                ),
    ) {
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            thumbContent = {
                Icon(
                    painterResource(if (checked) R.drawable.ic_check else R.drawable.ic_close),
                    contentDescription = null,
                    modifier = Modifier.size(SwitchDefaults.IconSize),
                )
            },
        )
    }
}

/**
 * One choice among the rows of a group, led by a round mark that fills with a check while it is
 * [selected], as the card's edge turns to the primary color.
 */
@Composable
fun SettingsRadioRow(
    title: String,
    shape: Shape,
    tag: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    SettingsCard(
        shape,
        selected = selected,
        modifier =
            Modifier.clip(shape)
                .selectable(selected, role = Role.RadioButton, onClick = onSelect)
                .testTag(tag),
    ) {
        Row(
            Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Crossfade(selected, animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec()) {
                if (it) {
                    Box(
                        Modifier.size(28.dp).background(colors.primaryContainer, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_check),
                            contentDescription = null,
                            tint = colors.onPrimaryContainer,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                } else {
                    Box(Modifier.size(28.dp).border(1.5.dp, colors.outlineVariant, CircleShape))
                }
            }
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurface,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** The trailing mark of a row that opens something. */
@Composable
fun Chevron() {
    Icon(
        painterResource(R.drawable.ic_chevron_right),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(24.dp),
    )
}
