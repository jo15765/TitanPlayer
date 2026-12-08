package com.titanplayer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest

object CatalogService {
    suspend fun load(source: SourceAccount, userAgent: String): SourceCatalog {
        return try {
            when (source.kind) {
                SourceKind.Xtream -> loadXtream(source, userAgent)
                SourceKind.M3uUrl -> loadM3uUrl(source, userAgent)
                SourceKind.M3uFile -> failed(source, "Choose a playlist address.")
                SourceKind.Stalker -> StalkerClient().load(source)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            failed(source, TextCodec.cleanError(error))
        }
    }

    private suspend fun loadXtream(source: SourceAccount, userAgent: String): SourceCatalog {
        val error = XtreamClient.probe(source, userAgent)
        if (error != null) return failed(source, error)
        return XtreamClient.load(source, userAgent)
    }

    private suspend fun loadM3uUrl(source: SourceAccount, userAgent: String): SourceCatalog = withContext(Dispatchers.IO) {
        Net.get(
            url = source.server.orEmpty(),
            userAgent = userAgent,
            referer = source.referer,
            username = source.username,
            password = source.password
        ).use { response ->
            response.body.charStream().buffered().use { reader ->
                val lines = generateSequence { reader.readLine() }
                finishM3u(source, M3uParser.parse(lines))
            }
        }
    }

    private val hexDigits = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F'
    )

    fun finishM3u(source: SourceAccount, parsed: M3uPlaylist): SourceCatalog {
        val catalog = SourceCatalog()
        catalog.sourceId = source.id
        catalog.sourceName = source.name
        catalog.discoveredEpgUrl = parsed.epgUrl
        val list = ArrayList<Channel>(parsed.channels.size)
        val sha256 = MessageDigest.getInstance("SHA-256")
        val hex = CharArray(16)
        val prefix = source.id + ":m3u:"
        for (item in parsed.channels) {
            sha256.reset()
            val bytes = sha256.digest(item.url.toByteArray(Charsets.UTF_8))
            for (i in 0 until 8) {
                val v = bytes[i].toInt() and 0xFF
                hex[i * 2] = hexDigits[v ushr 4]
                hex[i * 2 + 1] = hexDigits[v and 0x0F]
            }
            val channel = Channel()
            channel.key = prefix + String(hex)
            channel.sourceId = source.id
            channel.name = item.name
            channel.group = item.group.ifBlank { "Uncategorized" }
            channel.country = TextCodec.countryOf(item.group)
            channel.logo = item.logo
            channel.epgId = item.epgId
            channel.number = item.number
            channel.streamUrl = item.url
            channel.catchup = item.catchup
            channel.catchupDays = item.catchupDays
            channel.catchupMode = item.catchupMode
            channel.catchupTemplate = item.catchupTemplate
            list.add(channel)
        }
        XtreamClient.sortChannels(list)
        catalog.channels = list
        if (list.isEmpty()) catalog.error = "The playlist did not contain any channels."
        return catalog
    }

    private fun failed(source: SourceAccount, error: String): SourceCatalog {
        val catalog = SourceCatalog()
        catalog.sourceId = source.id
        catalog.sourceName = source.name
        catalog.error = error
        return catalog
    }
}
