package app.koma.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.koma.AppContainer
import kotlinx.coroutines.flow.SharingCommand
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class LibraryViewModel(private val container: AppContainer) : ViewModel() {
    private var openedFor: Int? = null

    val backend: String = container.account.backendName

    // Keep shelves ready for back navigation, but never replay them into the next account.
    private val whileVisible = SharingStarted { subscribers ->
        combine(subscribers, container.account.sessions) { count, session ->
            when {
                !session.signedIn -> SharingCommand.STOP_AND_RESET_REPLAY_CACHE
                count == 0 -> SharingCommand.STOP
                else -> SharingCommand.START
            }
        }
    }

    val state: StateFlow<LibraryState> =
        combine(
                container.library.library,
                container.library.badges,
                container.updater.syncing,
                container.updater.syncFailed,
            ) { library, badges, syncing, failed ->
                libraryState(library, badges, syncing, failed)
            }
            .stateIn(viewModelScope, whileVisible, LibraryState.Loading)

    /**
     * Starts the library update, which syncs the library first, when it first shows after a sign-in
     * in this process, or while it was never synced. Otherwise it waits for [refresh].
     */
    fun open() {
        val session = container.account.signIns
        if (openedFor == session) return
        openedFor = session
        viewModelScope.launch(container.work) {
            if (session > 0 || !container.library.synced()) container.startLibraryUpdate()
        }
    }

    fun refresh() = container.startLibraryUpdate()
}
