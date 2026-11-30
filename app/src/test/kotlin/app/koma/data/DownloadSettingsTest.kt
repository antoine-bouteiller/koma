package app.koma.data

import app.koma.openKomaDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DownloadSettingsTest {
    @get:Rule val folder = TemporaryFolder()

    private suspend fun withQueue(run: suspend (DownloadRepository, Store) -> Unit) {
        openKomaDriver(RuntimeEnvironment.getApplication(), folder.root).use { driver ->
            val store = Store(KomaDatabase(driver), Dispatchers.IO)
            run(DownloadRepository(store, folder.root.resolve("downloads"), { null }) {}, store)
        }
    }

    @Test
    fun `settings start off, change one at a time, and survive a restart and a sign-out`() =
        runBlocking {
            withQueue { downloads, store ->
                assertEquals(DownloadSettings(), downloads.settings().first())

                downloads.updateSettings { it.copy(autoDownloadNew = true) }
                downloads.updateSettings { it.copy(autoDownloadNext = Int.MAX_VALUE) }
                downloads.updateSettings { it.copy(autoDeleteOnRead = true) }
                downloads.enqueue(listOf(DownloadRequest(DownloadKey(77, "m", "c"), "T", "C")))
                store.clearUserData()
            }
            withQueue { downloads, _ ->
                assertEquals(
                    DownloadSettings(true, true, Int.MAX_VALUE),
                    downloads.settings().first(),
                )
                assertEquals(1, downloads.entries().first().size)

                downloads.updateSettings { it.copy(autoDownloadNext = null) }
                assertEquals(DownloadSettings(true, true, null), downloads.settings().first())
            }
        }

    @Test
    fun `a count that is not positive is refused and keeps the stored setting`() = runBlocking {
        withQueue { downloads, _ ->
            downloads.updateSettings { it.copy(autoDownloadNext = 3) }
            for (count in listOf(0, -1)) {
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { downloads.updateSettings { it.copy(autoDownloadNext = count) } }
                }
            }
            assertEquals(3, downloads.settings().first().autoDownloadNext)
        }
    }
}
