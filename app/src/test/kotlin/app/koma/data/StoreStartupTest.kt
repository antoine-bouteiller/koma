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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class StoreStartupTest {
    @get:Rule val app = AppHarness()

    private fun SQLiteDatabase.createLegacyHistory() {
        execSQL(
            "CREATE TABLE history_row (backend TEXT NOT NULL, id TEXT NOT NULL," +
                " media_id TEXT NOT NULL, local INTEGER NOT NULL DEFAULT 0, to_chapter REAL NOT NULL," +
                " PRIMARY KEY (backend, id))"
        )
    }

    private fun assertLocalHistoryLookup(db: SQLiteDatabase) {
        db.rawQuery(
                "EXPLAIN QUERY PLAN DELETE FROM history_row WHERE backend = ? AND media_id = ?" +
                    " AND local = 1 AND (? IS NULL OR to_chapter <= ?)",
                arrayOf("MangaBaka", "2", "3", "3"),
            )
            .use { plan ->
                assertTrue(plan.moveToFirst())
                val detail = plan.getString(plan.getColumnIndexOrThrow("detail"))
                assertTrue(detail, detail.contains("backend=? AND media_id=?"))
            }
    }

    @Test
    fun `first launch creates the store and reads the full library`() {
        val database = app.database.resolveSibling("koma.db")
        app.signedIn()
        app.network.answer(CHANGES, 200, changes("c2", false, upsert(2, "reading")))
        app.network.answer(BATCH, 200, batch(series(2, "Vagabond")))
        app.launch()
        app.text("manga-2", "Vagabond")
        assertTrue(database.isFile)
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertLocalHistoryLookup(it)
            assertEquals(6, it.version)
        }
        assertEquals(listOf("$CHANGES?limit=1000"), app.network.requested(CHANGES))
    }

    @Test
    fun `opening a version one database adds downloads and preserves the sync cursor`() {
        SQLiteDatabase.openOrCreateDatabase(app.database, null).use { db ->
            db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.execSQL("INSERT INTO meta VALUES ('library-cursor', 'before-upgrade')")
            db.createLegacyHistory()
            db.version = 1
        }
        val driver = openKomaDriver(RuntimeEnvironment.getApplication(), app.database.parentFile!!)
        driver.use {
            val db = KomaDatabase(driver)
            assertEquals(
                "before-upgrade",
                db.metaQueries.value("library-cursor").executeAsOne(),
            )
            assertNull(db.downloadQueries.settings().executeAsOneOrNull())
        }
        SQLiteDatabase.openDatabase(app.database.path, null, SQLiteDatabase.OPEN_READONLY).use { db
            ->
            assertEquals(6, db.version)
            db.rawQuery("SELECT count(*) FROM download", null).use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(0, rows.getInt(0))
            }
        }
    }

    @Test
    fun `opening a version two database adds the feed cache and keeps its data`() {
        SQLiteDatabase.openOrCreateDatabase(app.database, null).use { db ->
            db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.execSQL("INSERT INTO meta VALUES ('library-cursor', 'before-upgrade')")
            db.execSQL(
                "CREATE TABLE download_settings (id INTEGER PRIMARY KEY CHECK (id = 1)," +
                    " auto_delete_on_read INTEGER NOT NULL, auto_download_new INTEGER NOT NULL," +
                    " auto_download_next INTEGER)"
            )
            db.execSQL("INSERT INTO download_settings VALUES (1, 1, 0, 3)")
            db.createLegacyHistory()
            db.version = 2
        }
        val driver = openKomaDriver(RuntimeEnvironment.getApplication(), app.database.parentFile!!)
        driver.use {
            val db = KomaDatabase(driver)
            assertEquals("before-upgrade", db.metaQueries.value("library-cursor").executeAsOne())
            assertEquals(3L, db.downloadQueries.settings().executeAsOne().auto_download_next)
        }
        SQLiteDatabase.openDatabase(app.database.path, null, SQLiteDatabase.OPEN_READONLY).use { db
            ->
            assertLocalHistoryLookup(db)
            assertEquals(6, db.version)
            db.rawQuery("SELECT count(*) FROM cache", null).use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(0, rows.getInt(0))
            }
        }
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
