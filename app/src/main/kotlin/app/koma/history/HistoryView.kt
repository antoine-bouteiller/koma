package app.koma.history

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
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
import app.koma.ui.EmptyState
import app.koma.ui.LoadingState
import app.koma.ui.TrackHeaderBackdrop
import app.koma.ui.formatDay
import app.koma.ui.formatTime
import coil3.ImageLoader
import coil3.compose.AsyncImage
import java.time.ZoneId
import java.util.Locale

private enum class HistoryContent {
    Rows,
    Failed,
    Loading,
    Empty,
}

/** The chapters read, newest first. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HistoryView(container: AppContainer, contentPadding: PaddingValues) {
    val model = viewModel { HistoryViewModel(container) }
    val rows = model.history.collectAsLazyPagingItems()
    val time by model.time.collectAsStateWithLifecycle()
    val load = rows.loadState
    val shown =
        when {
            rows.itemCount > 0 -> HistoryContent.Rows
            load.refresh is LoadState.Error || load.append is LoadState.Error ->
                HistoryContent.Failed
            load.refresh is LoadState.Loading || load.append is LoadState.Loading ->
                HistoryContent.Loading
            else -> HistoryContent.Empty
        }
    val pull = rememberPullToRefreshState()
    val refreshing = shown == HistoryContent.Rows && load.mediator?.refresh is LoadState.Loading
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = rows::refresh,
        state = pull,
        indicator = {
            PullToRefreshDefaults.LoadingIndicator(
                state = pull,
                isRefreshing = refreshing,
                modifier =
                    Modifier.align(Alignment.TopCenter)
                        .padding(top = contentPadding.calculateTopPadding()),
            )
        },
    ) {
        val motion = MaterialTheme.motionScheme
        AnimatedContent(
            shown,
            transitionSpec = {
                fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
            },
            label = "history",
        ) { content ->
            when (content) {
                HistoryContent.Rows -> ReadList(rows, time, container.images, contentPadding)
                HistoryContent.Failed ->
                    EmptyState(
                        R.drawable.ic_error,
                        "Can’t Load Your History",
                        "${model.backend} did not answer.",
                        Modifier.padding(contentPadding),
                    ) {
                        Button(
                            onClick = rows::retry,
                            modifier = Modifier.testTag("history-retry"),
                        ) {
                            Text("Try Again")
                        }
                    }
                HistoryContent.Loading ->
                    LoadingState(
                        "Loading your history…",
                        Modifier.padding(contentPadding).testTag("history-loading"),
                    )
                HistoryContent.Empty ->
                    LazyColumn(Modifier.fillMaxSize()) {
                        item {
                            EmptyState(
                                R.drawable.ic_history,
                                "Nothing read yet",
                                "The chapters you read show up here.",
                                Modifier.fillParentMaxSize()
                                    .padding(contentPadding)
                                    .testTag("empty-history"),
                            )
                        }
                    }
            }
        }
    }
}

@Composable
private fun ReadList(
    rows: LazyPagingItems<HistoryItem>,
    time: HistoryTime,
    images: ImageLoader,
    contentPadding: PaddingValues,
) {
    val list = rememberLazyListState()
    val locale = LocalLocale.current.platformLocale
    TrackHeaderBackdrop(list)
    LazyColumn(
        state = list,
        contentPadding = contentPadding,
        modifier = Modifier.fillMaxSize().testTag("history"),
    ) {
        items(
            rows.itemCount,
            key =
                rows.itemKey {
                    when (it) {
                        is HistoryItem.Day -> "day-${it.date}"
                        is HistoryItem.Chapters -> "read-${it.read.id}"
                    }
                },
        ) { index ->
            when (val item = rows[index]) {
                is HistoryItem.Day -> DayHeader(item, time, locale, Modifier.animateItem())
                is HistoryItem.Chapters ->
                    ReadRow(item, time.zone, locale, images, Modifier.animateItem())
                null -> Unit
            }
        }
        item(key = "footer") { Footer(rows.loadState.append, rows::retry) }
    }
}

@Composable
private fun DayHeader(day: HistoryItem.Day, time: HistoryTime, locale: Locale, modifier: Modifier) {
    Text(
        formatDay(day.at, time.now, time.zone, locale),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            modifier
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                .semantics { heading() }
                .testTag("history-day-day-${day.date}"),
    )
}

@Composable
private fun ReadRow(
    item: HistoryItem.Chapters,
    zone: ZoneId,
    locale: Locale,
    images: ImageLoader,
    modifier: Modifier,
) {
    val read = item.read
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag("history-${read.id}"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = read.media.cover,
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
                read.media.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("history-title-${read.id}"),
            )
            Text(
                "${chapterLabel(read.from, read.to)} · ${formatTime(item.at, zone, locale)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("history-chapters-${read.id}"),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Footer(footer: LoadState, onRetry: () -> Unit) {
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        footer,
        transitionSpec = {
            fadeIn(motion.defaultEffectsSpec()) togetherWith
                fadeOut(motion.fastEffectsSpec()) using
                SizeTransform { _, _ -> motion.defaultSpatialSpec() }
        },
        contentKey = { it::class },
        contentAlignment = Alignment.Center,
        label = "footer",
    ) { shown ->
        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
            when (shown) {
                LoadState.Loading ->
                    LoadingIndicator(
                        Modifier.testTag("history-more-loading").semantics {
                            contentDescription = "Loading older reads…"
                        }
                    )
                is LoadState.Error ->
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier.testTag("history-more-retry"),
                    ) {
                        Text("Load More")
                    }
                is LoadState.NotLoading -> Unit
            }
        }
    }
}
