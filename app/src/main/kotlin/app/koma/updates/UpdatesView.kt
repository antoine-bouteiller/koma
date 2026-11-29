package app.koma.updates

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import app.koma.AppContainer
import app.koma.R
import app.koma.data.MediaRef
import app.koma.ui.EmptyState
import app.koma.ui.TrackHeaderBackdrop
import coil3.ImageLoader
import coil3.compose.AsyncImage

private enum class UpdatesDisplay {
    Loading,
    Empty,
    Rows,
}

/** The chapters found on library titles, newest first. [onOpen] opens a title. */
@Composable
fun UpdatesView(
    container: AppContainer,
    contentPadding: PaddingValues,
    onOpen: (MediaRef) -> Unit,
) {
    val model = viewModel { UpdatesViewModel(container) }
    val rows = model.items.collectAsLazyPagingItems()
    val time by model.time.collectAsStateWithLifecycle()
    val state =
        when {
            rows.itemCount > 0 -> UpdatesDisplay.Rows
            rows.loadState.refresh is LoadState.NotLoading -> UpdatesDisplay.Empty
            else -> UpdatesDisplay.Loading
        }
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        state,
        transitionSpec = {
            fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
        },
        label = "updates",
    ) { shown ->
        when (shown) {
            UpdatesDisplay.Rows -> ChapterList(rows, time, container.images, contentPadding, onOpen)
            UpdatesDisplay.Empty ->
                EmptyState(
                    R.drawable.ic_notifications,
                    "No new chapters",
                    "New chapters of the titles you follow show up here.",
                    Modifier.padding(contentPadding).testTag("empty-updates"),
                )
            UpdatesDisplay.Loading -> Unit
        }
    }
}

@Composable
private fun ChapterList(
    rows: LazyPagingItems<UpdatesItem>,
    time: UpdatesTime,
    images: ImageLoader,
    contentPadding: PaddingValues,
    onOpen: (MediaRef) -> Unit,
) {
    val list = rememberLazyListState()
    TrackHeaderBackdrop(list)
    LazyColumn(
        state = list,
        contentPadding = contentPadding,
        modifier = Modifier.fillMaxSize().testTag("updates"),
    ) {
        time.lastUpdated?.let { item(key = "last-updated") { LastUpdated(it) } }
        items(rows.itemCount, key = rows.itemKey { it.id }) { index ->
            when (val item = rows[index]) {
                is UpdatesItem.Day -> DayHeader(item, time.label(item), Modifier.animateItem())
                is UpdatesItem.Chapter -> ChapterRow(item, images, onOpen, Modifier.animateItem())
                null -> Unit
            }
        }
    }
}

@Composable
private fun LastUpdated(ago: String) {
    Text(
        "Library last updated: $ago",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("updates-last-updated"),
    )
}

@Composable
private fun DayHeader(day: UpdatesItem.Day, label: String, modifier: Modifier) {
    Text(
        label,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            modifier
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                .semantics { heading() }
                .testTag("updates-${day.id}"),
    )
}

@Composable
private fun ChapterRow(
    chapter: UpdatesItem.Chapter,
    images: ImageLoader,
    onOpen: (MediaRef) -> Unit,
    modifier: Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { onOpen(chapter.ref) }
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag("update-${chapter.id}"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = chapter.cover,
            contentDescription = null,
            imageLoader = images,
            contentScale = ContentScale.Crop,
            modifier =
                Modifier.width(48.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                chapter.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                chapter.chapter,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
