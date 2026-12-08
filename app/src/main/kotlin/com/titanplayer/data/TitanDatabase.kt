package com.titanplayer.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.titanplayer.core.Channel
import com.titanplayer.core.CloudSyncClient
import com.titanplayer.core.Library
import com.titanplayer.core.LibraryStore
import com.titanplayer.core.SeriesItem
import com.titanplayer.core.SourceAccount
import com.titanplayer.core.SourceCatalog
import com.titanplayer.core.SourceKind
import com.titanplayer.core.TextCodec
import com.titanplayer.core.VodItem
import com.titanplayer.core.XtreamClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class TitanDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    data class GroupCount(val name: String, val count: Int)

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.execSQL("PRAGMA synchronous = NORMAL")
        db.execSQL("PRAGMA temp_store = MEMORY")
        db.execSQL("PRAGMA cache_size = -16000")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE settings (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE sources (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                kind TEXT NOT NULL,
                server TEXT NOT NULL,
                username TEXT NOT NULL,
                password TEXT NOT NULL,
                mac TEXT NOT NULL,
                epg_url TEXT NOT NULL,
                referer TEXT NOT NULL,
                sort_order INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE favorites (
                channel_key TEXT PRIMARY KEY,
                added_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE channels (
                channel_key TEXT PRIMARY KEY,
                source_id TEXT NOT NULL,
                name TEXT NOT NULL,
                name_lower TEXT NOT NULL,
                grp TEXT NOT NULL,
                country TEXT,
                logo TEXT,
                stream_url TEXT NOT NULL,
                epg_id TEXT,
                num INTEGER NOT NULL DEFAULT 0,
                num_sort INTEGER NOT NULL DEFAULT 2147483647,
                provider_stream_id INTEGER,
                stalker_cmd TEXT,
                catchup INTEGER NOT NULL DEFAULT 0,
                catchup_days INTEGER NOT NULL DEFAULT 0,
                catchup_mode TEXT NOT NULL DEFAULT '',
                catchup_template TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE movies (
                movie_key TEXT PRIMARY KEY,
                source_id TEXT NOT NULL,
                name TEXT NOT NULL,
                name_lower TEXT NOT NULL,
                category TEXT NOT NULL,
                poster TEXT,
                plot TEXT NOT NULL DEFAULT '',
                year TEXT,
                rating TEXT,
                stream_url TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE series (
                series_key TEXT PRIMARY KEY,
                source_id TEXT NOT NULL,
                provider_id TEXT NOT NULL,
                name TEXT NOT NULL,
                name_lower TEXT NOT NULL,
                category TEXT NOT NULL,
                poster TEXT,
                plot TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )

        createDerivedTables(db)
        createSecondaryIndexes(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createDerivedTables(db)
            rebuildDerivedTables(db)
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE channels ADD COLUMN num_sort INTEGER NOT NULL DEFAULT 2147483647")
            db.execSQL("UPDATE channels SET num_sort = CASE WHEN num > 0 THEN num ELSE 2147483647 END")
            db.execSQL("DROP INDEX IF EXISTS idx_channels_group")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_group ON channels(grp, num_sort, name_lower)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_order ON channels(num_sort, name_lower)")
        }
    }

    private fun createDerivedTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS group_counts (
                kind TEXT NOT NULL,
                grp TEXT NOT NULL,
                cnt INTEGER NOT NULL,
                PRIMARY KEY (kind, grp)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS channels_fts USING fts4(channel_key, name, tokenize=unicode61)")
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS movies_fts USING fts4(movie_key, name, tokenize=unicode61)")
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS series_fts USING fts4(series_key, name, tokenize=unicode61)")
    }

    private fun rebuildDerivedTables(db: SQLiteDatabase) {
        db.execSQL("DELETE FROM group_counts")
        db.execSQL(
            """
            INSERT INTO group_counts(kind, grp, cnt)
            SELECT '$KIND_LIVE', grp, COUNT(*) FROM channels GROUP BY grp
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO group_counts(kind, grp, cnt)
            SELECT '$KIND_MOVIE', category, COUNT(*) FROM movies GROUP BY category
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO group_counts(kind, grp, cnt)
            SELECT '$KIND_SERIES', category, COUNT(*) FROM series GROUP BY category
            """.trimIndent()
        )

        db.execSQL("DELETE FROM channels_fts")
        db.execSQL("INSERT INTO channels_fts(channel_key, name) SELECT channel_key, name FROM channels")
        db.execSQL("DELETE FROM movies_fts")
        db.execSQL("INSERT INTO movies_fts(movie_key, name) SELECT movie_key, name FROM movies")
        db.execSQL("DELETE FROM series_fts")
        db.execSQL("INSERT INTO series_fts(series_key, name) SELECT series_key, name FROM series")
    }

    private fun createSecondaryIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_source ON channels(source_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_group ON channels(grp, num_sort, name_lower)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_order ON channels(num_sort, name_lower)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_name ON channels(name_lower)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_movies_source ON movies(source_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_movies_cat ON movies(category, name_lower)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_movies_name ON movies(name_lower)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_series_source ON series(source_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_series_cat ON series(category, name_lower)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_series_name ON series(name_lower)")
    }

    private fun dropSecondaryIndexes(db: SQLiteDatabase) {
        db.execSQL("DROP INDEX IF EXISTS idx_channels_source")
        db.execSQL("DROP INDEX IF EXISTS idx_channels_group")
        db.execSQL("DROP INDEX IF EXISTS idx_channels_order")
        db.execSQL("DROP INDEX IF EXISTS idx_channels_name")
        db.execSQL("DROP INDEX IF EXISTS idx_movies_source")
        db.execSQL("DROP INDEX IF EXISTS idx_movies_cat")
        db.execSQL("DROP INDEX IF EXISTS idx_movies_name")
        db.execSQL("DROP INDEX IF EXISTS idx_series_source")
        db.execSQL("DROP INDEX IF EXISTS idx_series_cat")
        db.execSQL("DROP INDEX IF EXISTS idx_series_name")
    }

    /**
     * One-time migration from legacy JSON files in filesDir/TitanPlayer into SQLite.
     */
    fun migrateLegacyJsonIfNeeded(legacyRoot: File) {
        val legacyFile = File(legacyRoot, "library.json")
        if (!legacyFile.exists()) return
        if (hasSources()) return
        val store = LibraryStore(legacyRoot)
        val lib = store.load()
        if (lib.sourceList().isEmpty()) return
        saveLibrarySettings(lib)
        for (source in lib.sourceList()) {
            saveSource(source)
            store.loadCatalog(source.id)?.let { catalog ->
                if (catalog.hasMedia()) saveCatalog(catalog)
            }
        }
        for (fav in lib.favoriteList()) {
            setFavorite(fav, true)
        }
    }

    fun hasSources(): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM sources LIMIT 1", null).use { c ->
            return c.moveToFirst()
        }
    }

    fun hasCachedMedia(sourceId: String): Boolean {
        val db = readableDatabase
        db.rawQuery("SELECT 1 FROM channels WHERE source_id = ? LIMIT 1", arrayOf(sourceId)).use {
            if (it.moveToFirst()) return true
        }
        db.rawQuery("SELECT 1 FROM movies WHERE source_id = ? LIMIT 1", arrayOf(sourceId)).use {
            if (it.moveToFirst()) return true
        }
        db.rawQuery("SELECT 1 FROM series WHERE source_id = ? LIMIT 1", arrayOf(sourceId)).use {
            return it.moveToFirst()
        }
    }

    fun loadLibrary(): Library {
        val lib = Library()
        val db = readableDatabase
        db.rawQuery("SELECT k, v FROM settings", null).use { c ->
            while (c.moveToNext()) {
                when (c.getString(0)) {
                    KEY_USER_AGENT -> lib.userAgent = c.getString(1)
                    KEY_BUFFER_MS -> lib.networkCachingMs = c.getString(1).toIntOrNull() ?: 1000
                    KEY_HW_DECODE -> lib.hardwareDecoding = c.getString(1) != "0"
                    KEY_LAST_CHANNEL -> lib.lastChannelKey = c.getString(1).ifBlank { null }
                    KEY_OPEN_LAST -> lib.openLastChannel = c.getString(1) == "1"
                }
            }
        }
        db.rawQuery(
            "SELECT id, name, kind, server, username, password, mac, epg_url, referer FROM sources ORDER BY sort_order ASC, rowid ASC",
            null
        ).use { c ->
            val list = lib.sourceList()
            while (c.moveToNext()) {
                val acc = SourceAccount()
                acc.id = c.getString(0)
                acc.name = c.getString(1)
                acc.kind = runCatching { SourceKind.valueOf(c.getString(2)) }.getOrDefault(SourceKind.Xtream)
                acc.server = c.getString(3)
                acc.username = c.getString(4)
                acc.password = c.getString(5)
                acc.mac = c.getString(6)
                acc.epgUrl = c.getString(7)
                acc.referer = c.getString(8)
                list.add(acc)
            }
        }
        db.rawQuery("SELECT channel_key FROM favorites ORDER BY added_at ASC", null).use { c ->
            val favs = lib.favoriteList()
            while (c.moveToNext()) favs.add(c.getString(0))
        }
        lib.ready()
        return lib
    }

    fun saveLibrarySettings(lib: Library) {
        lib.ready()
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            putSetting(db, KEY_USER_AGENT, lib.userAgent.orEmpty())
            putSetting(db, KEY_BUFFER_MS, lib.networkCachingMs.toString())
            putSetting(db, KEY_HW_DECODE, if (lib.hardwareDecoding) "1" else "0")
            putSetting(db, KEY_LAST_CHANNEL, lib.lastChannelKey.orEmpty())
            putSetting(db, KEY_OPEN_LAST, if (lib.openLastChannel) "1" else "0")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setLastChannelKey(key: String?) {
        val db = writableDatabase
        putSetting(db, KEY_LAST_CHANNEL, key.orEmpty())
    }

    fun loadCloudConfig(): CloudSyncClient.CloudConfig {
        var apiUrl = DEFAULT_CLOUD_URL
        var email = ""
        var revision = 0L
        readableDatabase.rawQuery(
            "SELECT k, v FROM settings WHERE k IN (?, ?, ?)",
            arrayOf(KEY_CLOUD_URL, KEY_CLOUD_EMAIL, KEY_CLOUD_REV)
        ).use { c ->
            while (c.moveToNext()) {
                when (c.getString(0)) {
                    KEY_CLOUD_URL -> apiUrl = c.getString(1).ifBlank { DEFAULT_CLOUD_URL }
                    KEY_CLOUD_EMAIL -> email = c.getString(1)
                    KEY_CLOUD_REV -> revision = c.getString(1).toLongOrNull() ?: 0L
                }
            }
        }
        return CloudSyncClient.CloudConfig(apiUrl = apiUrl, email = email, revision = revision)
    }

    fun saveCloudConfig(apiUrl: String, email: String, revision: Long) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            putSetting(db, KEY_CLOUD_URL, apiUrl.trim())
            putSetting(db, KEY_CLOUD_EMAIL, email.trim().lowercase())
            putSetting(db, KEY_CLOUD_REV, revision.toString())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    interface CloudSyncWriter {
        fun setMetadata(revision: Long, bufferMs: Int, hardwareDecoding: Boolean, openLastChannel: Boolean, userAgent: String)
        fun addFavorite(channelKey: String)
        fun addSource(source: SourceAccount)
        fun addChannel(channel: Channel)
        fun addMovie(movie: VodItem)
        fun addSeries(series: SeriesItem)
    }

    /**
     * Streams a cloud sync response directly into SQLite inside a single atomic transaction
     * with O(1) heap usage (never holds 40k+ items in memory at once).
     */
    fun runCloudSyncTransaction(block: (CloudSyncWriter) -> Boolean): Boolean {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        var chStmt: android.database.sqlite.SQLiteStatement? = null
        var mvStmt: android.database.sqlite.SQLiteStatement? = null
        var srStmt: android.database.sqlite.SQLiteStatement? = null
        var clearedCatalog = false
        var clearedSources = false
        var clearedFavs = false
        var favOrder = 0L
        val favBaseTime = System.currentTimeMillis()
        var wroteItems = false

        fun ensureCatalogPrepared() {
            if (clearedCatalog) return
            clearedCatalog = true
            dropSecondaryIndexes(db)
            db.delete("channels", null, null)
            db.delete("movies", null, null)
            db.delete("series", null, null)
            chStmt = compileChannelInsert(db)
            mvStmt = compileMovieInsert(db)
            srStmt = compileSeriesInsert(db)
        }

        val writer = object : CloudSyncWriter {
            override fun setMetadata(
                revision: Long,
                bufferMs: Int,
                hardwareDecoding: Boolean,
                openLastChannel: Boolean,
                userAgent: String
            ) {
                putSetting(db, KEY_BUFFER_MS, bufferMs.toString())
                putSetting(db, KEY_HW_DECODE, if (hardwareDecoding) "1" else "0")
                putSetting(db, KEY_OPEN_LAST, if (openLastChannel) "1" else "0")
                putSetting(db, KEY_USER_AGENT, userAgent)
                putSetting(db, KEY_CLOUD_REV, revision.toString())
            }

            override fun addFavorite(channelKey: String) {
                if (!clearedFavs) {
                    clearedFavs = true
                    db.delete("favorites", null, null)
                }
                val cv = ContentValues(2).apply {
                    put("channel_key", channelKey)
                    put("added_at", favBaseTime + favOrder++)
                }
                db.insertWithOnConflict("favorites", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            }

            override fun addSource(source: SourceAccount) {
                if (!clearedSources) {
                    clearedSources = true
                    db.delete("sources", null, null)
                }
                insertSource(db, source)
            }

            override fun addChannel(channel: Channel) {
                ensureCatalogPrepared()
                wroteItems = true
                bindAndInsertChannel(chStmt!!, channel.sourceId.orEmpty(), channel)
            }

            override fun addMovie(movie: VodItem) {
                ensureCatalogPrepared()
                wroteItems = true
                bindAndInsertMovie(mvStmt!!, movie.sourceId.orEmpty(), movie)
            }

            override fun addSeries(series: SeriesItem) {
                ensureCatalogPrepared()
                wroteItems = true
                bindAndInsertSeries(srStmt!!, series.sourceId.orEmpty(), series)
            }
        }

        return try {
            val shouldCommit = block(writer)
            if (shouldCommit) {
                if (!clearedSources) db.delete("sources", null, null)
                if (!clearedFavs) db.delete("favorites", null, null)
                if (clearedCatalog) {
                    createSecondaryIndexes(db)
                    rebuildDerivedTables(db)
                } else if (!wroteItems && !clearedSources) {
                    // Empty catalog from cloud: ensure local catalog is cleared too
                    db.delete("channels", null, null)
                    db.delete("movies", null, null)
                    db.delete("series", null, null)
                    rebuildDerivedTables(db)
                }
                db.setTransactionSuccessful()
            }
            shouldCommit
        } finally {
            chStmt?.close()
            mvStmt?.close()
            srStmt?.close()
            db.endTransaction()
        }
    }

    fun setFavorite(channelKey: String, favorite: Boolean) {
        val db = writableDatabase
        if (favorite) {
            val cv = ContentValues(2).apply {
                put("channel_key", channelKey)
                put("added_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("favorites", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        } else {
            db.delete("favorites", "channel_key = ?", arrayOf(channelKey))
        }
    }

    fun saveSource(source: SourceAccount) {
        val db = writableDatabase
        insertSource(db, source)
    }

    /**
     * Atomically saves both the validated source credentials and its full catalog
     * in a single SQLite transaction so an interrupted write never leaves an empty source.
     */
    fun saveSourceAndCatalog(source: SourceAccount, catalog: SourceCatalog) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            insertSource(db, source)
            replaceCatalogInTx(db, catalog)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearAllSources() {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.delete("sources", null, null)
            db.delete("channels", null, null)
            db.delete("movies", null, null)
            db.delete("series", null, null)
            db.delete("favorites", null, null)
            db.delete("group_counts", null, null)
            db.execSQL("DELETE FROM channels_fts")
            db.execSQL("DELETE FROM movies_fts")
            db.execSQL("DELETE FROM series_fts")
            putSetting(db, KEY_LAST_CHANNEL, "")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun insertSource(db: SQLiteDatabase, source: SourceAccount) {
        val cv = ContentValues(10).apply {
            put("id", source.id)
            put("name", source.name.orEmpty())
            put("kind", source.kind.name)
            put("server", source.server.orEmpty())
            put("username", source.username.orEmpty())
            put("password", source.password.orEmpty())
            put("mac", source.mac.orEmpty())
            put("epg_url", source.epgUrl.orEmpty())
            put("referer", source.referer.orEmpty())
            put("sort_order", 0)
        }
        db.insertWithOnConflict("sources", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun saveCatalog(catalog: SourceCatalog) {
        val sourceId = catalog.sourceId.orEmpty()
        if (sourceId.isEmpty()) return
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            replaceCatalogInTx(db, catalog)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Low-RAM streaming sync for Xtream playlists: validates credentials, fetches category maps
     * in parallel, then streams channels/movies/series straight into SQLite inside a single
     * atomic transaction without holding the full catalog in heap memory.
     */
    suspend fun streamXtreamCatalog(
        source: SourceAccount,
        userAgent: String,
        saveSource: Boolean
    ): XtreamClient.StreamResult {
        val probeErr = try {
            XtreamClient.probe(source, userAgent)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            return XtreamClient.StreamResult(0, 0, 0, TextCodec.cleanError(e))
        }
        if (probeErr != null) return XtreamClient.StreamResult(0, 0, 0, probeErr)

        val maps = try {
            XtreamClient.fetchCategoryMaps(source, userAgent)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            return XtreamClient.StreamResult(0, 0, 0, TextCodec.cleanError(e))
        }

        return withContext(Dispatchers.IO) {
            val db = writableDatabase
            val sourceId = source.id
            db.beginTransactionNonExclusive()
            val chStmt = compileChannelInsert(db)
            val mvStmt = compileMovieInsert(db)
            val srStmt = compileSeriesInsert(db)
            try {
                if (saveSource) insertSource(db, source)
                dropSecondaryIndexes(db)
                db.delete("channels", "source_id = ?", arrayOf(sourceId))
                db.delete("movies", "source_id = ?", arrayOf(sourceId))
                db.delete("series", "source_id = ?", arrayOf(sourceId))

                val result = XtreamClient.streamItemsBlocking(
                    source = source,
                    userAgent = userAgent,
                    maps = maps,
                    sink = object : XtreamClient.CatalogSink {
                        override fun onChannel(channel: Channel) = bindAndInsertChannel(chStmt, sourceId, channel)
                        override fun onMovie(movie: VodItem) = bindAndInsertMovie(mvStmt, sourceId, movie)
                        override fun onSeries(series: SeriesItem) = bindAndInsertSeries(srStmt, sourceId, series)
                    }
                )
                if (result.hasMedia()) {
                    createSecondaryIndexes(db)
                    rebuildDerivedTables(db)
                    db.setTransactionSuccessful()
                }
                result
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                XtreamClient.StreamResult(0, 0, 0, TextCodec.cleanError(e))
            } finally {
                chStmt.close()
                mvStmt.close()
                srStmt.close()
                db.endTransaction()
            }
        }
    }

    private fun replaceCatalogInTx(db: SQLiteDatabase, catalog: SourceCatalog) {
        val sourceId = catalog.sourceId.orEmpty()
        if (sourceId.isEmpty()) return
        val totalRows = catalog.channelList().size + catalog.movieList().size + catalog.seriesList().size
        val bulkMode = totalRows > 1_000
        if (bulkMode) dropSecondaryIndexes(db)

        db.delete("channels", "source_id = ?", arrayOf(sourceId))
        db.delete("movies", "source_id = ?", arrayOf(sourceId))
        db.delete("series", "source_id = ?", arrayOf(sourceId))

        val chStmt = compileChannelInsert(db)
        try {
            for (ch in catalog.channelList()) bindAndInsertChannel(chStmt, sourceId, ch)
        } finally {
            chStmt.close()
        }

        val mvStmt = compileMovieInsert(db)
        try {
            for (m in catalog.movieList()) bindAndInsertMovie(mvStmt, sourceId, m)
        } finally {
            mvStmt.close()
        }

        val srStmt = compileSeriesInsert(db)
        try {
            for (s in catalog.seriesList()) bindAndInsertSeries(srStmt, sourceId, s)
        } finally {
            srStmt.close()
        }

        if (bulkMode) createSecondaryIndexes(db)
        rebuildDerivedTables(db)
    }

    private fun compileChannelInsert(db: SQLiteDatabase) = db.compileStatement(
        """
        INSERT OR IGNORE INTO channels(
            channel_key, source_id, name, name_lower, grp, country, logo,
            stream_url, epg_id, num, num_sort, provider_stream_id, stalker_cmd,
            catchup, catchup_days, catchup_mode, catchup_template
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
    )

    private fun bindAndInsertChannel(stmt: android.database.sqlite.SQLiteStatement, sourceId: String, ch: Channel) {
        val key = ch.key.orEmpty()
        if (key.isEmpty()) return
        val title = ch.name.orEmpty().trim().ifEmpty { "Channel" }
        val group = ch.group.orEmpty().trim().ifEmpty { "Uncategorized" }
        val numSort = if (ch.number > 0) ch.number else Int.MAX_VALUE
        stmt.clearBindings()
        stmt.bindString(1, key)
        stmt.bindString(2, sourceId)
        stmt.bindString(3, title)
        stmt.bindString(4, title.lowercase())
        stmt.bindString(5, group)
        bindNullableString(stmt, 6, ch.country)
        bindNullableString(stmt, 7, ch.logo)
        stmt.bindString(8, ch.streamUrl.orEmpty())
        bindNullableString(stmt, 9, ch.epgId)
        stmt.bindLong(10, ch.number.toLong())
        stmt.bindLong(11, numSort.toLong())
        val streamId = ch.providerStreamId
        if (streamId != null) stmt.bindLong(12, streamId.toLong()) else stmt.bindNull(12)
        bindNullableString(stmt, 13, ch.stalkerCmd)
        stmt.bindLong(14, if (ch.catchup) 1L else 0L)
        stmt.bindLong(15, ch.catchupDays.toLong())
        stmt.bindString(16, ch.catchupMode.orEmpty())
        stmt.bindString(17, ch.catchupTemplate.orEmpty())
        stmt.executeInsert()
    }

    private fun compileMovieInsert(db: SQLiteDatabase) = db.compileStatement(
        """
        INSERT OR IGNORE INTO movies(
            movie_key, source_id, name, name_lower, category, poster, plot, year, rating, stream_url
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
    )

    private fun bindAndInsertMovie(stmt: android.database.sqlite.SQLiteStatement, sourceId: String, m: VodItem) {
        val key = m.key.orEmpty()
        if (key.isEmpty()) return
        val title = m.name.orEmpty().trim().ifEmpty { "Movie" }
        val cat = m.category.orEmpty().trim().ifEmpty { "Movies" }
        stmt.clearBindings()
        stmt.bindString(1, key)
        stmt.bindString(2, sourceId)
        stmt.bindString(3, title)
        stmt.bindString(4, title.lowercase())
        stmt.bindString(5, cat)
        bindNullableString(stmt, 6, m.poster)
        stmt.bindString(7, m.plot.orEmpty())
        bindNullableString(stmt, 8, m.year)
        bindNullableString(stmt, 9, m.rating)
        stmt.bindString(10, m.streamUrl.orEmpty())
        stmt.executeInsert()
    }

    private fun compileSeriesInsert(db: SQLiteDatabase) = db.compileStatement(
        """
        INSERT OR IGNORE INTO series(
            series_key, source_id, provider_id, name, name_lower, category, poster, plot
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
    )

    private fun bindAndInsertSeries(stmt: android.database.sqlite.SQLiteStatement, sourceId: String, s: SeriesItem) {
        val key = s.key.orEmpty()
        if (key.isEmpty()) return
        val title = s.name.orEmpty().trim().ifEmpty { "Series" }
        val cat = s.category.orEmpty().trim().ifEmpty { "Series" }
        stmt.clearBindings()
        stmt.bindString(1, key)
        stmt.bindString(2, sourceId)
        stmt.bindString(3, s.providerId.orEmpty())
        stmt.bindString(4, title)
        stmt.bindString(5, title.lowercase())
        stmt.bindString(6, cat)
        bindNullableString(stmt, 7, s.poster)
        stmt.bindString(8, s.plot.orEmpty())
        stmt.executeInsert()
    }

    fun getFavoritesCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM favorites", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun getChannelGroups(): List<GroupCount> {
        val base = queryPrecomputedGroups(KIND_LIVE)
        if (base.isEmpty()) return emptyList()
        val favCount = getFavoritesCount()
        val result = ArrayList<GroupCount>(base.size + 1)
        result.add(GroupCount(GROUP_FAVORITES, favCount))
        result.addAll(base)
        return result
    }

    fun getMovieGroups(): List<GroupCount> = queryPrecomputedGroups(KIND_MOVIE)
    fun getSeriesGroups(): List<GroupCount> = queryPrecomputedGroups(KIND_SERIES)

    private fun queryPrecomputedGroups(kind: String): List<GroupCount> {
        val list = ArrayList<GroupCount>()
        var total = 0
        readableDatabase.rawQuery(
            "SELECT grp, cnt FROM group_counts WHERE kind = ?",
            arrayOf(kind)
        ).use { c ->
            while (c.moveToNext()) {
                val count = c.getInt(1)
                total += count
                list.add(GroupCount(c.getString(0), count))
            }
        }
        if (total == 0) return emptyList()
        list.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        val result = ArrayList<GroupCount>(list.size + 1)
        result.add(GroupCount(GROUP_ALL, total))
        result.addAll(list)
        return result
    }

    fun getChannels(
        group: String?,
        favoritesOnly: Boolean,
        search: String? = null,
        limit: Int = 150,
        offset: Int = 0
    ): List<Channel> {
        val args = ArrayList<String>()
        val sql = StringBuilder(
            """
            SELECT c.channel_key, c.source_id, c.name, c.grp, c.country, c.logo, c.stream_url,
                   c.epg_id, c.num, c.provider_stream_id, c.stalker_cmd,
                   c.catchup, c.catchup_days, c.catchup_mode, c.catchup_template
            FROM channels c
            """.trimIndent()
        )
        if (favoritesOnly) {
            sql.append(" INNER JOIN favorites f ON f.channel_key = c.channel_key")
        }
        val where = ArrayList<String>()
        if (!favoritesOnly && !group.isNullOrBlank() && group != GROUP_ALL) {
            where.add("c.grp = ?")
            args.add(group)
        }
        appendSearchFilter(sql, where, args, search, ftsTable = "channels_fts", keyCol = "channel_key", alias = "c")
        if (where.isNotEmpty()) {
            sql.append(" WHERE ").append(where.joinToString(" AND "))
        }
        sql.append(" ORDER BY c.num_sort ASC, c.name_lower ASC LIMIT ? OFFSET ?")
        args.add(limit.toString())
        args.add(offset.toString())

        val out = ArrayList<Channel>(limit.coerceAtMost(256))
        readableDatabase.rawQuery(sql.toString(), args.toTypedArray()).use { c ->
            while (c.moveToNext()) out.add(readChannel(c))
        }
        return out
    }

    fun getChannelByKey(key: String): Channel? {
        readableDatabase.rawQuery(
            """
            SELECT channel_key, source_id, name, grp, country, logo, stream_url,
                   epg_id, num, provider_stream_id, stalker_cmd,
                   catchup, catchup_days, catchup_mode, catchup_template
            FROM channels WHERE channel_key = ? LIMIT 1
            """.trimIndent(),
            arrayOf(key)
        ).use { c ->
            return if (c.moveToFirst()) readChannel(c) else null
        }
    }

    fun getMovies(
        category: String?,
        search: String? = null,
        limit: Int = 150,
        offset: Int = 0
    ): List<VodItem> {
        val args = ArrayList<String>()
        val sql = StringBuilder(
            "SELECT m.movie_key, m.source_id, m.name, m.category, m.poster, m.plot, m.year, m.rating, m.stream_url FROM movies m"
        )
        val where = ArrayList<String>()
        if (!category.isNullOrBlank() && category != GROUP_ALL) {
            where.add("m.category = ?")
            args.add(category)
        }
        appendSearchFilter(sql, where, args, search, ftsTable = "movies_fts", keyCol = "movie_key", alias = "m")
        if (where.isNotEmpty()) sql.append(" WHERE ").append(where.joinToString(" AND "))
        sql.append(" ORDER BY m.name_lower ASC LIMIT ? OFFSET ?")
        args.add(limit.toString())
        args.add(offset.toString())

        val out = ArrayList<VodItem>(limit.coerceAtMost(256))
        readableDatabase.rawQuery(sql.toString(), args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val m = VodItem()
                m.key = c.getString(0)
                m.sourceId = c.getString(1)
                m.name = c.getString(2)
                m.category = c.getString(3)
                m.poster = if (c.isNull(4)) null else c.getString(4)
                m.plot = c.getString(5)
                m.year = if (c.isNull(6)) null else c.getString(6)
                m.rating = if (c.isNull(7)) null else c.getString(7)
                m.streamUrl = c.getString(8)
                out.add(m)
            }
        }
        return out
    }

    fun getSeries(
        category: String?,
        search: String? = null,
        limit: Int = 150,
        offset: Int = 0
    ): List<SeriesItem> {
        val args = ArrayList<String>()
        val sql = StringBuilder(
            "SELECT s.series_key, s.source_id, s.provider_id, s.name, s.category, s.poster, s.plot FROM series s"
        )
        val where = ArrayList<String>()
        if (!category.isNullOrBlank() && category != GROUP_ALL) {
            where.add("s.category = ?")
            args.add(category)
        }
        appendSearchFilter(sql, where, args, search, ftsTable = "series_fts", keyCol = "series_key", alias = "s")
        if (where.isNotEmpty()) sql.append(" WHERE ").append(where.joinToString(" AND "))
        sql.append(" ORDER BY s.name_lower ASC LIMIT ? OFFSET ?")
        args.add(limit.toString())
        args.add(offset.toString())

        val out = ArrayList<SeriesItem>(limit.coerceAtMost(256))
        readableDatabase.rawQuery(sql.toString(), args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val s = SeriesItem()
                s.key = c.getString(0)
                s.sourceId = c.getString(1)
                s.providerId = c.getString(2)
                s.name = c.getString(3)
                s.category = c.getString(4)
                s.poster = if (c.isNull(5)) null else c.getString(5)
                s.plot = c.getString(6)
                out.add(s)
            }
        }
        return out
    }

    private fun appendSearchFilter(
        sql: StringBuilder,
        where: MutableList<String>,
        args: MutableList<String>,
        search: String?,
        ftsTable: String,
        keyCol: String,
        alias: String
    ) {
        val q = search?.trim().orEmpty()
        if (q.isEmpty()) return
        val ftsMatch = buildFtsPrefixQuery(q)
        if (ftsMatch != null) {
            sql.append(" INNER JOIN ").append(ftsTable).append(" fts ON fts.").append(keyCol).append(" = ").append(alias).append('.').append(keyCol)
            where.add("$ftsTable MATCH ?")
            args.add(ftsMatch)
        } else {
            where.add("$alias.name_lower LIKE ?")
            args.add("%${q.lowercase()}%")
        }
    }

    private fun readChannel(c: Cursor): Channel = Channel().apply {
        key = c.getString(0)
        sourceId = c.getString(1)
        name = c.getString(2)
        group = c.getString(3)
        country = if (c.isNull(4)) null else c.getString(4)
        logo = if (c.isNull(5)) null else c.getString(5)
        streamUrl = c.getString(6)
        epgId = if (c.isNull(7)) null else c.getString(7)
        number = c.getInt(8)
        providerStreamId = if (c.isNull(9)) null else c.getInt(9)
        stalkerCmd = if (c.isNull(10)) null else c.getString(10)
        catchup = c.getInt(11) != 0
        catchupDays = c.getInt(12)
        catchupMode = c.getString(13)
        catchupTemplate = c.getString(14)
    }

    private fun putSetting(db: SQLiteDatabase, key: String, value: String) {
        val cv = ContentValues(2).apply {
            put("k", key)
            put("v", value)
        }
        db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun bindNullableString(stmt: android.database.sqlite.SQLiteStatement, index: Int, value: String?) {
        if (value == null) stmt.bindNull(index) else stmt.bindString(index, value)
    }

    companion object {
        const val GROUP_FAVORITES = "★ Favorites"
        const val GROUP_ALL = "All"
        private const val KIND_LIVE = "live"
        private const val KIND_MOVIE = "movie"
        private const val KIND_SERIES = "series"
        private const val DB_NAME = "titanplayer.db"
        private const val DB_VERSION = 3
        private const val KEY_USER_AGENT = "user_agent"
        private const val KEY_BUFFER_MS = "network_caching_ms"
        private const val KEY_HW_DECODE = "hardware_decoding"
        private const val KEY_LAST_CHANNEL = "last_channel_key"
        private const val KEY_OPEN_LAST = "open_last_channel"
        private const val KEY_CLOUD_URL = "cloud_api_url"
        private const val KEY_CLOUD_EMAIL = "cloud_email"
        private const val KEY_CLOUD_REV = "cloud_revision"
        const val DEFAULT_CLOUD_URL = "https://stream-me-service-api.getjohnathan.com"

        /**
         * Builds a safe FTS4 prefix query (e.g. "espn hd" -> "name:espn* name:hd*").
         * Returns null when the query has no alphanumeric tokens (caller falls back to LIKE).
         */
        fun buildFtsPrefixQuery(raw: String): String? {
            if (raw.isBlank()) return null
            val tokens = ArrayList<String>(4)
            val sb = StringBuilder()
            for (ch in raw) {
                if (ch.isLetterOrDigit()) {
                    sb.append(ch.lowercaseChar())
                } else if (sb.isNotEmpty()) {
                    tokens.add(sb.toString())
                    sb.setLength(0)
                }
            }
            if (sb.isNotEmpty()) tokens.add(sb.toString())
            if (tokens.isEmpty()) return null
            return tokens.joinToString(" ") { "name:$it*" }
        }

        @Volatile
        private var instance: TitanDatabase? = null

        fun get(context: Context): TitanDatabase =
            instance ?: synchronized(this) {
                instance ?: TitanDatabase(context.applicationContext).also { instance = it }
            }
    }
}
