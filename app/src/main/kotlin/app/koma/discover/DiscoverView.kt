package app.koma.discover

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.koma.AppContainer
import app.koma.R
import app.koma.data.DiscoverRepository
import app.koma.data.Feed
import app.koma.data.Kind
import app.koma.data.LibraryRepository
import app.koma.data.Media
import app.koma.data.MediaRef
import app.koma.data.Paged
import app.koma.ui.GlassIconButton
import app.koma.ui.HeaderAction
import app.koma.ui.LIBRARY_STATUSES
import app.koma.ui.LibraryStatus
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
private val CardWidth = 120.dp

private enum class DiscoverPanel {
    Search,
    Filters,
}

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
    val recommendationSession by
        discover.session.collectAsStateWithLifecycle(discover.currentSession)
    var selected by rememberSaveable { mutableStateOf(emptyList<Kind>()) }
    var panel by rememberSaveable { mutableStateOf<DiscoverPanel?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val selection = selected.takeIf { it.isNotEmpty() }?.toSet()
    HeaderAction {
        GlassIconButton(
            R.drawable.ic_filter_list,
            contentDescription =
                if (panel == DiscoverPanel.Filters) "Hide filters" else "Show filters",
            onClick = { panel = DiscoverPanel.Filters.takeUnless { it == panel } },
            modifier = Modifier.testTag("discover-toggle-filters"),
        )
        GlassIconButton(
            R.drawable.ic_search,
            contentDescription =
                if (panel == DiscoverPanel.Search) "Hide search" else "Show search",
            onClick = { panel = DiscoverPanel.Search.takeUnless { it == panel } },
            modifier = Modifier.testTag("discover-toggle-search"),
        )
    }
    val accessory =
        when (panel) {
            DiscoverPanel.Search ->
                headerAccessory {
                    DiscoverSearchField(
                        query,
                        onQueryChange = { query = it },
                        onSearch = { onSearch(it, selection) },
                    )
                }
            DiscoverPanel.Filters ->
                headerAccessory {
                    DiscoverKindFilters(selected) {
                        selected = if (it in selected) selected - it else selected + it
                    }
                }
            null -> 0.dp
        }
    val library = container.library.takeIf { recommendationSession.signedIn }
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
                        library,
                        { onFeed(feed, selection) },
                        onTitle,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscoverSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearch: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    fun submit() {
        val title = query.trim()
        if (title.isNotEmpty()) {
            focus.clearFocus()
            onSearch(title)
        }
    }
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        label = { Text("Search titles") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { submit() }),
        trailingIcon = {
            TextButton(onClick = ::submit, enabled = query.isNotBlank()) { Text("Search") }
        },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("discover-search"),
    )
}

@Composable
private fun DiscoverKindFilters(selected: List<Kind>, onKind: (Kind) -> Unit) {
    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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

@Composable
private fun FeedRow(
    model: DiscoverViewModel,
    feed: Feed,
    kinds: Set<Kind>?,
    images: ImageLoader,
    library: LibraryRepository?,
    onOpen: () -> Unit,
    onTitle: (MediaRef) -> Unit,
) {
    var preview by remember { mutableStateOf<Preview>(Preview.Loading) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        preview = Preview.Loading
        preview = model.preview(feed, kinds)
    }
    when (val current = preview) {
        Preview.Hidden -> Unit
        Preview.Failed ->
            TextButton(
                onClick = { attempt++ },
                modifier =
                    Modifier.padding(horizontal = 12.dp).testTag("discover-retry-${feed.tag}"),
            ) {
                Text("Retry ${feed.discoverTitle}")
            }
        Preview.Loading -> FeedShelf(feed, null, images, library, onOpen, onTitle)
        is Preview.Ready -> FeedShelf(feed, current.page, images, library, onOpen, onTitle)
    }
}

@Composable
private fun FeedShelf(
    feed: Feed,
    page: Paged<Media>?,
    images: ImageLoader,
    library: LibraryRepository?,
    onOpen: () -> Unit,
    onTitle: (MediaRef) -> Unit,
) {
    Column(Modifier.testTag("discover-feed-${feed.tag}")) {
        val action =
            if (page == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onOpen)
        Row(
            modifier =
                action
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .semantics(mergeDescendants = true) {
                        heading()
                        if (page == null) stateDescription = "Loading"
                    }
                    .testTag("discover-title-${feed.tag}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(feed.discoverTitle, style = MaterialTheme.typography.titleLarge)
            if (page != null) {
                Icon(
                    painterResource(R.drawable.ic_arrow_forward),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp).testTag("discover-title-arrow-${feed.tag}"),
                )
            }
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            userScrollEnabled = page != null,
            modifier =
                Modifier.fillMaxWidth()
                    .testTag(
                        if (page == null) "discover-loading-${feed.tag}"
                        else "discover-row-${feed.tag}"
                    ),
        ) {
            if (page == null) {
                items(3) { Card(Modifier.width(CardWidth)) { DiscoverCardContent(null, images) } }
            } else {
                items(page.items) { media ->
                    DiscoverCard(media, images, library, Modifier.width(CardWidth), onTitle)
                }
                if (page.hasNext) {
                    item {
                        TextButton(
                            onClick = onOpen,
                            modifier =
                                Modifier.width(CardWidth).testTag("discover-show-more-${feed.tag}"),
                            contentPadding = PaddingValues(horizontal = 4.dp),
                        ) {
                            Text("Show more")
                            Icon(
                                painterResource(R.drawable.ic_arrow_forward),
                                contentDescription = null,
                                modifier =
                                    Modifier.padding(start = 4.dp)
                                        .size(18.dp)
                                        .testTag("discover-show-more-arrow-${feed.tag}"),
                            )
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
    library: LibraryRepository?,
    modifier: Modifier,
    onTitle: (MediaRef) -> Unit,
) {
    val status = library?.let {
        key(media.ref) {
            val entry by
                remember(library) { library.entry(media.ref) }.collectAsStateWithLifecycle(null)
            entry?.entry?.status?.let { current -> LIBRARY_STATUSES.first { it.status == current } }
        }
    }
    Card(
        onClick = { onTitle(media.ref) },
        modifier = modifier.testTag("discover-card-${media.ref.id}"),
    ) {
        DiscoverCardContent(media, images, status)
    }
}

@Composable
private fun DiscoverCardContent(media: Media?, images: ImageLoader, status: LibraryStatus? = null) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).background(colors.surfaceContainerHighest)) {
        if (media != null) {
            AsyncImage(
                model = media.cover,
                imageLoader = images,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
            )
            if (status != null) {
                Badge(
                    modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                    containerColor = colors.primary,
                    contentColor = colors.onPrimary,
                ) {
                    Icon(
                        painterResource(status.icon),
                        contentDescription = status.label,
                        modifier = Modifier.size(14.dp).testTag("discover-status-${media.ref.id}"),
                    )
                }
            }
            Badge(
                modifier =
                    Modifier.align(Alignment.BottomStart)
                        .padding(6.dp)
                        .testTag("discover-rating-${media.ref.id}"),
                containerColor = colors.inverseSurface,
                contentColor = colors.inverseOnSurface,
            ) {
                Icon(painterResource(R.drawable.ic_star), "Catalog rating", Modifier.size(12.dp))
                Text(media.score?.toString() ?: "Unrated", Modifier.padding(start = 2.dp))
            }
        }
    }
    Box(
        Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            media?.title.orEmpty(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
        )
        if (media == null) {
            Box(
                Modifier.size(72.dp, 8.dp)
                    .background(colors.surfaceContainerHighest, RoundedCornerShape(4.dp))
            )
        }
    }
}
