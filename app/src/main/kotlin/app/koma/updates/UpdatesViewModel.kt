package app.koma.updates

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.cachedIn
import app.koma.AppContainer
import app.koma.ui.formatAgo
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private data class Tick(val now: Instant, val zone: ZoneId)

internal class UpdatesViewModel(private val container: AppContainer) : ViewModel() {
    private val tick = MutableStateFlow(Tick(container.clock.instant(), container.zone()))

    val items =
        container.library.newChapters().cachedIn(viewModelScope).combine(
            tick.map { it.zone }.distinctUntilChanged()
        ) { chapters, zone ->
            chapters.withDayHeaders(zone)
        }

    val time =
        combine(container.updater.lastUpdated, tick) { lastUpdated, t ->
                UpdatesTime(
                    t.now,
                    t.zone,
                    lastUpdated?.let { formatAgo(it, t.now, t.zone, Locale.getDefault()) },
                )
            }
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                UpdatesTime(tick.value.now, tick.value.zone, null),
            )

    init {
        viewModelScope.launch {
            while (true) {
                delay(60_000)
                tick.value = Tick(container.clock.instant(), container.zone())
            }
        }
    }
}
