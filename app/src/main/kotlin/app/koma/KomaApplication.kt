package app.koma

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.sqlite.db.SupportSQLiteDatabase
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.koma.auth.CustomTabBrowser
import app.koma.auth.KeystoreSecretStore
import app.koma.data.KomaDatabase
import app.koma.data.httpClient
import app.koma.data.mangabaka.MangaBakaBackend
import app.koma.reader.BandedDecoder
import app.koma.reader.BundledImageDecoder
import app.koma.reader.SourcePageFetcher
import app.koma.reader.SourcePageKeyer
import app.koma.source.sources
import coil3.ImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.serviceLoaderEnabled
import java.io.File
import java.time.Clock
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class KomaApplication : Application() {
    val browser = CustomTabBrowser()
    internal lateinit var downloadNotifications: DownloadNotifications
        private set

    override fun onCreate() {
        super.onCreate()
        downloadNotifications = DownloadNotifications(this)
        val downloads = container.downloads
        CoroutineScope(Dispatchers.IO).launch { downloads.reconcileOnLaunch() }
    }

    val container: AppContainer by lazy {
        val http = httpClient()
        val clock = Clock.systemUTC()
        AppContainer(
            context = this,
            http = http,
            images =
                ImageLoader.Builder(this)
                    .serviceLoaderEnabled(false)
                    .crossfade(true)
                    .components {
                        add(BandedDecoder.Factory())
                        add(SourcePageKeyer())
                        add(SourcePageFetcher.Factory())
                        add(OkHttpNetworkFetcherFactory(callFactory = { http }))
                        add(BundledImageDecoder.Factory())
                    }
                    .build(),
            driver = openKomaDriver(this),
            backend = MangaBakaBackend(http, KeystoreSecretStore(this), browser, clock),
            sources = sources(),
            preferences = SharedPreferenceStore(this),
            permissions = AndroidPermissions(this),
            clock = clock,
            zone = { ZoneId.systemDefault() },
            installedVersion = BuildConfig.VERSION_NAME,
            installApk = { apk ->
                val uri = FileProvider.getUriForFile(this, "$packageName.update", apk)
                startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
                        )
                )
            },
            startLibraryUpdate = { LibraryUpdateWorker.start(this) },
            scheduleLibraryUpdate = { LibraryUpdateWorker.schedule(this, it) },
            scheduleOutbox = { OutboxWorker.schedule(this) },
            scheduleChapterDownloads = { ChapterDownloadWorker.schedule(this) },
        )
    }
}

internal const val DATABASE = "koma.db"

internal fun openKomaDriver(
    context: Context,
    directory: File = context.getDatabasePath(DATABASE).parentFile!!,
): SqlDriver =
    AndroidSqliteDriver(
        KomaDatabase.Schema,
        context,
        File(directory, DATABASE).absolutePath,
        callback =
            object : AndroidSqliteDriver.Callback(KomaDatabase.Schema) {
                override fun onConfigure(db: SupportSQLiteDatabase) {
                    db.setForeignKeyConstraintsEnabled(true)
                }
            },
    )
