package app.koma.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.koma.data.DownloadKey
import app.koma.data.DownloadRepository
import app.koma.data.DownloadSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The Downloads page: the queue and the settings, both kept on the device. */
class DownloadsViewModel(
    private val downloads: DownloadRepository,
    private val work: CoroutineDispatcher,
) : ViewModel() {
    private val draft = MutableStateFlow<String?>(null)
    private var countWrite: Job? = null

    /** Null until the stored settings and queue are read. */
    val page: StateFlow<DownloadsPage?> =
        combine(
                downloads.settings(),
                downloads.entries(),
                downloads.activeProgress,
                draft,
                ::downloadsPage,
            )
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)

    fun setAutoDeleteOnRead(on: Boolean) {
        update { it.copy(autoDeleteOnRead = on) }
    }

    fun setAutoDownloadNew(on: Boolean) {
        update { it.copy(autoDownloadNew = on) }
    }

    /** Stores [text] when it is empty (off) or a positive count; else only reports it. */
    fun setNextCount(text: String) {
        draft.value = text
        val count = nextCount(text)
        if (count.isSuccess) {
            countWrite?.cancel()
            countWrite = update { it.copy(autoDownloadNext = count.getOrNull()) }
        }
    }

    private fun update(change: (DownloadSettings) -> DownloadSettings) =
        viewModelScope.launch(work) { downloads.updateSettings(change) }

    /** Stops [attempt], which no later transfer replaces. */
    fun cancel(attempt: String) {
        viewModelScope.launch(work) { downloads.cancelAttempt(attempt) }
    }

    fun remove(key: DownloadKey) {
        viewModelScope.launch(work) { downloads.remove(key) }
    }

    fun retry(key: DownloadKey) {
        viewModelScope.launch(work) { downloads.retry(key) }
    }

    fun moveUp(key: DownloadKey) {
        val waiting = page.value?.waiting?.map { it.download.key } ?: return
        val at = waiting.indexOf(key)
        if (at > 0) viewModelScope.launch(work) { downloads.moveBefore(key, waiting[at - 1]) }
    }

    fun moveDown(key: DownloadKey) {
        val waiting = page.value?.waiting?.map { it.download.key } ?: return
        val at = waiting.indexOf(key)
        if (at in 0 until waiting.lastIndex) {
            viewModelScope.launch(work) { downloads.moveBefore(key, waiting.getOrNull(at + 2)) }
        }
    }
}
