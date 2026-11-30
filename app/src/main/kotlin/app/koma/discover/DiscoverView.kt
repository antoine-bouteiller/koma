package app.koma.discover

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.koma.AppContainer
import app.koma.data.DiscoverRepository
import app.koma.data.Feed
import app.koma.data.Kind
import app.koma.data.Media
import app.koma.data.MediaRef
import app.koma.data.Paged
import app.koma.ui.TrackHeaderBackdrop
import app.koma.ui.headerAccessory
import coil3.ImageLoader
import coil3.compose.AsyncImage
import java.io.IOException

internal val Feed.discoverTitle: String
    get() =
        when (this) {
            Feed.ForMe -> "For Me"
            Feed.Trending -> "Trending"
            Feed.Top -> "Top rated"
            Feed.Popular -> "Popular"
        }

private val Feed.tag: String
    get() = if (this == Feed.ForMe) "for-me" else name.lowercase()

private val feeds = listOf(Feed.ForMe, Feed.Trending, Feed.Top, Feed.Popular)
private val kinds = listOf(Kind.Manga, Kind.Manhwa, Kind.Manhua)

private sealed interface Preview {
    data object Loading : Preview

    data object Hidden : Preview

    data object Failed : Preview

    data class Ready(val page: Paged<Media>) : Preview
}

private class DiscoverViewModel(private val discover: DiscoverRepository) : ViewModel() {
    suspend fun preview(feed: Feed, kinds: Set<Kind>?): Preview =
        try {
            discover.preview(feed, kinds)?.let(Preview::Ready) ?: Preview.Hidden
        } catch (_: IOException) {
            if (feed == Feed.ForMe) Preview.Hidden else Preview.Failed
        }
}

@Composable
internal fun DiscoverView(
    container: AppContainer,
    contentPadding: PaddingValues,
    onFeed: (Feed, Set<Kind>?) -> Unit,
    onSearch: (String, Set<Kind>?) -> Unit,
    onTitle: (MediaRef) -> Unit,
) {
    val discover = container.discover
    val model = viewModel { DiscoverViewModel(discover) }
    val hideAdult by discover.hideAdult.collectAsStateWithLifecycle()
    val recommendationSession by discover.session.collectAsStateWithLifecycle(null)
    var selected by rememberSaveable { mutableStateOf(emptyList<Kind>()) }
    val selection = selected.takeIf { it.isNotEmpty() }?.toSet()
    val accessory = headerAccessory {
        DiscoverHeader(
            selected,
            onKind = { selected = if (it in selected) selected - it else selected + it },
            onSearch = { onSearch(it, selection) },
        )
    }
    val scroll = rememberScrollState()
    TrackHeaderBackdrop(scroll)
    Column(
        Modifier.fillMaxSize()
            .verticalScroll(scroll)
            .testTag("discover-feed-rows")
            .padding(
                top = contentPadding.calculateTopPadding() + accessory,
                bottom = contentPadding.calculateBottomPadding(),
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        for (feed in feeds) {
            val session = recommendationSession.takeIf { feed == Feed.ForMe }
            if (feed != Feed.ForMe || session?.signedIn == true) {
                key(feed, selection, hideAdult, session) {
                    FeedRow(
                        model,
                        feed,
                        selection,
                        container.images,
                        { onFeed(feed, selection) },
                        onTitle,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscoverHeader(
    selected: List<Kind>,
    onKind: (Kind) -> Unit,
    onSearch: (String) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current
    fun submit() {
        val title = query.trim()
        if (title.isNotEmpty()) {
            focus.clearFocus()
            onSearch(title)
        }
    }
    Column(Modifier.padding(horizontal = 16.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Search titles") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            trailingIcon = {
                TextButton(onClick = ::submit, enabled = query.isNotBlank()) { Text("Search") }
            },
            modifier = Modifier.fillMaxWidth().testTag("discover-search"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (kind in kinds) {
                FilterChip(
                    selected = kind in selected,
                    onClick = { onKind(kind) },
                    label = { Text(kind.name) },
                    modifier = Modifier.testTag("discover-kind-${kind.name.lowercase()}"),
                )
            }
        }
    }
}

@Composable
private fun FeedRow(
    model: DiscoverViewModel,
    feed: Feed,
    kinds: Set<Kind>?,
    images: ImageLoader,
    onOpen: () -> Unit,
    onTitle: (MediaRef) -> Unit,
) {
    var preview by remember { mutableStateOf<Preview>(Preview.Loading) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) { preview = model.preview(feed, kinds) }
    when (val current = preview) {
        Preview.Hidden,
        Preview.Loading -> Unit
        Preview.Failed ->
            TextButton(
                onClick = { attempt++ },
                modifier =
                    Modifier.padding(horizontal = 12.dp).testTag("discover-retry-${feed.tag}"),
            ) {
                Text("Retry ${feed.discoverTitle}")
            }
        is Preview.Ready ->
            Column(Modifier.testTag("discover-feed-${feed.tag}")) {
                Text(
                    feed.discoverTitle,
                    style = MaterialTheme.typography.titleLarge,
                    modifier =
                        Modifier.clickable(onClick = onOpen)
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                            .semantics { heading() }
                            .testTag("discover-title-${feed.tag}"),
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth().testTag("discover-row-${feed.tag}"),
                ) {
                    items(current.page.items) { media ->
                        DiscoverCard(media, images, Modifier.width(120.dp), onTitle)
                    }
                    if (current.page.hasNext) {
                        item {
                            Card(
                                onClick = onOpen,
                                modifier =
                                    Modifier.width(120.dp)
                                        .testTag("discover-show-more-${feed.tag}"),
                            ) {
                                Text("Show more", Modifier.padding(16.dp))
                            }
                        }
                    }
                }
            }
    }
}

@Composable
internal fun DiscoverCard(
    media: Media,
    images: ImageLoader,
    modifier: Modifier,
    onTitle: (MediaRef) -> Unit,
) {
    Card(
        onClick = { onTitle(media.ref) },
        modifier = modifier.testTag("discover-card-${media.ref.id}"),
    ) {
        AsyncImage(
            model = media.cover,
            imageLoader = images,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier =
                Modifier.fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        )
        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            Text(
                media.title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(media.score?.toString() ?: "Unrated", style = MaterialTheme.typography.labelMedium)
        }
    }
}
