package app.koma.ui

import androidx.annotation.DrawableRes
import app.koma.R
import app.koma.data.ListStatus

data class LibraryStatus(val status: ListStatus, val label: String, @DrawableRes val icon: Int)

internal val LIBRARY_STATUSES =
    listOf(
        LibraryStatus(ListStatus.Reading, "Reading", R.drawable.ic_book),
        LibraryStatus(ListStatus.Rereading, "Rereading", R.drawable.ic_refresh),
        LibraryStatus(ListStatus.Planning, "Plan to read", R.drawable.ic_bookmark),
        LibraryStatus(ListStatus.Considering, "Considering", R.drawable.ic_lightbulb),
        LibraryStatus(ListStatus.Completed, "Completed", R.drawable.ic_done_all),
        LibraryStatus(ListStatus.Paused, "Paused", R.drawable.ic_pause),
        LibraryStatus(ListStatus.Dropped, "Dropped", R.drawable.ic_block),
    )
