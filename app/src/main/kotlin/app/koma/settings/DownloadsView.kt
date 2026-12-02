package app.koma.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.koma.AppContainer
import app.koma.R
import app.koma.ui.GroupRow
import app.koma.ui.SettingsCard
import app.koma.ui.SettingsGroup
import app.koma.ui.SettingsRow
import app.koma.ui.SettingsSection
import app.koma.ui.SettingsSwitchRow

/** The download queue, and what Koma downloads or deletes on its own. */
@Composable
internal fun DownloadsView(container: AppContainer, openDownloaded: () -> Unit) {
    val model = viewModel { DownloadsViewModel(container.downloads, container.work) }
    val page by model.page.collectAsStateWithLifecycle()
    page?.let { Downloads(it, model, openDownloaded) }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Downloads(page: DownloadsPage, model: DownloadsViewModel, openDownloaded: () -> Unit) {
    SettingsSection("Automatic downloads", R.drawable.ic_download) {
        SettingsGroup(
            listOf(
                GroupRow { shape ->
                    SettingsSwitchRow(
                        title = "Auto delete download on read",
                        icon = R.drawable.ic_done_all,
                        shape = shape,
                        tag = "downloads-auto-delete",
                        checked = page.settings.autoDeleteOnRead,
                        onCheckedChange = model::setAutoDeleteOnRead,
                        subtitle = "Removes a chapter's copy once you finish it",
                    )
                },
                GroupRow { shape ->
                    SettingsSwitchRow(
                        title = "Auto download new chapters",
                        icon = R.drawable.ic_refresh,
                        shape = shape,
                        tag = "downloads-auto-new",
                        checked = page.settings.autoDownloadNew,
                        onCheckedChange = model::setAutoDownloadNew,
                        subtitle = "Queues the new chapters a library update finds",
                    )
                },
                GroupRow { shape ->
                    NextCountSelector(shape, page.settings.autoDownloadNext, model::setNextCount)
                },
            )
        )
    }
    SettingsGroup(
        listOf(
            GroupRow { shape ->
                SettingsRow(
                    title = "Downloaded chapters",
                    icon = R.drawable.ic_check,
                    shape = shape,
                    tag = "downloads-completed",
                    onClick = openDownloaded,
                )
            }
        )
    )
    page.active?.let { active ->
        SettingsSection("Downloading", R.drawable.ic_download) {
            SettingsGroup(
                listOf(
                    GroupRow { shape ->
                        SettingsRow(
                            title = active.download.chapter,
                            icon = R.drawable.ic_download,
                            shape = shape,
                            tag = "downloads-active",
                            subtitle = active.download.title,
                            trailing = {
                                TextButton(
                                    onClick = { active.attempt?.let(model::cancel) },
                                    enabled = active.attempt != null,
                                    modifier = Modifier.testTag("downloads-active-cancel"),
                                ) {
                                    Text("Cancel")
                                }
                            },
                        )
                    },
                    GroupRow { shape ->
                        SettingsCard(shape) {
                            Column(
                                Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    active.progress,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.testTag("downloads-active-progress"),
                                )
                                if (active.fraction == null) {
                                    LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                                } else {
                                    LinearWavyProgressIndicator(
                                        { active.fraction },
                                        Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    },
                )
            )
        }
    }
    if (page.waiting.isNotEmpty()) {
        SettingsSection("Waiting", R.drawable.ic_pause) {
            Column(Modifier.testTag("downloads-waiting")) {
                SettingsGroup(
                    page.waiting.map { waiting ->
                        val download = waiting.download
                        GroupRow { shape ->
                            QueueRow(download, shape) {
                                if (waiting.canMoveUp) {
                                    RowAction(
                                        "Move up",
                                        R.drawable.ic_expand_more,
                                        "${download.tag}-up",
                                        up = true,
                                    ) {
                                        model.moveUp(download.key)
                                    }
                                }
                                if (waiting.canMoveDown) {
                                    RowAction(
                                        "Move down",
                                        R.drawable.ic_expand_more,
                                        "${download.tag}-down",
                                    ) {
                                        model.moveDown(download.key)
                                    }
                                }
                                RowAction("Remove", R.drawable.ic_close, "${download.tag}-remove") {
                                    model.remove(download.key)
                                }
                            }
                        }
                    }
                )
            }
        }
    }
    if (page.failed.isNotEmpty()) {
        SettingsSection("Failed", R.drawable.ic_error) {
            Column(Modifier.testTag("downloads-failed")) {
                SettingsGroup(
                    page.failed.map { download ->
                        GroupRow { shape ->
                            QueueRow(download, shape) {
                                RowAction("Retry", R.drawable.ic_refresh, "${download.tag}-retry") {
                                    model.retry(download.key)
                                }
                                RowAction("Remove", R.drawable.ic_close, "${download.tag}-remove") {
                                    model.remove(download.key)
                                }
                            }
                        }
                    }
                )
            }
        }
    }
    if (page.empty) DownloadListNote("Download queue is empty.", "downloads-empty")
}

@Composable
internal fun DownloadedChaptersView(container: AppContainer) {
    val model = viewModel { DownloadsViewModel(container.downloads, container.work) }
    val downloaded by model.downloaded.collectAsStateWithLifecycle()
    val titles = downloaded ?: return
    for (title in titles) {
        val key = title.chapters.first().key
        Column(Modifier.testTag("downloaded-title-${key.source}-${key.mangaUrl}")) {
            SettingsSection(title.title, R.drawable.ic_book) {
                SettingsGroup(
                    title.chapters.map { download ->
                        GroupRow { shape ->
                            QueueRow(download, shape, showTitle = false) {
                                RowAction("Remove", R.drawable.ic_close, "${download.tag}-remove") {
                                    model.remove(download.key)
                                }
                            }
                        }
                    }
                )
            }
        }
    }
    if (titles.isEmpty()) DownloadListNote("No chapters downloaded.", "downloaded-empty")
}

@Composable
private fun DownloadListNote(message: String, tag: String) {
    Text(
        message,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp).testTag(tag),
    )
}

private val READ_AHEAD_COUNTS = listOf(null, 10, 25, 50)

private fun countLabel(count: Int?): String =
    when (count) {
        null -> "Off"
        1 -> "1 chapter"
        else -> "$count chapters"
    }

@Composable
private fun NextCountSelector(shape: Shape, current: Int?, onSelect: (Int?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        SettingsRow(
            title = "Auto download next chapters on read",
            icon = R.drawable.ic_download,
            shape = shape,
            tag = "downloads-next-count",
            subtitle = countLabel(current),
            onClick = { open = true },
            trailing = {
                Icon(painterResource(R.drawable.ic_expand_more), contentDescription = null)
            },
        )
        DropdownMenu(open, onDismissRequest = { open = false }) {
            for (count in READ_AHEAD_COUNTS) {
                DropdownMenuItem(
                    text = { Text(countLabel(count)) },
                    onClick = {
                        open = false
                        onSelect(count)
                    },
                    modifier =
                        Modifier.semantics { selected = count == current }
                            .testTag("downloads-next-${count ?: "off"}"),
                    trailingIcon = {
                        if (count == current)
                            Icon(painterResource(R.drawable.ic_check), contentDescription = null)
                    },
                )
            }
        }
    }
}

@Composable
private fun QueueRow(
    download: QueuedDownload,
    shape: Shape,
    showTitle: Boolean = true,
    actions: @Composable () -> Unit,
) {
    SettingsRow(
        title = download.chapter,
        icon = R.drawable.ic_download,
        shape = shape,
        tag = download.tag,
        subtitle = download.title.takeIf { showTitle },
        trailing = { Row { actions() } },
    )
}

@Composable
private fun RowAction(
    label: String,
    @DrawableRes icon: Int,
    tag: String,
    up: Boolean = false,
    onClick: () -> Unit,
) {
    IconButton(onClick, Modifier.semantics { contentDescription = label }.testTag(tag)) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = if (up) Modifier.rotate(180f) else Modifier,
        )
    }
}
