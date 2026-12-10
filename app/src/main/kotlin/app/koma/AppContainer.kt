package app.koma

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.LruCache
import app.cash.sqldelight.db.SqlDriver
import app.koma.data.AccountRepository
import app.koma.data.AutoUpdate
import app.koma.data.AutoUpdatePreferences
import app.koma.data.Backend
import app.koma.data.ChapterDownloadProgress
import app.koma.data.DiscoverRepository
import app.koma.data.DownloadRepository
import app.koma.data.HistoryRepository
import app.koma.data.KomaDatabase
import app.koma.data.LibraryRepository
import app.koma.data.LibraryUpdater
import app.koma.data.MediaRef
import app.koma.data.MediaRepository
import app.koma.data.ReaderRepository
import app.koma.data.SourceRepository
import app.koma.data.Store
import app.koma.source.CatalogSource
import app.koma.ui.theme.ThemePreferences
import coil3.ImageLoader
import eu.kanade.tachiyomi.network.NetworkHelper
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.ZoneId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addFactory

/** [set] and [delete] throw an IOException when the change did not reach disk. */
interface SecretStore {
    fun get(key: String): String?

    fun set(key: String, value: String)

    fun delete(key: String)
}

/** Plain values that outlive the process and the signed-in session. */
interface PreferenceStore {
    fun get(key: String): String?

    fun set(key: String, value: String)
}

/** What Android lets Koma do in the background, and the system settings that change it. */
interface Permissions {
    fun notificationsEnabled(): Boolean

    fun batteryOptimizationDisabled(): Boolean

    /** Opens Android's notification settings for Koma. */
    fun enableNotifications()

    /** Asks Android to stop optimizing Koma's battery use. */
    fun disableBatteryOptimization()
}

fun interface AuthBrowser {
    /** Opens [url] and answers the [redirect] it comes back to, or null when cancelled. */
    suspend fun open(url: String, redirect: String): Uri?
}

class AppContainer(
    val context: Context,
    val http: OkHttpClient,
    val images: ImageLoader,
    driver: SqlDriver,
    backend: Backend,
    /** The sources chapters come from, in the order binding tries them. */
    sources: List<CatalogSource>,
    preferences: PreferenceStore,
    val permissions: Permissions,
    val clock: Clock,
    val zone: () -> ZoneId,
    val installedVersion: String,
    /** Hands a downloaded APK to Android's installer, which asks the user to install it. */
    val installApk: (File) -> Unit,
    /**
     * Runs [LibraryUpdater.refresh] in the background, showing each step's progress and then the
     * chapters found and the titles no source bound, unless it already runs.
     */
    val startLibraryUpdate: () -> Unit,
    /**
     * Schedules the library update to start on its own as the settings say, or stops it when they
     * turn it off. A due start waits until the device meets their restrictions.
     */
    scheduleLibraryUpdate: (AutoUpdate) -> Unit,
    private val scheduleOutbox: () -> Unit = {},
    /**
     * Runs the blocking network and database work. Tests pass the main dispatcher, which Compose's
     * idling waits for.
     */
    val work: CoroutineDispatcher = Dispatchers.IO,
    scheduleChapterDownloads: () -> Unit = {},
    downloadDirectory: File = context.filesDir.resolve("downloads"),
) {
    internal val downloadNotifications: DownloadNotifications
        get() = (context.applicationContext as KomaApplication).downloadNotifications

    private val store = Store(KomaDatabase(driver), work)
    internal val accountGeneration: Int
        get() = store.generation

    private val outbox = CoroutineScope(SupervisorJob() + work)
    val media = MediaRepository(store, backend)
    val history = HistoryRepository(store, backend, media, zone, work)
    val library =
        LibraryRepository(store, backend, media, clock, work, zone, history::syncNewer, ::queued)
    val account = AccountRepository(store, backend)
    internal val discover = DiscoverRepository(store, backend, preferences, clock, work)
    val downloads =
        DownloadRepository(
            store,
            downloadDirectory,
            { id -> sources.firstOrNull { it.source.id == id }?.source },
            scheduleChapterDownloads,
        )
    val sources = SourceRepository(store, sources, clock, downloads)
    val reader = ReaderRepository(store, backend, media, clock, library, this.sources, downloads)
    internal val pageRatios = LruCache<String, Float>(256)
    val updater = LibraryUpdater(store, library, history, media, this.sources, clock)
    val theme = ThemePreferences(preferences)
    val autoUpdate = AutoUpdatePreferences(preferences, scheduleLibraryUpdate)

    private fun queued(ref: MediaRef) {
        scheduleOutbox()
        outbox.launch { flushOutbox(ref) }
    }

    suspend fun flushOutbox(only: MediaRef? = null): Boolean =
        try {
            library.flush(only)
            true
        } catch (_: IOException) {
            account.pendingWrites.first() == 0
        }

    /** Runs the queue with an optional platform observer for the life of this worker. */
    internal suspend fun runChapterDownloads(
        connected: () -> Boolean = { true },
        observe: (suspend (ChapterDownloadProgress?) -> Unit)? = null,
    ): Boolean =
        withContext(work) {
            val reporting = observe?.let {
                launch(start = CoroutineStart.UNDISPATCHED) { downloads.activeProgress.collect(it) }
            }
            try {
                downloads.drain(connected)
            } finally {
                if (reporting != null)
                    withContext(NonCancellable) {
                        reporting.cancelAndJoin()
                        observe(null)
                    }
            }
        }

    init {
        // What Mihon's app provides its extensions. Factories, so the latest container's win.
        val application = context.applicationContext as Application
        val network = NetworkHelper(http)
        val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
        Injekt.addFactory<Application> { application }
        Injekt.addFactory { network }
        Injekt.addFactory { json }
    }
}
