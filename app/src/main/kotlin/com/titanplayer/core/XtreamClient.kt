package com.titanplayer.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLEncoder

object XtreamClient {
    fun normalize(input: String): String {
        var text = input.trim()
        if (text.isEmpty()) return ""
        if (!text.startsWith("http://", true) && !text.startsWith("https://", true)) text = "http://$text"
        val uri = try {
            URI(text)
        } catch (_: Exception) {
            return ""
        }
        if (uri.host.isNullOrEmpty()) return ""
        val port = if (uri.port == -1) "" else ":${uri.port}"
        return "${uri.scheme}://${uri.host}$port"
    }

    fun liveUrl(server: String, user: String, password: String, streamId: Int): String =
        "${normalize(server)}/live/${pathPart(user)}/${pathPart(password)}/$streamId.ts"

    fun movieUrl(server: String, user: String, password: String, id: String, extension: String): String =
        "${normalize(server)}/movie/${pathPart(user)}/${pathPart(password)}/$id.${ext(extension)}"

    fun seriesUrl(server: String, user: String, password: String, id: String, extension: String): String =
        "${normalize(server)}/series/${pathPart(user)}/${pathPart(password)}/$id.${ext(extension)}"

    fun pathPart(value: String): String {
        val plain = value.all { it.isAsciiLetterOrDigit() || it == '.' || it == '_' || it == '-' || it == '@' || it == '+' }
        if (plain) return value
        return URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
    }

    suspend fun probe(source: SourceAccount, userAgent: String): String? = withContext(Dispatchers.IO) {
        val root = getObject(api(source, null), userAgent)
        val info = root.getAsJsonObject("user_info") ?: return@withContext "The server did not return an account."
        if (info.str("auth") == "1") return@withContext null
        info.str("message").ifEmpty { "Authentication failed." }
    }

    interface CatalogSink {
        fun onChannel(channel: Channel)
        fun onMovie(movie: VodItem)
        fun onSeries(series: SeriesItem)
    }

    data class StreamResult(
        val liveCount: Int,
        val movieCount: Int,
        val seriesCount: Int,
        val error: String?
    ) {
        val totalCount: Int get() = liveCount + movieCount + seriesCount
        fun hasMedia(): Boolean = totalCount > 0
    }

    data class CategoryMaps(
        val live: Map<String, String>,
        val movies: Map<String, String>,
        val series: Map<String, String>
    )

    suspend fun fetchCategoryMaps(source: SourceAccount, userAgent: String): CategoryMaps = coroutineScope {
        val liveNamesJob = async(Dispatchers.IO) { categories(source, "get_live_categories", userAgent) }
        val movieNamesJob = async(Dispatchers.IO) { categories(source, "get_vod_categories", userAgent) }
        val seriesNamesJob = async(Dispatchers.IO) { categories(source, "get_series_categories", userAgent) }
        CategoryMaps(
            live = liveNamesJob.await(),
            movies = movieNamesJob.await(),
            series = seriesNamesJob.await()
        )
    }

    /**
     * Streams live, VOD, and series items on the caller's thread directly into [sink] with O(1)
     * heap usage, making it safe to run inside a single Android SQLite transaction.
     */
    fun streamItemsBlocking(
        source: SourceAccount,
        userAgent: String,
        maps: CategoryMaps,
        sink: CatalogSink
    ): StreamResult {
        var liveCount = 0
        var movieCount = 0
        var seriesCount = 0

        val liveErr = runCatching {
            streamLive(source, userAgent, maps.live) { ch ->
                sink.onChannel(ch)
                liveCount++
            }
        }.exceptionOrNull()

        val movieErr = runCatching {
            streamMovies(source, userAgent, maps.movies) { mv ->
                sink.onMovie(mv)
                movieCount++
            }
        }.exceptionOrNull()

        val seriesErr = runCatching {
            streamSeries(source, userAgent, maps.series) { sr ->
                sink.onSeries(sr)
                seriesCount++
            }
        }.exceptionOrNull()

        val total = liveCount + movieCount + seriesCount
        val error = if (total == 0) {
            (liveErr ?: movieErr ?: seriesErr)?.let { TextCodec.cleanError(it) }
                ?: "The server returned no channels, movies, or series."
        } else {
            null
        }
        return StreamResult(liveCount, movieCount, seriesCount, error)
    }

    suspend fun load(source: SourceAccount, userAgent: String): SourceCatalog = coroutineScope {
        val catalog = SourceCatalog()
        catalog.sourceId = source.id
        catalog.sourceName = source.name
        val liveCategories = async(Dispatchers.IO) { categories(source, "get_live_categories", userAgent) }
        val movieCategories = async(Dispatchers.IO) { categories(source, "get_vod_categories", userAgent) }
        val seriesCategories = async(Dispatchers.IO) { categories(source, "get_series_categories", userAgent) }
        val channels = async(Dispatchers.IO) { runCatching { readLive(source, userAgent) } }
        val movies = async(Dispatchers.IO) { runCatching { readMovies(source, userAgent) } }
        val series = async(Dispatchers.IO) { runCatching { readSeries(source, userAgent) } }

        val liveResult = channels.await()
        val movieResult = movies.await()
        val seriesResult = series.await()

        liveResult.getOrNull()?.let { catalog.channelList().addAll(it) }
        movieResult.getOrNull()?.let { catalog.movieList().addAll(it) }
        seriesResult.getOrNull()?.let { catalog.seriesList().addAll(it) }

        val liveNames = liveCategories.await()
        val movieNames = movieCategories.await()
        val seriesNames = seriesCategories.await()
        for (channel in catalog.channelList()) {
            val group = liveNames[channel.group].orEmpty()
            channel.group = group.ifEmpty { "Uncategorized" }
            channel.country = TextCodec.countryOf(channel.group)
        }
        for (movie in catalog.movieList()) {
            val category = movieNames[movie.category].orEmpty()
            movie.category = category.ifEmpty { "Movies" }
        }
        for (item in catalog.seriesList()) {
            val category = seriesNames[item.category].orEmpty()
            item.category = category.ifEmpty { "Series" }
        }
        if (!catalog.hasMedia()) {
            val err = liveResult.exceptionOrNull() ?: movieResult.exceptionOrNull() ?: seriesResult.exceptionOrNull()
            catalog.error = err?.let { TextCodec.cleanError(it) } ?: "The server returned no channels, movies, or series."
        }
        catalog
    }

    suspend fun fillSeries(source: SourceAccount, series: SeriesItem, userAgent: String) = withContext(Dispatchers.IO) {
        if (series.detailsLoaded) return@withContext
        val root = getObject(api(source, "get_series_info", "series_id" to series.providerId.orEmpty()), userAgent)
        root.getAsJsonObject("info")?.let { info ->
            val plot = TextCodec.epgTitle(info.str("plot"))
            if (plot.isNotEmpty()) series.plot = plot
            val cover = info.str("cover").trim().ifEmpty { null }
            if (cover != null) series.poster = cover
        }
        series.seasonList().clear()
        val episodes = root.get("episodes")?.takeIf { it.isJsonObject }?.asJsonObject
        if (episodes != null) {
            for ((seasonName, value) in episodes.entrySet()) {
                if (!value.isJsonArray) continue
                val season = SeasonItem()
                season.number = seasonName.toIntOrNull() ?: (series.seasonList().size + 1)
                for (element in value.asJsonArray) {
                    if (!element.isJsonObject) continue
                    val item = element.asJsonObject
                    val id = item.str("id")
                    if (id.isEmpty()) continue
                    val number = item.str("episode_num").toIntOrNull() ?: (season.episodeList().size + 1)
                    val title = item.str("title")
                    val plot = item.getAsJsonObject("info")?.let { TextCodec.epgTitle(it.str("plot")) }.orEmpty()
                    val episode = EpisodeItem()
                    episode.id = id
                    episode.number = number
                    episode.title = title.ifEmpty { "Episode $number" }
                    episode.plot = plot
                    episode.streamUrl = seriesUrl(source.server.orEmpty(), source.username.orEmpty(), source.password.orEmpty(), id, item.str("container_extension"))
                    season.episodeList().add(episode)
                }
                season.episodeList().sortBy { it.number }
                series.seasonList().add(season)
            }
        }
        series.seasonList().sortBy { it.number }
        series.detailsLoaded = true
    }

    suspend fun shortEpg(source: SourceAccount, streamId: Int, userAgent: String): List<GuideProgram> = withContext(Dispatchers.IO) {
        val programs = ArrayList<GuideProgram>()
        val root = getObject(api(source, "get_short_epg", "stream_id" to streamId.toString(), "limit" to "20"), userAgent)
        val list = when {
            root.get("epg_listings")?.isJsonArray == true -> root.getAsJsonArray("epg_listings")
            else -> return@withContext programs
        }
        for (element in list) {
            if (!element.isJsonObject) continue
            val item = element.asJsonObject
            val start = TextCodec.fromXtream(item.str("start"), item.str("start_timestamp")) ?: continue
            val end = TextCodec.fromXtream(item.str("end"), item.str("stop_timestamp")) ?: continue
            if (end <= start) continue
            val program = GuideProgram()
            program.title = TextCodec.epgTitle(item.str("title")).ifEmpty { "Program" }
            program.description = TextCodec.epgTitle(item.str("description"))
            program.startEpochMs = start
            program.endEpochMs = end
            programs.add(program)
        }
        programs
    }

    fun sortChannels(channels: MutableList<Channel>) {
        channels.sortWith(
            compareBy<Channel> { it.number == 0 }
                .thenBy { it.number }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name.orEmpty() }
        )
    }

    private fun readLive(source: SourceAccount, userAgent: String): List<Channel> {
        val list = ArrayList<Channel>()
        streamLive(source, userAgent, null) { list.add(it) }
        return list
    }

    private fun streamLive(
        source: SourceAccount,
        userAgent: String,
        categoryNames: Map<String, String>?,
        emit: (Channel) -> Unit
    ) {
        val livePrefix = "${normalize(source.server.orEmpty())}/live/${pathPart(source.username.orEmpty())}/${pathPart(source.password.orEmpty())}/"
        forEachApi(api(source, "get_live_streams"), userAgent) { item ->
            val id = item.str("stream_id").toIntOrNull() ?: return@forEachApi
            val archive = item.str("tv_archive")
            val days = item.str("tv_archive_duration").toIntOrNull() ?: 0
            val channel = Channel()
            channel.key = source.id + ":live:" + id
            channel.sourceId = source.id
            channel.name = item.str("name").trim().ifEmpty { "Channel" }
            val rawCat = item.str("category_id")
            if (categoryNames != null) {
                val group = categoryNames[rawCat].orEmpty().ifEmpty { "Uncategorized" }
                channel.group = group
                channel.country = TextCodec.countryOf(group)
            } else {
                channel.group = rawCat
            }
            channel.logo = item.str("stream_icon").trim().ifEmpty { null }
            channel.epgId = item.str("epg_channel_id").trim().ifEmpty { null }
            channel.number = item.str("num").toIntOrNull() ?: 0
            channel.providerStreamId = id
            channel.streamUrl = "$livePrefix$id.ts"
            channel.catchup = archive == "1" || archive == "true" || days > 0
            channel.catchupDays = days
            channel.catchupMode = if (days > 0 || archive == "1") "xc" else ""
            emit(channel)
        }
    }

    private fun readMovies(source: SourceAccount, userAgent: String): List<VodItem> {
        val list = ArrayList<VodItem>()
        streamMovies(source, userAgent, null) { list.add(it) }
        return list
    }

    private fun streamMovies(
        source: SourceAccount,
        userAgent: String,
        categoryNames: Map<String, String>?,
        emit: (VodItem) -> Unit
    ) {
        val moviePrefix = "${normalize(source.server.orEmpty())}/movie/${pathPart(source.username.orEmpty())}/${pathPart(source.password.orEmpty())}/"
        forEachApi(api(source, "get_vod_streams"), userAgent) { item ->
            val id = item.str("stream_id")
            if (id.isEmpty()) return@forEachApi
            val movie = VodItem()
            movie.key = source.id + ":vod:" + id
            movie.sourceId = source.id
            movie.name = item.str("name").trim().ifEmpty { "Movie" }
            val rawCat = item.str("category_id")
            movie.category = if (categoryNames != null) {
                categoryNames[rawCat].orEmpty().ifEmpty { "Movies" }
            } else {
                rawCat
            }
            movie.poster = item.str("stream_icon").trim().ifEmpty { null }
            movie.rating = item.str("rating").trim().ifEmpty { null }
            movie.streamUrl = "$moviePrefix$id.${ext(item.str("container_extension"))}"
            emit(movie)
        }
    }

    private fun readSeries(source: SourceAccount, userAgent: String): List<SeriesItem> {
        val list = ArrayList<SeriesItem>()
        streamSeries(source, userAgent, null) { list.add(it) }
        return list
    }

    private fun streamSeries(
        source: SourceAccount,
        userAgent: String,
        categoryNames: Map<String, String>?,
        emit: (SeriesItem) -> Unit
    ) {
        forEachApi(api(source, "get_series"), userAgent) { item ->
            val id = item.str("series_id").ifEmpty { item.str("id") }
            if (id.isEmpty()) return@forEachApi
            val series = SeriesItem()
            series.key = source.id + ":series:" + id
            series.sourceId = source.id
            series.providerId = id
            series.name = item.str("name").trim().ifEmpty { "Series" }
            val rawCat = item.str("category_id")
            series.category = if (categoryNames != null) {
                categoryNames[rawCat].orEmpty().ifEmpty { "Series" }
            } else {
                rawCat
            }
            series.poster = item.str("cover").trim().ifEmpty { null }
            series.plot = TextCodec.epgTitle(item.str("plot"))
            emit(series)
        }
    }

    private fun forEachApi(url: String, userAgent: String, visit: (JsonObject) -> Unit) {
        Net.get(url, userAgent, null).use { response ->
            JsonLists.forEachObject(response.body.byteStream(), visit)
        }
    }

    private fun categories(source: SourceAccount, action: String, userAgent: String): Map<String, String> =
        try {
            readCategoryMap(api(source, action), userAgent)
        } catch (_: Exception) {
            emptyMap()
        }

    private fun readCategoryMap(url: String, userAgent: String): Map<String, String> {
        val map = HashMap<String, String>()
        Net.get(url, userAgent, null).use { response ->
            JsonLists.forEachObject(response.body.byteStream()) { item ->
                val id = item.str("category_id")
                val name = item.str("category_name")
                if (id.isNotEmpty() && name.isNotEmpty()) map[id] = name
            }
        }
        return map
    }

    private fun getObject(url: String, userAgent: String): JsonObject {
        Net.get(url, userAgent, null).use { response ->
            val text = response.body.string().trim()
            if (text.isEmpty() || text.startsWith("[")) return JsonObject()
            val element = JsonParser.parseString(text)
            return if (element.isJsonObject) element.asJsonObject else JsonObject()
        }
    }

    fun api(source: SourceAccount, action: String?, vararg extra: Pair<String, String>): String {
        val server = normalize(source.server.orEmpty())
        val query = StringBuilder()
        query.append("username=").append(URLEncoder.encode(source.username.orEmpty(), Charsets.UTF_8))
        query.append("&password=").append(URLEncoder.encode(source.password.orEmpty(), Charsets.UTF_8))
        if (!action.isNullOrEmpty()) query.append("&action=").append(URLEncoder.encode(action, Charsets.UTF_8))
        for ((key, value) in extra) {
            query.append('&').append(URLEncoder.encode(key, Charsets.UTF_8))
            query.append('=').append(URLEncoder.encode(value, Charsets.UTF_8))
        }
        return "$server/player_api.php?$query"
    }

    private fun ext(extension: String): String {
        val value = extension.trim().trimStart('.')
        return value.ifEmpty { "mp4" }
    }
}

private fun Char.isAsciiLetterOrDigit(): Boolean =
    this in '0'..'9' || this in 'A'..'Z' || this in 'a'..'z'
