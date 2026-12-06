package cn.walkpaint

import android.app.Application
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Data-safety guards for [FootprintDatabase]. These run under `testDebugUnitTest`, so a schema change
 * that would strand an installed phone's history fails on the host machine instead of on a device.
 *
 * Two independent checks per upgrade path:
 *  1. the migrated schema is identical to a fresh install — a forgotten index or a dropped
 *     `NOT NULL DEFAULT` shows up here, and `schema/footprints-v3.sql` is the reviewed contract;
 *  2. every pre-existing trip, point and painted interval still reads back unchanged.
 *
 * Fixtures are the real historical DDL, not the current one: v1 (trips/points only), v2 (+roads),
 * v3 (+recording_cursor). Issue #107 raises the version to 4; that change must extend this file,
 * update the golden dump and add a migration — otherwise [FootprintDatabase.onUpgrade] fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DatabaseMigrationTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun deleteInstalledDatabase() { databaseFile().delete() }
    @After fun removeTestDatabase() { databaseFile().delete() }

    private fun databaseFile() = context.getDatabasePath(FootprintDatabase.DATABASE_NAME)

    /** The exact statements a vN install left on disk, copied from the commits that introduced them. */
    private fun historicalSchema(version: Int): List<String> = buildList {
        add("CREATE TABLE trips (id TEXT PRIMARY KEY, started INTEGER NOT NULL, demo INTEGER NOT NULL DEFAULT 0)")
        add("CREATE TABLE points (id INTEGER PRIMARY KEY AUTOINCREMENT, trip_id TEXT NOT NULL REFERENCES trips(id) ON DELETE CASCADE, lat REAL NOT NULL, lon REAL NOT NULL, time INTEGER NOT NULL, accuracy REAL NOT NULL, segment INTEGER NOT NULL DEFAULT 0)")
        add("CREATE INDEX idx_trip_time ON points(trip_id,time,id)")
        add("CREATE INDEX idx_points_time ON points(time)")
        if (version >= 2) {
            add("CREATE TABLE roads (id TEXT PRIMARY KEY, osm_id INTEGER UNIQUE NOT NULL, geometry TEXT NOT NULL, source TEXT NOT NULL, name TEXT NOT NULL, osm_version INTEGER NOT NULL, highway TEXT NOT NULL)")
            add("CREATE TABLE coverage (road_id TEXT NOT NULL REFERENCES roads(id) ON DELETE CASCADE, start REAL NOT NULL, end REAL NOT NULL, PRIMARY KEY(road_id,start), CHECK(start>=0 AND end>start))")
            add("CREATE TABLE road_matches (point_id INTEGER PRIMARY KEY REFERENCES points(id) ON DELETE CASCADE, matched INTEGER NOT NULL)")
        }
    }

    private fun installHistorical(version: Int, seed: SQLiteDatabase.() -> Unit = {}) {
        val file = databaseFile()
        file.parentFile?.mkdirs()
        file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            historicalSchema(version).forEach(db::execSQL)
            db.seed()
            db.execSQL("PRAGMA user_version = $version")
        }
    }

    /** Opens the real helper against whatever is on disk, which is where onCreate/onUpgrade runs. */
    private fun openDatabase(): SQLiteDatabase = FootprintDatabase(context).readableDatabase

    /** Normalised `sqlite_master` dump: what the database actually contains. `IF NOT EXISTS` is
     *  stripped so a hand-written fixture and `onCreate` compare as equals, and the framework's
     *  own `android_metadata` is excluded because this app never declares it. */
    private fun schemaOf(db: SQLiteDatabase): List<String> = db.rawQuery(
        "SELECT type,name,sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' AND name!='android_metadata' ORDER BY type,name", null
    ).use { c ->
        buildList { while (c.moveToNext()) add("${c.getString(0)} ${c.getString(1)}: ${normalise(c.getString(2))}") }
    }

    private fun normalise(sql: String?): String =
        (sql ?: "NULL").replace("IF NOT EXISTS ", "").replace(Regex("\\s+"), " ").trim()

    private fun currentSchema(): List<String> =
        schemaOf(openDatabase()).also { databaseFile().delete() }

    private fun golden(): List<String> {
        val path = FootprintDatabase.GOLDEN_SCHEMA
        val text = javaClass.classLoader?.getResourceAsStream(path)?.bufferedReader()?.readText()
            ?: throw AssertionError(
                "缺少 schema 契约文件 $path。用下面这份实测输出建立它：\n" +
                    currentSchema().joinToString("\n")
            )
        return text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    }

    private fun read(sql: String, args: Array<String>? = null): List<String> =
        openDatabase().rawQuery(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { i ->
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> "NULL"
                        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i).toString()
                        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i).toString()
                        else -> c.getString(i)
                    }
                })
            }
        }

    @Test fun freshInstallMatchesTheGoldenSchemaContract() {
        assertEquals(golden(), currentSchema())
    }

    @Test fun version1UpgradeProducesExactlyTheFreshSchema() {
        installHistorical(1)
        assertEquals(golden(), schemaOf(openDatabase()).also { databaseFile().delete() })
    }

    @Test fun version2UpgradeProducesExactlyTheFreshSchema() {
        installHistorical(2)
        assertEquals(golden(), schemaOf(openDatabase()).also { databaseFile().delete() })
    }

    @Test fun version1UpgradeKeepsEveryTripAndPointValue() {
        installHistorical(1) {
            execSQL("INSERT INTO trips(id,started,demo) VALUES('demo',1500,1)")
            execSQL("INSERT INTO trips(id,started,demo) VALUES('real',1000,0)")
            execSQL("INSERT INTO points(id,trip_id,lat,lon,time,accuracy,segment) VALUES(1,'real',31.2304,121.4737,1100,4.5,0)")
            execSQL("INSERT INTO points(id,trip_id,lat,lon,time,accuracy,segment) VALUES(2,'real',31.2310,121.4740,1200,6.25,1)")
            execSQL("INSERT INTO points(id,trip_id,lat,lon,time,accuracy,segment) VALUES(3,'demo',31.3000,121.5000,1600,3.0,0)")
        }
        assertEquals(listOf("demo|1500|1", "real|1000|0"), read("SELECT id,started,demo FROM trips ORDER BY id"))
        assertEquals(
            listOf(
                "1|real|31.2304|121.4737|1100|4.5|0",
                "2|real|31.231|121.474|1200|6.25|1",
                "3|demo|31.3|121.5|1600|3.0|0"
            ),
            read("SELECT id,trip_id,lat,lon,time,accuracy,segment FROM points ORDER BY id")
        )
    }

    @Test fun version2UpgradeKeepsPaintedRoadCoverage() {
        installHistorical(2) {
            execSQL("INSERT INTO trips(id,started,demo) VALUES('real',1000,0)")
            execSQL("INSERT INTO points(id,trip_id,lat,lon,time,accuracy,segment) VALUES(1,'real',31.0,121.0,1100,5.0,0)")
            execSQL("INSERT INTO roads(id,osm_id,geometry,source,name,osm_version,highway) VALUES('r1',42,'[[121.0,31.0],[121.1,31.1]]','osm','测试路',7,'residential')")
            execSQL("INSERT INTO coverage(road_id,start,end) VALUES('r1',0.0,0.35)")
            execSQL("INSERT INTO road_matches(point_id,matched) VALUES(1,1)")
        }
        assertEquals(listOf("r1|42|0.35"), read("SELECT id,osm_id,end FROM coverage JOIN roads ON roads.id=coverage.road_id"))
        assertEquals(listOf("1|1"), read("SELECT point_id,matched FROM road_matches"))
        assertEquals(listOf("1"), read("SELECT COUNT(*) FROM sqlite_master WHERE name='recording_cursor'"))
    }

    @Test fun cursorSeedsAtLatestRealPointAndIgnoresDemoTrips() {
        installHistorical(1) {
            execSQL("INSERT INTO trips(id,started,demo) VALUES('real',1000,0)")
            execSQL("INSERT INTO trips(id,started,demo) VALUES('demo',1500,1)")
            execSQL("INSERT INTO points(id,trip_id,lat,lon,time,accuracy,segment) VALUES(1,'real',31.0,121.0,1100,5.0,0)")
            execSQL("INSERT INTO points(id,trip_id,lat,lon,time,accuracy,segment) VALUES(2,'demo',31.2,121.2,1900,5.0,0)")
        }
        // The demo trip is newer, but live recording must never continue inside a demo track.
        assertEquals(listOf("1"), read("SELECT point_id FROM recording_cursor"))
    }

    @Test fun cursorSeedStopsBelowFutureDatedImportedPoints() {
        installHistorical(1) {
            execSQL("INSERT INTO trips(id,started,demo) VALUES('real',1000,0)")
            execSQL("INSERT INTO points(id,trip_id,lat,lon,time,accuracy,segment) VALUES(1,'real',31.0,121.0,1100,5.0,0)")
            execSQL(
                "INSERT INTO points(id,trip_id,lat,lon,time,accuracy,segment) VALUES(2,'real',31.1,121.1,?,5.0,0)",
                arrayOf(System.currentTimeMillis() + 86_400_000L)
            )
        }
        assertEquals(listOf("1"), read("SELECT point_id FROM recording_cursor"))
    }

    @Test fun newerDatabaseFailsLoudlyAndKeepsItsOwnRows() {
        val file = databaseFile()
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE future_only (id TEXT PRIMARY KEY)")
            db.execSQL("INSERT INTO future_only(id) VALUES('kept')")
            db.execSQL("PRAGMA user_version = 99")
        }
        try {
            openDatabase()
            fail("更新的数据库必须响亮失败，不能静默重建或清空")
        } catch (expected: SQLiteException) {
            assertTrue(expected.message.orEmpty().contains("downgrade", ignoreCase = true))
        }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.rawQuery("SELECT id FROM future_only", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("kept", c.getString(0))
            }
        }
    }

    @Test fun upgradeRejectsAnyTargetOtherThanTheDeclaredSchemaVersion() {
        val helper = FootprintDatabase(context)
        databaseFile().parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(databaseFile(), null)
        try {
            helper.onUpgrade(db, FootprintDatabase.SCHEMA_VERSION, FootprintDatabase.SCHEMA_VERSION + 1)
            fail("版本号提升必须同时带迁移；裸升版本应在这里失败")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("显式数据库迁移"))
        } finally { db.close() }
    }

    @Test fun upgradeRejectsUnknownPreviousVersions() {
        val helper = FootprintDatabase(context)
        databaseFile().parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(databaseFile(), null)
        try {
            helper.onUpgrade(db, 0, FootprintDatabase.SCHEMA_VERSION)
            fail("未知旧版本不能假装升级成功")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().isNotEmpty())
        } finally { db.close() }
    }
}
