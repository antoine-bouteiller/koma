package app.koma.discover

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.paging.LoadState
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import app.koma.AppContainer
import app.koma.R
import app.koma.data.DiscoverItem
import app.koma.data.Feed
import app.koma.data.Kind
import app.koma.data.LibraryRepository
import app.koma.data.MediaRef
import app.koma.ui.EmptyState
import app.koma.ui.InlineLoading
import app.koma.ui.LoadingState
import app.koma.ui.TrackHeaderBackdrop
import app.koma.ui.swap
import coil3.ImageLoader
import kotlinx.coroutines.flow.Flow

@Composable
internal fun DiscoverFeedPage(
    container: AppContainer,
    feed: Feed,
    kinds: Set<Kind>?,
    padding: PaddingValues,
    onTitle: (MediaRef) -> Unit,
) {
    DiscoverPage(container, padding, onTitle, forMe = feed == Feed.ForMe) {
        container.discover.feed(feed, kinds)
    }
}

@Composable
internal fun DiscoverSearchPage(
    container: AppContainer,
    query: String,
    kinds: Set<Kind>?,
    padding: PaddingValues,
    onTitle: (MediaRef) -> Unit,
) {
    DiscoverPage(container, padding, onTitle) { container.discover.search(query, kinds) }
}

@Composable
private fun DiscoverPage(
    container: AppContainer,
    padding: PaddingValues,
    onTitle: (MediaRef) -> Unit,
    forMe: Boolean = false,
    load: () -> Flow<PagingData<DiscoverItem>>,
) {
    val discover = container.discover
    val hideAdult by discover.hideAdult.collectAsStateWithLifecycle()
    val account by container.account.sessions.collectAsStateWithLifecycle()
    val session =
        if (forMe) {
            discover.session.collectAsStateWithLifecycle(null).value
        } else null
    if (forMe && session?.signedIn != true) {
        NoTitles(padding)
        return
    }
    val model = viewModel { DiscoverPageViewModel(load()) }
    // The repository restarts the pages when either changes; the key restarts the grid with them.
    key(hideAdult, session) {
        val items = model.items.collectAsLazyPagingItems()
        val shown =
            when {
                items.itemCount > 0 -> PageContent.Grid
                else ->
                    when (items.loadState.refresh) {
                        is LoadState.Error -> PageContent.Failed
                        LoadState.Loading -> PageContent.Loading
                        is LoadState.NotLoading -> PageContent.Empty
                    }
            }
        val motion = MaterialTheme.motionScheme
        AnimatedContent(shown, transitionSpec = { motion.swap() }, label = "discover-page") {
            when (it) {
                PageContent.Grid ->
                    DiscoverGrid(
                        items,
                        container.images,
                        container.library.takeIf { account.signedIn },
                        padding,
                        onTitle,
                    )
                PageContent.Failed ->
                    EmptyState(
                        R.drawable.ic_error,
                        "Can’t load titles",
                        "The catalog did not answer.",
                        Modifier.padding(padding),
                    ) {
                        Button(onClick = items::retry) { Text("Try again") }
                    }
                PageContent.Loading -> LoadingState("Loading titles…", Modifier.padding(padding))
                PageContent.Empty -> NoTitles(padding)
            }
        }
    }
}

private enum class PageContent {
    Grid,
    Failed,
    Loading,
    Empty,
}

/** Keeps the pages loaded while the page is on its back stack. */
private class DiscoverPageViewModel(load: Flow<PagingData<DiscoverItem>>) : ViewModel() {
    val items = load.cachedIn(viewModelScope)
}

@Composable
private fun NoTitles(padding: PaddingValues) {
    EmptyState(
        R.drawable.ic_auto_awesome,
        "No titles",
        "There are no titles to show.",
        Modifier.padding(padding),
    )
}

@Composable
private fun DiscoverGrid(
    items: LazyPagingItems<DiscoverItem>,
    images: ImageLoader,
    library: LibraryRepository?,
    padding: PaddingValues,
    onTitle: (MediaRef) -> Unit,
) {
    val scroll = rememberLazyGridState()
    TrackHeaderBackdrop(scroll)
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        state = scroll,
        contentPadding =
            PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding(),
            ),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize().testTag("discover-grid"),
    ) {
        items(items.itemCount, key = items.itemKey(DiscoverItem::key)) { index ->
            val item = items[index] ?: return@items
            DiscoverCard(item.media, images, library, Modifier.fillMaxWidth(), onTitle)
        }
        when (items.loadState.append) {
            LoadState.Loading ->
                item(span = { GridItemSpan(maxLineSpan) }) {
                    InlineLoading("Loading more titles", Modifier.padding(12.dp))
                }
            is LoadState.Error ->
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Button(onClick = items::retry) { Text("Load more") }
                }
            is LoadState.NotLoading -> Unit
        }
    }
}
