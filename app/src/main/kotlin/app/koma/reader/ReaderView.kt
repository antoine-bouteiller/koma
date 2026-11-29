package app.koma.reader

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewmodel.compose.viewModel
import app.koma.AppContainer
import app.koma.data.MediaRef
import app.koma.data.ReaderPage
import app.koma.data.ReadingMode
import app.koma.ui.PillButton
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.maxBitmapSize
import coil3.size.Dimension
import coil3.size.Precision
import coil3.size.Size

@Composable
fun ReaderView(
    container: AppContainer,
    ref: MediaRef,
    chapterUrl: String,
    visit: String,
    onChapter: (String) -> Unit,
) {
    val model = viewModel(key = "reader-$visit") { ReaderViewModel(container, ref, chapterUrl) }
    val state by model.state.collectAsStateWithLifecycle()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var controls by rememberSaveable { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(state.url) { onChapter(state.url) }
    ImmersiveSystemBars(hidden = !controls)
    Box(
        Modifier.fillMaxSize()
            .background(Color.Black)
            .testTag("reader")
            .pointerInput(Unit) {
                detectTapGestures { point ->
                    if (point.x in size.width / 3f..size.width * 2f / 3f) controls = !controls
                }
            }
            .semantics {
                stateDescription =
                    "Page ${if (state.pages.isEmpty()) 0 else state.page + 1} of ${state.pages.size}"
            }
    ) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            when {
                state.loading -> Text("Loading…", Modifier.align(Alignment.Center))
                state.failed ->
                    Column(
                        Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("Pages did not load.")
                        PillButton(
                            "Retry",
                            model::load,
                            modifier = Modifier.testTag("reader-retry"),
                        )
                    }
                state.pages.isEmpty() -> Text("No pages.", Modifier.align(Alignment.Center))
                else ->
                    key(state.chapter, state.mode) {
                        if (state.mode == ReadingMode.LongStrip) {
                            val list =
                                rememberLazyListState(initialFirstVisibleItemIndex = state.page + 1)
                            LaunchedEffect(list) {
                                snapshotFlow {
                                        list.firstVisibleItemIndex.takeUnless {
                                            it == 0 && list.canScrollBackward
                                        }
                                    }
                                    .collect { index ->
                                        when (index) {
                                            null -> Unit
                                            0 -> if (!model.cross(false)) list.scrollToItem(1)
                                            state.pages.size + 1 -> model.cross(true)
                                            else -> model.visible(index - 1)
                                        }
                                    }
                            }
                            BoxWithConstraints(Modifier.fillMaxSize().testTag("reader-strip")) {
                                LazyColumn(
                                    state = list,
                                    modifier = Modifier.fillMaxSize().testTag("reader-pages"),
                                ) {
                                    item { Box(Modifier.fillParentMaxHeight()) }
                                    items(state.pages.size, key = { state.pages[it].index }) { index
                                        ->
                                        PageImage(
                                            container,
                                            state.pages[index],
                                            lifecycle.isAtLeast(Lifecycle.State.RESUMED),
                                            stripWidth = constraints.maxWidth,
                                        ) {
                                            model.shown(checkNotNull(state.chapter), index)
                                        }
                                    }
                                    item {
                                        Box(Modifier.fillParentMaxHeight()) {
                                            Text(
                                                "No chapter follows.",
                                                Modifier.testTag("reader-end"),
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            val pager =
                                rememberPagerState(initialPage = state.page + 1) {
                                    state.pages.size + 2
                                }
                            LaunchedEffect(pager) {
                                snapshotFlow { pager.settledPage }
                                    .collect { selected ->
                                        when (selected) {
                                            0 -> if (!model.cross(false)) pager.scrollToPage(1)
                                            state.pages.size + 1 -> model.cross(true)
                                            else -> model.visible(selected - 1)
                                        }
                                    }
                            }
                            Box(
                                Modifier.fillMaxSize()
                                    .testTag(
                                        if (state.mode == ReadingMode.PagedRtl) "reader-rtl"
                                        else "reader-ltr"
                                    )
                            ) {
                                HorizontalPager(
                                    state = pager,
                                    beyondViewportPageCount = 1,
                                    reverseLayout = state.mode == ReadingMode.PagedRtl,
                                    modifier = Modifier.fillMaxSize().testTag("reader-pages"),
                                ) { index ->
                                    when (index) {
                                        0 -> Box(Modifier.fillMaxSize())
                                        state.pages.size + 1 ->
                                            Text(
                                                "No chapter follows.",
                                                Modifier.testTag("reader-end"),
                                            )
                                        else ->
                                            PageImage(
                                                container,
                                                state.pages[index - 1],
                                                pager.settledPage == index &&
                                                    lifecycle.isAtLeast(Lifecycle.State.RESUMED),
                                            ) {
                                                model.shown(checkNotNull(state.chapter), index - 1)
                                            }
                                    }
                                }
                            }
                        }
                    }
            }
        }
        if (controls && state.chapter != null) {
            Surface(Modifier.align(Alignment.TopCenter).fillMaxWidth().testTag("reader-controls")) {
                Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(checkNotNull(state.chapter).chapter.name, Modifier.weight(1f))
                    Box {
                        PillButton(
                            "Reading mode",
                            { menu = true },
                            modifier = Modifier.testTag("reader-mode-menu"),
                        )
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            ReadingMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            when (mode) {
                                                ReadingMode.LongStrip -> "Long strip"
                                                ReadingMode.PagedLtr -> "Left to right"
                                                ReadingMode.PagedRtl -> "Right to left"
                                            }
                                        )
                                    },
                                    onClick = {
                                        menu = false
                                        model.choose(mode)
                                    },
                                    modifier =
                                        Modifier.testTag("reader-mode-$mode").semantics {
                                            selected = state.mode == mode
                                        },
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
private fun PageImage(
    container: AppContainer,
    page: ReaderPage,
    active: Boolean,
    /** In a strip, the width in pixels the page fills, at whatever height its ratio gives. */
    stripWidth: Int? = null,
    onShown: () -> Unit,
) {
    var ratio by remember(page) { mutableStateOf(1f) }
    var success by remember(page) { mutableStateOf(false) }
    var failed by remember(page) { mutableStateOf(false) }
    var attempt by remember(page) { mutableIntStateOf(0) }
    var visible by remember(page) { mutableStateOf(false) }
    LaunchedEffect(success, visible, active) { if (success && visible && active) onShown() }
    Box(
        (if (stripWidth != null) Modifier.fillMaxWidth().aspectRatio(ratio)
            else Modifier.fillMaxSize())
            .testTag("reader-image-${page.index}")
            .onGloballyPositioned {
                val bounds = it.boundsInWindow()
                visible = bounds.width > 0 && bounds.height > 0
            }
    ) {
        key(attempt) {
            val request =
                remember(page, attempt, stripWidth) {
                    ImageRequest.Builder(container.context)
                        .data(page)
                        .apply {
                            if (stripWidth != null) {
                                // Coil would otherwise fit a tall page in the placeholder's square,
                                // then within 4096 pixels, and stretch it blurry.
                                size(Size(Dimension(stripWidth), Dimension.Undefined))
                                precision(Precision.INEXACT)
                                maxBitmapSize(
                                    Size(stripWidth, MaxDrawnBytes / BytesPerPixel / stripWidth)
                                )
                                // A hardware bitmap cannot outgrow the GPU's texture size.
                                allowHardware(false)
                            }
                            if (attempt > 0) {
                                memoryCachePolicy(CachePolicy.DISABLED)
                                diskCachePolicy(CachePolicy.WRITE_ONLY)
                            }
                        }
                        .build()
                }
            AsyncImage(
                model = request,
                contentDescription = "Page ${page.index + 1}",
                imageLoader = container.images,
                onSuccess = {
                    success = true
                    ratio =
                        it.result.image.width.toFloat() / it.result.image.height.coerceAtLeast(1)
                },
                onError = {
                    success = false
                    failed = true
                },
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (failed) {
            Column(
                Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Image did not load.")
                PillButton(
                    "Retry",
                    {
                        failed = false
                        attempt++
                    },
                    modifier = Modifier.testTag("reader-image-retry-${page.index}"),
                )
            }
        }
    }
}

// Android refuses to draw a bitmap above 100 MiB.
private const val MaxDrawnBytes = 100 * 1024 * 1024
private const val BytesPerPixel = 4

/** Hides the status and navigation bars while [hidden], until a swipe from an edge shows them. */
@Composable
private fun ImmersiveSystemBars(hidden: Boolean) {
    val window = LocalActivity.current?.window ?: return
    val view = LocalView.current
    val insets = remember(window, view) { WindowCompat.getInsetsController(window, view) }
    DisposableEffect(insets) {
        insets.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose { insets.show(WindowInsetsCompat.Type.systemBars()) }
    }
    LaunchedEffect(insets, hidden) {
        if (hidden) insets.hide(WindowInsetsCompat.Type.systemBars())
        else insets.show(WindowInsetsCompat.Type.systemBars())
    }
}
