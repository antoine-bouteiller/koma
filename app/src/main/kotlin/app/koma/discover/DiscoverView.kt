package app.koma.discover

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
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
import app.koma.data.RecommendationSession
import app.koma.ui.ConnectedShapes
import app.koma.ui.CoverCard
import app.koma.ui.GlassIconButton
import app.koma.ui.GlassSplitButton
import app.koma.ui.HeaderAction
import app.koma.ui.LIBRARY_STATUSES
import app.koma.ui.PillShape
import app.koma.ui.TrackHeaderBackdrop
import app.koma.ui.fold
import app.koma.ui.headerAccessory
import app.koma.ui.morphingShape
import app.koma.ui.swap
import app.koma.ui.unfold
import coil3.ImageLoader
import java.io.IOException
import kotlinx.coroutines.flow.first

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

/** What a row's preview depends on. */
private data class PreviewKey(
    val feed: Feed,
    val kinds: Set<Kind>?,
    val hideAdult: Boolean,
    val session: RecommendationSession?,
)

private class DiscoverViewModel(private val discover: DiscoverRepository) : ViewModel() {
    private val kept = mutableMapOf<PreviewKey, Preview>()

    /** The last preview of [key] that loaded, shown again at once when its row comes back. */
    fun kept(key: PreviewKey): Preview? = kept[key]

    /** The fresh preview of [key]; a failure answers the kept one, if any. */
    suspend fun preview(key: PreviewKey): Preview {
        val fresh =
            try {
                discover.preview(key.feed, key.kinds)?.let(Preview::Ready) ?: Preview.Hidden
            } catch (_: IOException) {
                return kept[key] ?: if (key.feed == Feed.ForMe) Preview.Hidden else Preview.Failed
            }
        kept[key] = fresh
        return fresh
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
        GlassSplitButton(
            listOf<@Composable (CornerBasedShape) -> Unit>(
                { shape ->
                    GlassIconButton(
                        R.drawable.ic_filter_list,
                        contentDescription =
                            if (panel == DiscoverPanel.Filters) "Hide filters" else "Show filters",
                        onClick = { panel = DiscoverPanel.Filters.takeUnless { it == panel } },
                        modifier = Modifier.testTag("discover-toggle-filters"),
                        shape = shape,
                    )
                },
                { shape ->
                    GlassIconButton(
                        R.drawable.ic_search,
                        contentDescription =
                            if (panel == DiscoverPanel.Search) "Hide search" else "Show search",
                        onClick = { panel = DiscoverPanel.Search.takeUnless { it == panel } },
                        modifier = Modifier.testTag("discover-toggle-search"),
                        shape = shape,
                    )
                },
            )
        )
    }
    // Panels take turns: the one open folds away before the next unfolds.
    var shown by rememberSaveable { mutableStateOf(panel) }
    val visible = remember { MutableTransitionState(shown != null) }
    LaunchedEffect(panel) {
        if (shown != panel) {
            visible.targetState = false
            snapshotFlow { visible.isIdle }.first { it }
            shown = panel
        }
        visible.targetState = panel != null
    }
    val motion = MaterialTheme.motionScheme
    val accessory =
        if (shown == null) 0.dp
        else
            headerAccessory {
                AnimatedVisibility(
                    visible,
                    enter = motion.unfold(),
                    exit = motion.fold(),
                ) {
                    Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
                        when (shown) {
                            DiscoverPanel.Search ->
                                DiscoverSearchField(
                                    query,
                                    onQueryChange = { query = it },
                                    onSearch = { onSearch(it, selection) },
                                )
                            DiscoverPanel.Filters ->
                                DiscoverKindFilters(selected) {
                                    selected = if (it in selected) selected - it else selected + it
                                }
                            null -> Unit
                        }
                    }
                }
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
                        PreviewKey(feed, selection, hideAdult, session),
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

/** A glass pill holding the query, submitted from the keyboard or the trailing arrow. */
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
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val typography = MaterialTheme.typography.bodyLarge
    BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        textStyle = typography.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { submit() }),
        modifier = Modifier.fillMaxWidth().testTag("discover-search"),
        decorationBox = { field ->
            Row(
                Modifier.height(56.dp)
                    .clip(PillShape)
                    .background(colors.surfaceVariant.copy(alpha = if (dark) 0.35f else 0.6f))
                    .padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    painterResource(R.drawable.ic_search),
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text("Search titles", style = typography, color = colors.onSurfaceVariant)
                    }
                    field()
                }
                SubmitButton(enabled = query.isNotBlank(), onClick = ::submit)
            }
        },
    )
}

@Composable
private fun SubmitButton(enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val container by
        animateColorAsState(
            if (enabled) colors.primary else colors.onSurface.copy(alpha = 0.1f),
            MaterialTheme.motionScheme.defaultEffectsSpec(),
        )
    val content by
        animateColorAsState(
            if (enabled) colors.onPrimary else colors.onSurface.copy(alpha = 0.38f),
            MaterialTheme.motionScheme.defaultEffectsSpec(),
        )
    Box(
        Modifier.size(40.dp)
            .clip(morphingShape(PillShape, pressed && enabled))
            .background(container)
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
            painterResource(R.drawable.ic_arrow_forward),
            contentDescription = "Search",
            tint = content,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * The kinds as one connected group of toggles. A pressed toggle widens at its neighbors' expense,
 * and a selected one rounds into a pill.
 */
@Composable
private fun DiscoverKindFilters(selected: List<Kind>, onKind: (Kind) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        kinds.forEachIndexed { index, kind ->
            val source = remember { MutableInteractionSource() }
            val pressed by source.collectIsPressedAsState()
            val width by
                animateFloatAsState(
                    if (pressed) 1.15f else 1f,
                    MaterialTheme.motionScheme.fastSpatialSpec(),
                )
            KindToggle(
                kind,
                checked = kind in selected,
                shape = ConnectedShapes.Pill.inRow(index, kinds.size),
                source = source,
                pressed = pressed,
                onClick = { onKind(kind) },
                modifier = Modifier.weight(width),
            )
        }
    }
}

@Composable
private fun KindToggle(
    kind: Kind,
    checked: Boolean,
    shape: CornerBasedShape,
    source: MutableInteractionSource,
    pressed: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Color>()
    val container by
        animateColorAsState(
            if (checked) colors.primaryContainer
            else colors.surfaceVariant.copy(alpha = if (dark) 0.35f else 0.6f),
            effects,
        )
    val content by
        animateColorAsState(
            if (checked) colors.onPrimaryContainer else colors.onSurfaceVariant,
            effects,
        )
    Box(
        modifier
            .height(48.dp)
            .clip(morphingShape(if (checked) PillShape else shape, pressed))
            .background(container)
            .toggleable(
                checked,
                interactionSource = source,
                indication = null,
                role = Role.Checkbox,
                onValueChange = { onClick() },
            )
            .testTag("discover-kind-${kind.name.lowercase()}"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            kind.name,
            color = content,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun FeedRow(
    model: DiscoverViewModel,
    key: PreviewKey,
    images: ImageLoader,
    library: LibraryRepository?,
    onOpen: () -> Unit,
    onTitle: (MediaRef) -> Unit,
) {
    val feed = key.feed
    var preview by remember { mutableStateOf(model.kept(key) ?: Preview.Loading) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        if (attempt > 0) preview = Preview.Loading
        preview = model.preview(key)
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
        // One call for both, so the cards replace the placeholders in the same shelf.
        Preview.Loading,
        is Preview.Ready ->
            FeedShelf(
                feed,
                (current as? Preview.Ready)?.page,
                images,
                library,
                onOpen,
                onTitle,
            )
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
        val motion = MaterialTheme.motionScheme
        AnimatedContent(
            page,
            transitionSpec = { motion.swap() },
            contentKey = { it == null },
            label = "discover-row",
        ) { shown ->
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                userScrollEnabled = shown != null,
                modifier =
                    Modifier.fillMaxWidth()
                        .testTag(
                            if (shown == null) "discover-loading-${feed.tag}"
                            else "discover-row-${feed.tag}"
                        ),
            ) {
                if (shown == null) {
                    items(3) { CoverCard(null, null, images, Modifier.width(CardWidth)) }
                } else {
                    items(shown.items) { media ->
                        DiscoverCard(media, images, library, Modifier.width(CardWidth), onTitle)
                    }
                    if (shown.hasNext) {
                        item {
                            TextButton(
                                onClick = onOpen,
                                modifier =
                                    Modifier.width(CardWidth)
                                        .testTag("discover-show-more-${feed.tag}"),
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
    CoverCard(
        title = media.title,
        cover = media.cover,
        images = images,
        modifier = modifier.testTag("discover-card-${media.ref.id}"),
        onClick = { onTitle(media.ref) },
    ) {
        val colors = MaterialTheme.colorScheme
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
