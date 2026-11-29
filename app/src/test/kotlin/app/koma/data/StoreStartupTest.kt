package app.koma.data

import android.database.sqlite.SQLiteDatabase
import app.cash.sqldelight.db.QueryResult
import app.koma.openKomaDriver
import app.koma.testing.AppHarness
import app.koma.testing.BATCH
import app.koma.testing.CHANGES
import app.koma.testing.batch
import app.koma.testing.changes
import app.koma.testing.series
import app.koma.testing.upsert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class StoreStartupTest {
    @get:Rule val app = AppHarness()

    @Test
    fun `first launch creates koma db at version one and reads the full library`() {
        val database = app.database.resolveSibling("koma.db")
        app.signedIn()
        app.network.answer(CHANGES, 200, changes("c2", false, upsert(2, "reading")))
        app.network.answer(BATCH, 200, batch(series(2, "Vagabond")))
        app.launch()
        app.text("manga-2", "Vagabond")
        assertTrue(database.isFile)
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(1, it.version)
        }
        assertEquals(listOf("$CHANGES?limit=1000"), app.network.requested(CHANGES))
    }

    @Test
    fun `the store enforces foreign keys`() {
        val driver = openKomaDriver(RuntimeEnvironment.getApplication(), app.database.parentFile!!)
        val enabled =
            driver
                .executeQuery(
                    null,
                    "PRAGMA foreign_keys",
                    {
                        it.next()
                        QueryResult.Value(it.getLong(0))
                    },
                    0,
                )
                .value
        driver.close()
        assertEquals(1L, enabled)
        assertTrue(app.database.exists())
    }
}
