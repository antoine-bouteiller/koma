package app.koma.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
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
internal fun DownloadsView(container: AppContainer) {
    val model = viewModel { DownloadsViewModel(container.downloads, container.work) }
    val page by model.page.collectAsStateWithLifecycle()
    page?.let { Downloads(it, model) }
}

@Composable
private fun Downloads(page: DownloadsPage, model: DownloadsViewModel) {
    var count by rememberSaveable { mutableStateOf(page.nextCount) }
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
                    SettingsCard(shape) {
                        Column(Modifier.padding(16.dp)) {
                            OutlinedTextField(
                                count,
                                onValueChange = {
                                    count = it
                                    model.setNextCount(it)
                                },
                                modifier = Modifier.fillMaxWidth().testTag("downloads-next-count"),
                                label = { Text("Auto download next chapters on read") },
                                placeholder = { Text("Off") },
                                isError = page.nextCountError != null,
                                singleLine = true,
                                keyboardOptions =
                                    KeyboardOptions(keyboardType = KeyboardType.Number),
                            )
                            page.nextCountError?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier =
                                        Modifier.padding(top = 4.dp)
                                            .testTag("downloads-next-count-error"),
                                )
                            }
                        }
                    }
                },
            )
        )
    }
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
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                } else {
                                    LinearProgressIndicator(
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
    if (page.downloaded.isNotEmpty()) {
        SettingsSection("Downloaded", R.drawable.ic_check) {
            Column(Modifier.testTag("downloads-downloaded")) {
                SettingsGroup(
                    page.downloaded.map { download ->
                        GroupRow { shape ->
                            QueueRow(download, shape) {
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
    if (page.empty) {
        Text(
            "No downloads yet.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp).testTag("downloads-empty"),
        )
    }
}

@Composable
private fun QueueRow(
    download: QueuedDownload,
    shape: Shape,
    actions: @Composable () -> Unit,
) {
    SettingsRow(
        title = download.chapter,
        icon = R.drawable.ic_download,
        shape = shape,
        tag = download.tag,
        subtitle = download.title,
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
