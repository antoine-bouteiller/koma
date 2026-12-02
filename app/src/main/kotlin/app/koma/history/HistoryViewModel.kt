package app.koma.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.insertSeparators
import androidx.paging.map
import app.koma.AppContainer
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class HistoryTime(val now: Instant, val zone: ZoneId)

@OptIn(ExperimentalCoroutinesApi::class)
internal class HistoryViewModel(container: AppContainer) : ViewModel() {
    private val tick = MutableStateFlow(HistoryTime(container.clock.instant(), container.zone()))
    val time = tick.asStateFlow()
    val backend: String = container.account.backendName

    // Start a new presentation on a zone change. The stored runs are not regrouped until a pull.
    val history: Flow<PagingData<HistoryItem>> =
        time
            .map { it.zone }
            .distinctUntilChanged()
            .flatMapLatest { zone ->
                container.history.history().map { page ->
                    page
                        .map { read ->
                            val at = Instant.ofEpochMilli(read.at)
                            HistoryItem.Chapters(read, at.atZone(zone).toLocalDate(), at)
                        }
                        .insertSeparators { before, after ->
                            if (after != null && before?.date != after.date) {
                                HistoryItem.Day(after.date, after.at)
                            } else null
                        }
                }
            }
            .cachedIn(viewModelScope)

    init {
        viewModelScope.launch {
            while (true) {
                delay(60_000)
                tick.value = HistoryTime(container.clock.instant(), container.zone())
            }
        }
    }
}
