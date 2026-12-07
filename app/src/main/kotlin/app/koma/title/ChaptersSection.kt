package app.koma.title

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.koma.R
import app.koma.data.DownloadStatus
import app.koma.ui.GlassIconButton
import app.koma.ui.InlineLoading
import app.koma.ui.PillButton
import app.koma.ui.TitleFont

/** The title's chapters, from its bound source, or the source manga it could be bound to. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun LazyListScope.chapters(
    chapters: Chapters,
    model: TitleViewModel,
    onOpen: (ChapterRow) -> Unit,
) {
    section(key = "chapters-header") { ChaptersHeader(chapters, model) }
    when (chapters) {
        Chapters.Loading ->
            section(key = "chapters-loading") {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    InlineLoading("Loading chapters", Modifier.testTag("chapters-loading"))
                }
            }
        Chapters.Failed ->
            section(key = "chapters-failed") {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Note("The source did not answer.")
                    PillButton(
                        "Try Again",
                        onClick = model::loadChapters,
                        outlined = true,
                        modifier = Modifier.testTag("chapters-retry"),
                    )
                }
            }
        is Chapters.Picking -> {
            section(key = "chapters-picking") {
                Note(
                    chapters.note,
                    Modifier.padding(horizontal = 16.dp).testTag("chapters-note"),
                )
            }
            items(chapters.candidates, key = { "pick-${it.key}" }) { pick ->
                Line(
                    pick.title,
                    pick.source,
                    Modifier.clickable(role = Role.Button) { model.pick(pick.key) }
                        .testTag("pick-${pick.key}"),
                )
            }
            if (chapters.cancel) {
                section(key = "chapters-keep") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        PillButton(
                            "Keep Current",
                            onClick = model::keep,
                            outlined = true,
                            modifier = Modifier.testTag("chapters-keep"),
                        )
                    }
                }
            }
        }
        is Chapters.Bound -> {
            chapters.note?.let { note ->
                section(key = "chapters-empty") {
                    Note(note, Modifier.padding(horizontal = 16.dp).testTag("chapters-empty"))
                }
            }
            items(chapters.chapters, key = { "chapter-${it.key}" }) { chapter ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Line(
                        chapter.name,
                        listOfNotNull(
                                chapter.date,
                                chapter.page?.let { "Page ${it + 1}" },
                                chapter.scanlator?.ifEmpty { null },
                            )
                            .joinToString(" • "),
                        Modifier.weight(1f)
                            .clickable(role = Role.Button) { onOpen(chapter) }
                            .testTag("chapter-${chapter.key}"),
                        read = chapter.read,
                    )
                    if (chapters.binding != null) DownloadAction(chapter, model)
                }
            }
        }
    }
}

@Composable
private fun ChaptersHeader(chapters: Chapters, model: TitleViewModel) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("chapters-header"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val count = (chapters as? Chapters.Bound)?.chapters?.size
        Text(
            when (count) {
                null -> "Chapters"
                1 -> "1 chapter"
                else -> "$count chapters"
            },
            style =
                MaterialTheme.typography.titleLarge.copy(
                    fontFamily = TitleFont,
                    fontWeight = FontWeight.SemiBold,
                ),
            modifier = Modifier.weight(1f),
        )
        if ((chapters as? Chapters.Bound)?.changeable == true) {
            PillButton(
                "Change",
                onClick = model::change,
                outlined = true,
                modifier = Modifier.testTag("chapters-change"),
            )
        }
    }
}

private val BULK_DOWNLOADS: List<Triple<String, String, Int?>> =
    listOf(
        Triple("download-next-10", "Next 10", 10),
        Triple("download-next-25", "Next 25", 25),
        Triple("download-next-50", "Next 50", 50),
        Triple("download-all-unread", "All unread", null),
    )

/** The header's menu of unread batches to download. */
@Composable
internal fun BulkDownload(model: TitleViewModel, shape: CornerBasedShape) {
    var open by remember { mutableStateOf(false) }
    Box {
        GlassIconButton(
            R.drawable.ic_download,
            contentDescription = "Download chapters",
            onClick = { open = true },
            modifier = Modifier.testTag("chapters-download"),
            shape = shape,
        )
        DropdownMenu(open, onDismissRequest = { open = false }) {
            for ((tag, label, count) in BULK_DOWNLOADS) {
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        open = false
                        model.downloadUnread(count)
                    },
                    modifier = Modifier.testTag(tag),
                )
            }
        }
    }
}

/** The trailing control of a chapter row: its offline state, and what the user can do with it. */
@Composable
private fun DownloadAction(chapter: ChapterRow, model: TitleViewModel) {
    val tag = "download-${chapter.key}"
    when (chapter.download) {
        DownloadStatus.NotDownloaded ->
            DownloadButton("Download", R.drawable.ic_download_circle, tag) {
                model.download(chapter)
            }
        DownloadStatus.Waiting -> DownloadProgress(tag, active = false, fraction = null)
        DownloadStatus.Downloading ->
            DownloadProgress(tag, active = true, fraction = chapter.downloadFraction)
        DownloadStatus.Failed ->
            DownloadButton("Retry", R.drawable.ic_error, tag, MaterialTheme.colorScheme.error) {
                model.retryDownload(chapter)
            }
        DownloadStatus.Downloaded -> {
            var open by remember { mutableStateOf(false) }
            Box {
                DownloadButton("Downloaded", R.drawable.ic_check_circle_filled, tag) { open = true }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(
                        text = { Text("Delete") },
                        onClick = {
                            open = false
                            model.removeDownload(chapter)
                        },
                        modifier = Modifier.testTag("download-remove-${chapter.key}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun DownloadButton(
    label: String,
    @DrawableRes icon: Int,
    tag: String,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: () -> Unit,
) {
    IconButton(onClick, Modifier.testTag(tag)) {
        Icon(painterResource(icon), contentDescription = label, Modifier.size(26.dp), tint)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DownloadProgress(tag: String, active: Boolean, fraction: Float?) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val stroke = Stroke(with(LocalDensity.current) { 2.dp.toPx() }, cap = StrokeCap.Round)
    Box(
        Modifier.size(48.dp)
            .semantics { contentDescription = if (active) "Downloading" else "Waiting" }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        val ring = Modifier.size(26.dp).padding(1.dp)
        if (fraction == null) {
            CircularWavyProgressIndicator(
                modifier = ring,
                color = color,
                trackColor = Color.Transparent,
                stroke = stroke,
                trackStroke = stroke,
                amplitude = if (active) 0.6f else 0f,
                wavelength = 7.dp,
            )
        } else {
            val shown by animateFloatAsState(fraction, MaterialTheme.motionScheme.slowEffectsSpec())
            CircularWavyProgressIndicator(
                progress = { shown },
                modifier = ring,
                color = color,
                trackColor = Color.Transparent,
                stroke = stroke,
                trackStroke = stroke,
                amplitude = { 0.6f },
                wavelength = 7.dp,
            )
        }
        Icon(
            painterResource(R.drawable.ic_download_arrow),
            contentDescription = null,
            modifier = Modifier.size(26.dp),
            tint = color,
        )
    }
}

/** A chapter or a source manga: its name over a smaller detail, greyed out once [read]. */
@Composable
private fun Line(name: String, detail: String?, modifier: Modifier, read: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    // Material's disabled-content opacity.
    val alpha = if (read) 0.38f else 1f
    Column(
        modifier
            .semantics(mergeDescendants = true) { if (read) stateDescription = "Read" }
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Text(
            name,
            style = MaterialTheme.typography.bodyLarge,
            color = colors.onSurface.copy(alpha = alpha),
            maxLines = 2,
        )
        if (!detail.isNullOrEmpty()) {
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant.copy(alpha = alpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Asks before opening [chapter], an unread chapter past [next]. */
@Composable
fun SkipDialog(chapter: ChapterRow, next: ChapterRow, onRead: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Skip ahead?") },
        text = {
            Text(
                "${next.name} is the next chapter to read. Finishing ${chapter.name} marks " +
                    "every chapter before it read.",
                Modifier.testTag("skip-chapter"),
            )
        },
        dismissButton = {
            TextButton(onDismiss, Modifier.testTag("cancel-skip")) { Text("Cancel") }
        },
        confirmButton = {
            TextButton(onRead, Modifier.testTag("confirm-skip")) { Text("Read") }
        },
    )
}

/** The scanlators of the bound chapters, each checked while its chapters show. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanlatorSheet(
    scanlators: List<Scanlator>,
    onShow: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.padding(bottom = 16.dp).testTag("scanlators")) {
            Text(
                "Scanlators",
                style =
                    MaterialTheme.typography.titleLarge.copy(
                        fontFamily = TitleFont,
                        fontWeight = FontWeight.SemiBold,
                    ),
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
            )
            for (scanlator in scanlators) {
                Row(
                    Modifier.fillMaxWidth()
                        .toggleable(scanlator.shown, role = Role.Checkbox) {
                            onShow(scanlator.name, it)
                        }
                        .padding(horizontal = 12.dp)
                        .testTag("scanlator-${scanlator.name}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(scanlator.shown, onCheckedChange = null, Modifier.padding(12.dp))
                    Text(
                        scanlator.name,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun Note(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}
