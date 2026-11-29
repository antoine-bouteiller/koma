package app.koma.reader

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalSlider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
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
import app.koma.R
import app.koma.data.MediaRef
import app.koma.data.ReaderPage
import app.koma.data.ReadingMode
import app.koma.ui.GlassIconButton
import app.koma.ui.PillButton
import app.koma.ui.PillShape
import app.koma.ui.TitleFont
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.maxBitmapSize
import coil3.size.Dimension
import coil3.size.Precision
import coil3.size.Size
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@Composable
fun ReaderView(
    container: AppContainer,
    ref: MediaRef,
    chapterUrl: String,
    visit: String,
    onBack: () -> Unit,
    onChapter: (String) -> Unit,
) {
    val model = viewModel(key = "reader-$visit") { ReaderViewModel(container, ref, chapterUrl) }
    val state by model.state.collectAsStateWithLifecycle()
    val title by model.title.collectAsStateWithLifecycle()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var controls by rememberSaveable { mutableStateOf(false) }
    // Scrolls the pages shown to a page, from 0; null while none are.
    var jump by remember { mutableStateOf<(suspend (Int) -> Unit)?>(null) }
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
                            DisposableEffect(list) {
                                jump = { list.scrollToItem(it + 1) }
                                onDispose { jump = null }
                            }
                            val zoom = remember { Zoom() }
                            BoxWithConstraints(
                                Modifier.fillMaxSize().zoomableStrip(zoom).testTag("reader-strip")
                            ) {
                                LazyColumn(
                                    state = list,
                                    modifier =
                                        Modifier.fillMaxSize().zoomed(zoom).testTag("reader-pages"),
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
                            DisposableEffect(pager) {
                                jump = { pager.scrollToPage(it + 1) }
                                onDispose { jump = null }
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
        AnimatedVisibility(
            visible = controls,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            ReaderTopBar(
                title = title,
                chapter = state.chapter?.chapter?.name.orEmpty(),
                mode = state.mode,
                onBack = onBack,
                onMode = model::choose,
            )
        }
        val strip = state.mode == ReadingMode.LongStrip
        AnimatedVisibility(
            visible = controls,
            enter =
                if (strip) slideInHorizontally { it } + fadeIn()
                else slideInVertically { it } + fadeIn(),
            exit =
                if (strip) slideOutHorizontally { it } + fadeOut()
                else slideOutVertically { it } + fadeOut(),
            modifier = Modifier.align(if (strip) Alignment.CenterEnd else Alignment.BottomCenter),
        ) {
            val scope = rememberCoroutineScope()
            val chapter = state.chapter
            ChapterNavigator(
                page = state.page,
                count = if (jump == null) 0 else state.pages.size,
                mode = state.mode,
                onPage = { page -> scope.launch { jump?.invoke(page) } },
                previous = chapter?.neighbor(false) != null,
                next = chapter?.neighbor(true) != null,
                onChapter = model::skip,
            )
        }
    }
}

/**
 * The pages of the chapter along the reading axis, between the buttons to the previous and next
 * chapters: down the right edge of a strip, else along the bottom, its first page on the right when
 * read right to left. The slider shows only for a chapter of [count] pages above one.
 */
@Composable
private fun ChapterNavigator(
    page: Int,
    count: Int,
    mode: ReadingMode?,
    onPage: (Int) -> Unit,
    previous: Boolean,
    next: Boolean,
    onChapter: (forward: Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val slider =
        remember(count) {
            SliderState(
                page.toFloat(),
                (count - 2).coerceAtLeast(0),
                0f..(count - 1f).coerceAtLeast(1f),
            )
        }
    LaunchedEffect(slider, page) { if (!slider.isDragging) slider.value = page.toFloat() }
    val shown = slider.value.roundToInt()
    val onChange = { value: Float ->
        val before = slider.value.roundToInt()
        slider.value = value
        if (value.roundToInt() != before) onPage(value.roundToInt())
    }
    val label = MaterialTheme.typography.labelLarge
    // A tap on the slider's band must not reach the pages under it.
    val band = Modifier.pointerInput(Unit) { detectTapGestures {} }
    val strip = mode == ReadingMode.LongStrip
    // Skip icons point along the row; a strip's column turns them to point up and down.
    val turn = Modifier.graphicsLayer { rotationZ = if (strip) 90f else 0f }
    val previousButton =
        @Composable {
            GlassIconButton(
                R.drawable.ic_skip_previous,
                contentDescription = "Previous chapter",
                onClick = { onChapter(false) },
                enabled = previous,
                modifier = turn.testTag("reader-previous-chapter"),
            )
        }
    val nextButton =
        @Composable {
            GlassIconButton(
                R.drawable.ic_skip_next,
                contentDescription = "Next chapter",
                onClick = { onChapter(true) },
                enabled = next,
                modifier = turn.testTag("reader-next-chapter"),
            )
        }
    if (strip) {
        Column(
            band
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(
                        WindowInsetsSides.End + WindowInsetsSides.Vertical
                    )
                )
                .padding(end = 8.dp)
                .fillMaxHeight(0.6f)
                .width(48.dp)
                .background(colors.surfaceContainer, PillShape)
                .padding(vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            previousButton()
            if (count > 1) {
                Text("${shown + 1}", style = label, color = colors.onSurface)
                VerticalSlider(
                    slider,
                    onValueChange = onChange,
                    modifier =
                        Modifier.weight(1f).padding(vertical = 8.dp).testTag("reader-slider"),
                )
                Text("$count", style = label, color = colors.onSurfaceVariant)
            } else {
                Spacer(Modifier.weight(1f))
            }
            nextButton()
        }
    } else {
        // Right to left lays the whole band out mirrored, its first page at the right.
        val direction =
            if (mode == ReadingMode.PagedRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            Row(
                band
                    .fillMaxWidth()
                    .background(colors.surfaceContainer, BottomBarShape)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                        )
                    )
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                previousButton()
                if (count > 1) {
                    Text(
                        "${shown + 1}",
                        style = label,
                        color = colors.onSurface,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                    Slider(
                        slider,
                        onValueChange = onChange,
                        modifier =
                            Modifier.weight(1f)
                                .padding(horizontal = 16.dp)
                                .testTag("reader-slider"),
                    )
                    Text(
                        "$count",
                        style = label,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                nextButton()
            }
        }
    }
}

private val BottomBarShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)

/** The bar the middle tap brings in: back, the title and chapter shown, and the mode menu. */
@Composable
private fun ReaderTopBar(
    title: String,
    chapter: String,
    mode: ReadingMode?,
    onBack: () -> Unit,
    onMode: (ReadingMode) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth()
            .background(colors.surfaceContainer, TopBarShape)
            // A tap on the bar must not reach the pages under it.
            .pointerInput(Unit) { detectTapGestures {} }
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
            )
            .heightIn(min = 64.dp)
            .padding(start = 12.dp, end = 8.dp)
            .testTag("reader-controls"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlassIconButton(
            R.drawable.ic_arrow_back,
            contentDescription = "Back",
            onClick = onBack,
            modifier = Modifier.testTag("reader-back"),
        )
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = TitleFont),
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                chapter,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box {
            GlassIconButton(
                R.drawable.ic_settings,
                contentDescription = "Reading mode",
                onClick = { menu = true },
                modifier = Modifier.testTag("reader-mode-menu"),
            )
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                ReadingMode.entries.forEach { entry ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                when (entry) {
                                    ReadingMode.LongStrip -> "Long strip"
                                    ReadingMode.PagedLtr -> "Left to right"
                                    ReadingMode.PagedRtl -> "Right to left"
                                }
                            )
                        },
                        onClick = {
                            menu = false
                            onMode(entry)
                        },
                        modifier =
                            Modifier.testTag("reader-mode-$entry").semantics {
                                selected = mode == entry
                            },
                    )
                }
            }
        }
    }
}

private val TopBarShape = RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp)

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
    // A strip zooms whole; a page zooms alone, and only while it is the page shown.
    val zoom = remember(page) { Zoom() }
    LaunchedEffect(zoom, active) { if (!active) zoom.reset() }
    Box(
        (if (stripWidth != null) Modifier.fillMaxWidth().aspectRatio(ratio)
            else Modifier.fillMaxSize().zoomablePage(zoom).zoomed(zoom))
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
                            } else {
                                // Zoomed in, a page decoded to fit the screen would blur.
                                size(Size.ORIGINAL)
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
