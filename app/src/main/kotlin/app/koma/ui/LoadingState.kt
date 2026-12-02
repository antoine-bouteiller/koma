package app.koma.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LoadingIndicatorDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * How long a wait lasts before its indicator shows; shorter waits, mostly local reads, show none.
 */
internal const val LoaderDelayMillis = 150L

/** A screen waiting on its first content: the expressive loading indicator, centered. */
@Composable
fun LoadingState(label: String, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxSize().semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        DelayedIndicator(Modifier.size(64.dp))
    }
}

/** A wait inside content: the loading indicator at its own size, its room kept while it waits. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun InlineLoading(label: String?, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(LoadingIndicatorDefaults.ContainerWidth, LoadingIndicatorDefaults.ContainerHeight)
            .semantics { if (label != null) contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        DelayedIndicator(Modifier)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DelayedIndicator(modifier: Modifier) {
    val shown = remember { MutableTransitionState(false) }
    LaunchedEffect(shown) {
        delay(LoaderDelayMillis)
        shown.targetState = true
    }
    AnimatedVisibility(shown, enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec())) {
        LoadingIndicator(modifier)
    }
}
