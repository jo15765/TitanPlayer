package com.titanplayer.core

import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.titanplayer.data.TitanDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object CloudSyncClient {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val sseClient = Net.client.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    data class CloudConfig(
        val apiUrl: String,
        val email: String,
        val revision: Long
    ) {
        val isLinked: Boolean get() = apiUrl.isNotBlank() && email.contains("@")
    }

    data class CloudSyncSummary(
        val unchanged: Boolean,
        val revision: Long,
        val liveCount: Int = 0,
        val movieCount: Int = 0,
        val seriesCount: Int = 0
    )

    fun normalizeBaseUrl(raw: String): String {
        var text = raw.trim().trimEnd('/')
        if (text.isEmpty()) return ""
        if (!text.startsWith("http://", true) && !text.startsWith("https://", true)) {
            text = "https://$text"
        }
        return text
    }

    suspend fun linkEmail(
        apiUrl: String,
        email: String,
        deviceCode: String,
        deviceName: String
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(apiUrl)
            require(base.isNotEmpty()) { "Enter your Cloud API URL." }
            val bodyJson = """{"email":${jsonQuote(email.trim().lowercase())},"deviceCode":${jsonQuote(deviceCode)},"deviceName":${jsonQuote(deviceName)}}"""
            val req = Request.Builder()
                .url("$base/api/tv/link")
                .post(bodyJson.toRequestBody(jsonMedia))
                .build()
            Net.client.newCall(req).execute().use { res ->
                val text = res.body.string()
                val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                if (!res.isSuccessful) {
                    val err = obj?.str("error").orEmpty().ifEmpty { "HTTP ${res.code}" }
                    throw IllegalStateException(err)
                }
                obj?.get("revision")?.asLong ?: 1L
            }
        }
    }

    /**
     * Streams GET /api/tv/sync directly from the gzip-compressed HTTP/2 response into SQLite
     * via Gson's streaming JsonReader with O(1) memory usage (safe for 100k+ channels on low-RAM TVs).
     */
    suspend fun pullSyncToDb(
        apiUrl: String,
        email: String,
        deviceCode: String,
        sinceRevision: Long,
        db: TitanDatabase
    ): Result<CloudSyncSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(apiUrl)
            val qEmail = URLEncoder.encode(email.trim().lowercase(), Charsets.UTF_8.name())
            val qDev = URLEncoder.encode(deviceCode, Charsets.UTF_8.name())
            val req = Request.Builder()
                .url("$base/api/tv/sync?email=$qEmail&deviceCode=$qDev&sinceRevision=$sinceRevision")
                .get()
                .build()

            Net.client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    val text = res.body.string()
                    val err = runCatching { JsonParser.parseString(text).asJsonObject.str("error") }
                        .getOrNull().orEmpty().ifEmpty { "HTTP ${res.code}" }
                    throw IllegalStateException(err)
                }

                var unchanged = false
                var revision = sinceRevision
                var bufferMs = 1000
                var hwDecode = true
                var openLast = false
                var userAgent = "TitanPlayer/1.0"
                var liveCount = 0
                var movieCount = 0
                var seriesCount = 0

                JsonReader(
                    InputStreamReader(BufferedInputStream(res.body.byteStream(), 32 * 1024), Charsets.UTF_8)
                ).use { reader ->
                    reader.isLenient = true
                    db.runCloudSyncTransaction { writer ->
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "unchanged" -> unchanged = reader.nextBoolean()
                                "revision" -> revision = reader.nextLong()
                                "settings" -> {
                                    if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                        reader.beginObject()
                                        while (reader.hasNext()) {
                                            when (reader.nextName()) {
                                                "network_caching_ms" -> bufferMs = reader.nextIntOrDefault(1000)
                                                "hardware_decoding" -> hwDecode = reader.nextBooleanOrDefault(true)
                                                "open_last_channel" -> openLast = reader.nextBooleanOrDefault(false)
                                                "user_agent" -> userAgent = reader.nextStringOrEmpty().ifEmpty { "TitanPlayer/1.0" }
                                                else -> reader.skipValue()
                                            }
                                        }
                                        reader.endObject()
                                    } else {
                                        reader.skipValue()
                                    }
                                }
                                "favorites" -> {
                                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                        reader.beginArray()
                                        while (reader.hasNext()) {
                                            val key = reader.nextStringOrEmpty()
                                            if (key.isNotEmpty()) writer.addFavorite(key)
                                        }
                                        reader.endArray()
                                    } else {
                                        reader.skipValue()
                                    }
                                }
                                "sources" -> {
                                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                        reader.beginArray()
                                        while (reader.hasNext()) {
                                            val src = readSourceObject(reader)
                                            if (src != null && src.id.isNotBlank()) writer.addSource(src)
                                        }
                                        reader.endArray()
                                    } else {
                                        reader.skipValue()
                                    }
                                }
                                "items" -> {
                                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                        reader.beginArray()
                                        while (reader.hasNext()) {
                                            when (streamItemObject(reader, writer)) {
                                                "live" -> liveCount++
                                                "movie" -> movieCount++
                                                "series" -> seriesCount++
                                            }
                                        }
                                        reader.endArray()
                                    } else {
                                        reader.skipValue()
                                    }
                                }
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()

                        if (unchanged) {
                            false
                        } else {
                            writer.setMetadata(revision, bufferMs, hwDecode, openLast, userAgent)
                            true
                        }
                    }
                }

                CloudSyncSummary(
                    unchanged = unchanged,
                    revision = revision,
                    liveCount = liveCount,
                    movieCount = movieCount,
                    seriesCount = seriesCount
                )
            }
        }
    }

    private fun readSourceObject(reader: JsonReader): SourceAccount? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        val acc = SourceAccount()
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "id" -> acc.id = reader.nextStringOrEmpty()
                "name" -> acc.name = reader.nextStringOrEmpty()
                "kind" -> acc.kind = runCatching { SourceKind.valueOf(reader.nextStringOrEmpty()) }.getOrDefault(SourceKind.Xtream)
                "server" -> acc.server = reader.nextStringOrEmpty()
                "username" -> acc.username = reader.nextStringOrEmpty()
                "password" -> acc.password = reader.nextStringOrEmpty()
                "mac" -> acc.mac = reader.nextStringOrEmpty()
                "epgUrl" -> acc.epgUrl = reader.nextStringOrEmpty()
                "referer" -> acc.referer = reader.nextStringOrEmpty()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return acc
    }

    private fun streamItemObject(reader: JsonReader, writer: TitanDatabase.CloudSyncWriter): String? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var kind = ""
        var sourceId = ""
        var itemKey = ""
        var providerId = ""
        var name = ""
        var groupName = ""
        var country: String? = null
        var logoUrl: String? = null
        var streamUrl = ""
        var epgId: String? = null
        var channelNum = 0
        var providerStreamId: Int? = null
        var stalkerCmd: String? = null
        var plot = ""
        var releaseYear: String? = null
        var rating: String? = null
        var catchup = false
        var catchupDays = 0
        var catchupMode = ""
        var catchupTemplate = ""

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "kind" -> kind = reader.nextStringOrEmpty()
                "source_id" -> sourceId = reader.nextStringOrEmpty()
                "item_key" -> itemKey = reader.nextStringOrEmpty()
                "provider_id" -> providerId = reader.nextStringOrEmpty()
                "name" -> name = reader.nextStringOrEmpty()
                "group_name" -> groupName = reader.nextStringOrEmpty()
                "country" -> country = reader.nextNullableString()
                "logo_url" -> logoUrl = reader.nextNullableString()
                "stream_url" -> streamUrl = reader.nextStringOrEmpty()
                "epg_id" -> epgId = reader.nextNullableString()
                "channel_num" -> channelNum = reader.nextIntOrDefault(0)
                "provider_stream_id" -> providerStreamId = reader.nextNullableInt()
                "stalker_cmd" -> stalkerCmd = reader.nextNullableString()
                "plot" -> plot = reader.nextStringOrEmpty()
                "release_year" -> releaseYear = reader.nextNullableString()
                "rating" -> rating = reader.nextNullableString()
                "catchup" -> catchup = reader.nextBooleanOrDefault(false)
                "catchup_days" -> catchupDays = reader.nextIntOrDefault(0)
                "catchup_mode" -> catchupMode = reader.nextStringOrEmpty()
                "catchup_template" -> catchupTemplate = reader.nextStringOrEmpty()
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        when (kind) {
            "live" -> {
                val ch = Channel().apply {
                    key = itemKey
                    this.sourceId = sourceId
                    this.name = name
                    group = groupName.ifEmpty { "Uncategorized" }
                    this.country = country
                    logo = logoUrl
                    this.streamUrl = streamUrl
                    this.epgId = epgId
                    number = channelNum
                    this.providerStreamId = providerStreamId
                    this.stalkerCmd = stalkerCmd
                    this.catchup = catchup
                    this.catchupDays = catchupDays
                    this.catchupMode = catchupMode
                    this.catchupTemplate = catchupTemplate
                }
                writer.addChannel(ch)
                return "live"
            }
            "movie" -> {
                val m = VodItem().apply {
                    key = itemKey
                    this.sourceId = sourceId
                    this.name = name
                    category = groupName.ifEmpty { "Movies" }
                    poster = logoUrl
                    this.plot = plot
                    year = releaseYear
                    this.rating = rating
                    this.streamUrl = streamUrl
                }
                writer.addMovie(m)
                return "movie"
            }
            "series" -> {
                val s = SeriesItem().apply {
                    key = itemKey
                    this.sourceId = sourceId
                    this.providerId = providerId
                    this.name = name
                    category = groupName.ifEmpty { "Series" }
                    poster = logoUrl
                    this.plot = plot
                }
                writer.addSeries(s)
                return "series"
            }
        }
        return null
    }

    suspend fun pushFavorite(apiUrl: String, email: String, channelKey: String, favorite: Boolean) {
        withContext(Dispatchers.IO) {
            runCatching {
                val base = normalizeBaseUrl(apiUrl)
                if (base.isEmpty() || !email.contains("@")) return@runCatching
                val body = """{"email":${jsonQuote(email.trim().lowercase())},"channelKey":${jsonQuote(channelKey)},"favorite":$favorite}"""
                val req = Request.Builder()
                    .url("$base/api/tv/favorites")
                    .post(body.toRequestBody(jsonMedia))
                    .build()
                Net.client.newCall(req).execute().close()
            }
        }
    }

    suspend fun listenEvents(
        apiUrl: String,
        email: String,
        onSyncEvent: suspend (revision: Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(apiUrl)
        if (base.isEmpty() || !email.contains("@")) return@withContext
        val qEmail = URLEncoder.encode(email.trim().lowercase(), Charsets.UTF_8.name())
        val url = "$base/api/tv/events?email=$qEmail"
        var backoffMs = 2_000L

        while (currentCoroutineContext().isActive) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "text/event-stream")
                    .build()
                sseClient.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) {
                        delay(backoffMs)
                        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                        return@use
                    }
                    backoffMs = 2_000L
                    val reader = BufferedReader(InputStreamReader(res.body.byteStream(), Charsets.UTF_8))
                    var currentEvent = ""
                    while (currentCoroutineContext().isActive) {
                        val line = reader.readLine() ?: break
                        when {
                            line.startsWith("event:") -> currentEvent = line.substring(6).trim()
                            line.startsWith("data:") && currentEvent == "sync" -> {
                                val data = line.substring(5).trim()
                                val rev = runCatching {
                                    JsonParser.parseString(data).asJsonObject.get("revision")?.asLong
                                }.getOrNull() ?: 0L
                                onSyncEvent(rev)
                            }
                            line.isEmpty() -> currentEvent = ""
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun JsonReader.nextStringOrEmpty(): String = when (peek()) {
        JsonToken.NULL -> { nextNull(); "" }
        JsonToken.STRING, JsonToken.NUMBER -> nextString()
        JsonToken.BOOLEAN -> nextBoolean().toString()
        else -> { skipValue(); "" }
    }

    private fun JsonReader.nextNullableString(): String? = nextStringOrEmpty().ifEmpty { null }

    private fun JsonReader.nextIntOrDefault(fallback: Int): Int = when (peek()) {
        JsonToken.NULL -> { nextNull(); fallback }
        JsonToken.NUMBER -> nextInt()
        JsonToken.STRING -> nextString().toIntOrNull() ?: fallback
        else -> { skipValue(); fallback }
    }

    private fun JsonReader.nextNullableInt(): Int? = when (peek()) {
        JsonToken.NULL -> { nextNull(); null }
        JsonToken.NUMBER -> nextInt()
        JsonToken.STRING -> nextString().toIntOrNull()
        else -> { skipValue(); null }
    }

    private fun JsonReader.nextBooleanOrDefault(fallback: Boolean): Boolean = when (peek()) {
        JsonToken.NULL -> { nextNull(); fallback }
        JsonToken.BOOLEAN -> nextBoolean()
        JsonToken.NUMBER -> nextInt() != 0
        JsonToken.STRING -> nextString().equals("true", true)
        else -> { skipValue(); fallback }
    }

    private fun jsonQuote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
