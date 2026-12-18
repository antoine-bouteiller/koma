package app.koma.reader

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.offset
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
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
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
import app.koma.ui.InlineLoading
import app.koma.ui.LoadingState
import app.koma.ui.PillButton
import app.koma.ui.PillShape
import app.koma.ui.TitleFont
import app.koma.ui.swap
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.request.maxBitmapSize
import coil3.size.Dimension
import coil3.size.Precision
import coil3.size.Size
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    // The strip's zoom, or the shown page's; null while neither shows.
    val zoomTarget = remember { mutableStateOf<Zoom?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(state.url) { onChapter(state.url) }
    ImmersiveSystemBars(hidden = !controls)
    Box(
        Modifier.fillMaxSize()
            .background(Color.Black)
            .testTag("reader")
            .pointerInput(Unit) {
                detectTapGestures(
                    // The pages fill the reader, so a tap lands at the same point on them.
                    onDoubleTap = { point ->
                        zoomTarget.value?.let { scope.launch { it.toggle(point, size) } }
                    }
                ) { point ->
                    if (point.x in size.width / 3f..size.width * 2f / 3f) controls = !controls
                }
            }
            .semantics {
                stateDescription =
                    "Page ${if (state.pages.isEmpty()) 0 else state.page + 1} of ${state.pages.size}"
            }
    ) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            val motion = MaterialTheme.motionScheme
            AnimatedContent(
                state,
                transitionSpec = { motion.swap() },
                modifier = Modifier.fillMaxSize(),
                contentKey = { it.phase },
                label = "reader",
            ) { shown ->
                when {
                    shown.loading -> LoadingState("Loading chapter")
                    shown.failed ->
                        ChapterFailure(
                            model::load,
                            Modifier.fillMaxSize(),
                            retryTag = "reader-retry",
                        )
                    shown.pages.isEmpty() ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("No pages.")
                        }
                    else ->
                        key(shown.chapters.first(), shown.mode) {
                            val slots = remember(shown.chapters) { slots(shown.chapters) }
                            val latest by rememberUpdatedState(slots)
                            val opening = remember { slots.indexOf(shown.current, shown.page) }
                            val onSlot: suspend (Slot?) -> Unit = { slot ->
                                when (slot) {
                                    Slot.Previous -> model.crossBack()
                                    is Slot.Page -> model.visible(slot.chapter, slot.page)
                                    else -> Unit
                                }
                            }
                            val following =
                                @Composable { modifier: Modifier ->
                                    Following(shown, model::retryFollowing, modifier)
                                }
                            if (shown.mode == ReadingMode.LongStrip) {
                                val list =
                                    rememberLazyListState(initialFirstVisibleItemIndex = opening)
                                LaunchedEffect(list) {
                                    snapshotFlow {
                                            latest
                                                .getOrNull(list.firstVisibleItemIndex)
                                                .takeUnless {
                                                    it == Slot.Previous && list.canScrollBackward
                                                }
                                        }
                                        .collect { onSlot(it) }
                                }
                                DisposableEffect(list) {
                                    val scroll: suspend (Int) -> Unit = {
                                        list.scrollToItem(latest.indexOf(shown.current, it))
                                    }
                                    jump = scroll
                                    // Fading out, these pages may outlast the next ones' arrival.
                                    onDispose { if (jump === scroll) jump = null }
                                }
                                val zoom = remember { Zoom() }
                                DoubleTapTarget(zoom, zoomTarget)
                                BoxWithConstraints(
                                    Modifier.fillMaxSize()
                                        .zoomableStrip(zoom)
                                        .testTag("reader-strip")
                                ) {
                                    LazyColumn(
                                        state = list,
                                        modifier =
                                            Modifier.fillMaxSize()
                                                .zoomed(zoom)
                                                .testTag("reader-pages"),
                                    ) {
                                        items(slots.size, key = { slots[it].key }) { index ->
                                            when (val slot = slots[index]) {
                                                Slot.Previous ->
                                                    LoadingState(
                                                        "Loading the previous chapter",
                                                        Modifier.fillParentMaxHeight(),
                                                    )
                                                is Slot.Page ->
                                                    PageImage(
                                                        container,
                                                        slot.loaded.pages[slot.page],
                                                        lifecycle.isAtLeast(
                                                            Lifecycle.State.RESUMED
                                                        ),
                                                        stripViewport =
                                                            IntSize(
                                                                constraints.maxWidth,
                                                                constraints.maxHeight,
                                                            ),
                                                    ) {
                                                        model.shown(slot.loaded, slot.page)
                                                    }
                                                is Slot.Following ->
                                                    following(Modifier.fillParentMaxHeight())
                                            }
                                        }
                                    }
                                }
                            } else {
                                val pager =
                                    rememberPagerState(initialPage = opening) { latest.size }
                                LaunchedEffect(pager) {
                                    snapshotFlow { latest.getOrNull(pager.settledPage) }
                                        .collect { onSlot(it) }
                                }
                                DisposableEffect(pager) {
                                    val scroll: suspend (Int) -> Unit = {
                                        pager.scrollToPage(latest.indexOf(shown.current, it))
                                    }
                                    jump = scroll
                                    onDispose { if (jump === scroll) jump = null }
                                }
                                Box(
                                    Modifier.fillMaxSize()
                                        .testTag(
                                            if (shown.mode == ReadingMode.PagedRtl) "reader-rtl"
                                            else "reader-ltr"
                                        )
                                ) {
                                    HorizontalPager(
                                        state = pager,
                                        beyondViewportPageCount = 1,
                                        reverseLayout = shown.mode == ReadingMode.PagedRtl,
                                        key = { latest[it].key },
                                        modifier = Modifier.fillMaxSize().testTag("reader-pages"),
                                    ) { index ->
                                        when (val slot = latest[index]) {
                                            Slot.Previous ->
                                                LoadingState("Loading the previous chapter")
                                            is Slot.Page ->
                                                PageImage(
                                                    container,
                                                    slot.loaded.pages[slot.page],
                                                    pager.settledPage == index &&
                                                        lifecycle.isAtLeast(
                                                            Lifecycle.State.RESUMED
                                                        ),
                                                    zoomTarget = zoomTarget,
                                                ) {
                                                    model.shown(slot.loaded, slot.page)
                                                }
                                            is Slot.Following -> following(Modifier.fillMaxSize())
                                        }
                                    }
                                }
                            }
                        }
                }
            }
        }
        val motion = MaterialTheme.motionScheme
        val enter = motion.defaultEffectsSpec<IntOffset>()
        val exit = motion.fastEffectsSpec<IntOffset>()
        AnimatedVisibility(
            visible = controls,
            enter = slideInVertically(enter) { -it } + fadeIn(motion.defaultEffectsSpec()),
            exit = slideOutVertically(exit) { -it } + fadeOut(motion.fastEffectsSpec()),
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
                (if (strip) slideInHorizontally(enter) { it }
                else slideInVertically(enter) { it }) + fadeIn(motion.defaultEffectsSpec()),
            exit =
                (if (strip) slideOutHorizontally(exit) { it }
                else slideOutVertically(exit) { it }) + fadeOut(motion.fastEffectsSpec()),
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

private enum class Phase {
    Loading,
    Failed,
    Empty,
    Pages,
}

private val ReaderState.phase: Phase
    get() =
        when {
            loading -> Phase.Loading
            failed -> Phase.Failed
            pages.isEmpty() -> Phase.Empty
            else -> Phase.Pages
        }

/** What the strip or pager shows at one position. */
private sealed interface Slot {
    val key: Any

    /** Before the first chapter shown, when another precedes it. */
    data object Previous : Slot {
        override val key = "previous"
    }

    /** Page [page] of [loaded], the [chapter]th chapter shown. */
    data class Page(val chapter: Int, val loaded: LoadedChapter, val page: Int) : Slot {
        override val key
            get() = "page:${loaded.chapter.chapter.url}:$page"
    }

    /** After the last chapter shown. */
    data class Following(val after: LoadedChapter) : Slot {
        // Changes as a chapter loads, so its first page takes this place rather than follow it.
        override val key
            get() = "following:${after.chapter.chapter.url}"
    }
}

private fun slots(chapters: List<LoadedChapter>): List<Slot> = buildList {
    if (chapters.first().chapter.neighbor(false) != null) add(Slot.Previous)
    chapters.forEachIndexed { index, loaded ->
        loaded.pages.indices.forEach { add(Slot.Page(index, loaded, it)) }
    }
    add(Slot.Following(chapters.last()))
}

private fun List<Slot>.indexOf(chapter: Int, page: Int): Int = indexOfFirst {
    it is Slot.Page && it.chapter == chapter && it.page == page
}

/** The next chapter loading, a failure to load it with Retry, or a note that none follows. */
@Composable
private fun Following(state: ReaderState, onRetry: () -> Unit, modifier: Modifier) {
    when {
        state.chapters.last().chapter.neighbor(true) == null ->
            Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("No chapter follows.", Modifier.testTag("reader-end"))
            }
        state.followingFailed ->
            ChapterFailure(onRetry, modifier.fillMaxWidth(), retryTag = "reader-following-retry")
        else -> LoadingState("Loading the next chapter", modifier)
    }
}

@Composable
private fun ChapterFailure(onRetry: () -> Unit, modifier: Modifier, retryTag: String) {
    Column(
        modifier,
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Pages did not load.")
        PillButton("Retry", onRetry, modifier = Modifier.testTag(retryTag))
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PageImage(
    container: AppContainer,
    page: ReaderPage,
    active: Boolean,
    stripViewport: IntSize? = null,
    zoomTarget: MutableState<Zoom?>? = null,
    onShown: () -> Unit,
) {
    val stripWidth = stripViewport?.width
    var ratio by remember(page) { mutableStateOf(container.pageRatios[page.cacheKey]) }
    fun sized(value: Float) {
        ratio = value
        container.pageRatios.put(page.cacheKey, value)
    }
    if (stripWidth != null && ratio == null) {
        LaunchedEffect(page) {
            val header =
                withContext(container.work) { page.cachedRatio(container.images.diskCache) }
            if (ratio == null && header != null) sized(header)
        }
    }
    var success by remember(page) { mutableStateOf(false) }
    var failed by remember(page) { mutableStateOf(false) }
    var attempt by remember(page) { mutableIntStateOf(0) }
    var visible by remember(page) { mutableStateOf(false) }
    var feedbackOffset by remember(page) { mutableIntStateOf(0) }
    LaunchedEffect(success, visible, active) { if (success && visible && active) onShown() }
    // A strip zooms whole; a page zooms alone, and only while it is the page shown.
    val zoom = remember(page) { Zoom() }
    LaunchedEffect(zoom, active) { if (!active) zoom.reset() }
    if (active && zoomTarget != null) DoubleTapTarget(zoom, zoomTarget)
    Box(
        (if (stripViewport != null)
                Modifier.fillMaxWidth().aspectRatio(stripViewport.layoutRatio(ratio))
            else Modifier.fillMaxSize().zoomablePage(zoom).zoomed(zoom))
            .testTag("reader-image-${page.index}")
            .onGloballyPositioned {
                val bounds = it.boundsInWindow()
                visible = bounds.width > 0 && bounds.height > 0
                if (stripViewport != null && visible && !success) {
                    // Center loading and Retry in the part of a tall placeholder on screen.
                    feedbackOffset =
                        (it.windowToLocal(bounds.center).y - it.size.height / 2f).roundToInt()
                }
            }
    ) {
        key(attempt) {
            val request =
                remember(page, attempt, stripWidth) {
                    ImageRequest.Builder(container.context)
                        .data(page)
                        .crossfade(false)
                        .apply {
                            if (stripWidth != null) {
                                // Fit the width, not the placeholder or Coil's 4096 px limit.
                                size(Size(Dimension(stripWidth), Dimension.Undefined))
                                precision(Precision.INEXACT)
                                maxBitmapSize(
                                    Size(stripWidth, MaxPageBytes / BytesPerPixel / stripWidth)
                                )
                                // A hardware bitmap cannot outgrow the GPU's texture size.
                                allowHardware(false)
                                inBands()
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
                    val image = it.result.image
                    if (image.width > 0 && image.height > 0)
                        sized(image.width.toFloat() / image.height)
                },
                onError = {
                    success = false
                    failed = true
                },
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
        val feedback = Modifier.align(Alignment.Center).offset { IntOffset(0, feedbackOffset) }
        if (!success && !failed) InlineLoading(null, feedback)
        if (failed) {
            Column(
                feedback,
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

/** Both the header and the decoded image can imply a height Compose can't pack at this width. */
private fun IntSize.layoutRatio(ratio: Float?): Float {
    if (ratio != null) {
        val rows = (width / ratio).roundToInt()
        if (
            rows > 0 && Constraints.fitPrioritizingWidth(width, width, rows, rows).minHeight == rows
        )
            return ratio
    }
    return width.coerceAtLeast(1).toFloat() / height.coerceAtLeast(1)
}

// Splitting a page into bands briefly holds it twice.
private const val MaxPageBytes = 100 * 1024 * 1024
private const val BytesPerPixel = 4

/** Makes [zoom] the one a double tap toggles while composed. */
@Composable
private fun DoubleTapTarget(zoom: Zoom, target: MutableState<Zoom?>) {
    DisposableEffect(zoom, target) {
        target.value = zoom
        onDispose { if (target.value === zoom) target.value = null }
    }
}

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
