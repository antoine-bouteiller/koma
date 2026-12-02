package app.koma.ui

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.Alignment

/**
 * One place changing state: the new content fades in as the old fades out faster. With [resize],
 * the place eases to the new content's size; else it takes it at once.
 */
fun MotionScheme.swap(resize: Boolean = false): ContentTransform =
    ContentTransform(
        fadeIn(defaultEffectsSpec()),
        fadeOut(fastEffectsSpec()),
        sizeTransform = if (resize) SizeTransform { _, _ -> defaultSpatialSpec() } else null,
    )

/** Content joining a column: unfolds from its top and fades in. */
fun MotionScheme.unfold(): EnterTransition =
    expandVertically(defaultSpatialSpec(), Alignment.Top) + fadeIn(defaultEffectsSpec())

/** Content leaving a column: folds to its top and fades out. */
fun MotionScheme.fold(): ExitTransition =
    shrinkVertically(fastSpatialSpec(), Alignment.Top) + fadeOut(fastEffectsSpec())
