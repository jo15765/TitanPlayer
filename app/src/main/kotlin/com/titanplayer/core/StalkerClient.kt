package com.titanplayer.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.net.URI

class StalkerClient {
    @Volatile
    var token: String? = null
    private val session = Mutex()

    suspend fun load(source: SourceAccount): SourceCatalog {
        val catalog = SourceCatalog()
        catalog.sourceId = source.id
        catalog.sourceName = source.name
        val error = probe(source)
        catalog.error = error
        if (error != null) return catalog
        val portal = portal(source.server.orEmpty())
        val mac = normalizeMac(source.mac.orEmpty())
        coroutineScope {
            val genres = async(Dispatchers.IO) { genres(portal, mac) }
            val channels = async(Dispatchers.IO) { channels(source, portal, mac) }
            catalog.channelList().addAll(channels.await())
            val names = genres.await()
            for (channel in catalog.channelList()) {
                val group = names[channel.group].orEmpty()
                channel.group = group.ifEmpty { "Live" }
                channel.country = TextCodec.countryOf(channel.group)
            }
        }
        if (catalog.channelList().isEmpty()) catalog.error = "The portal returned no channels."
        XtreamClient.sortChannels(catalog.channelList())
        return catalog
    }

    suspend fun createLink(source: SourceAccount, cmd: String): String? = withContext(Dispatchers.IO) {
        val portalUrl = portal(source.server.orEmpty())
        val macAddr = normalizeMac(source.mac.orEmpty())
        val query = "type=itv&action=create_link&cmd=" + java.net.URLEncoder.encode(cmd, Charsets.UTF_8) + "&JsHttpRequest=1-xml"

        // Try with existing session token; if the portal rejects or returns empty (expired token),
        // force a fresh handshake once and retry.
        for (attempt in 0..1) {
            if (attempt == 1) token = null
            ensureToken(source)
            val link = runCatching {
                val root = sendObject(portalUrl, macAddr, query)
                val js = jsOf(root) ?: return@runCatching null
                val clean = cleanCmd(js.str("cmd"))
                if (clean.startsWith("http", true) || clean.startsWith("rtsp", true)) clean else null
            }.getOrNull()
            if (link != null) return@withContext link
        }
        null
    }

    suspend fun probe(source: SourceAccount): String? = withContext(Dispatchers.IO) {
        token = null
        val portal = portal(source.server.orEmpty())
        if (portal.isEmpty()) return@withContext "Enter the portal address."
        val root = sendObject(portal, normalizeMac(source.mac.orEmpty()), "type=stb&action=handshake&token=&prehash=false&JsHttpRequest=1-xml")
        token = jsOf(root)?.str("token")?.ifEmpty { null }
        if (token == null) "The portal did not accept this MAC address." else null
    }

    private suspend fun ensureToken(source: SourceAccount) {
        if (token != null) return
        session.withLock {
            if (token != null) return
            val error = probe(source)
            if (error != null) throw IllegalStateException(error)
        }
    }

    private fun genres(portal: String, mac: String): Map<String, String> {
        val map = HashMap<String, String>()
        try {
            val root = sendObject(portal, mac, "type=stb&action=get_genres&JsHttpRequest=1-xml")
            for (item in items(root)) {
                val id = item.str("id")
                val title = item.str("title")
                if (id.isNotEmpty() && title.isNotEmpty()) map[id] = title
            }
        } catch (_: Exception) {
        }
        return map
    }

    private fun channels(source: SourceAccount, portal: String, mac: String): List<Channel> {
        val list = ArrayList<Channel>()
        send(portal, mac, "type=itv&action=get_all_channels&force_ch_link_check=0&JsHttpRequest=1-xml").use { response ->
            JsonLists.forEachObject(response.body.byteStream()) { item ->
                val id = item.str("id")
                if (id.isEmpty()) return@forEachObject
                val channel = Channel()
                channel.key = source.id + ":stk:" + id
                channel.sourceId = source.id
                channel.name = item.str("name").trim().ifEmpty { "Channel" }
                channel.group = item.str("tv_genre_id")
                channel.logo = item.str("logo").trim().ifEmpty { null }
                channel.number = item.str("number").toIntOrNull() ?: 0
                channel.stalkerCmd = item.str("cmd")
                channel.epgId = id
                list.add(channel)
            }
        }
        return list
    }

    private fun sendObject(portal: String, mac: String, query: String): JsonObject {
        send(portal, mac, query).use { response ->
            val text = response.body.string().trim().ifEmpty { "{}" }
            val element = JsonParser.parseString(text)
            return if (element.isJsonObject) element.asJsonObject else JsonObject()
        }
    }

    private fun send(portal: String, mac: String, query: String): okhttp3.Response {
        val url = portal + (if (portal.contains('?')) "&" else "?") + query
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3")
            .header("X-User-Agent", "Model: MAG250; Link: Ethernet")
            .header("Cookie", "mac=$mac; stb_lang=en; timezone=UTC")
        val bearer = token
        if (!bearer.isNullOrEmpty()) builder.header("Authorization", "Bearer $bearer")
        val response = Net.client.newCall(builder.build()).execute()
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw java.io.IOException("HTTP $code")
        }
        return response
    }

    companion object {
        fun portal(server: String): String {
            val text = XtreamClient.normalize(server)
            if (text.isEmpty()) {
                val raw = server.trim().trimEnd('/')
                return if (raw.endsWith("portal.php", true)) raw else ""
            }
            var path = server.trim()
            if (!path.startsWith("http", true)) path = "http://$path"
            val uri = try {
                URI(path)
            } catch (_: Exception) {
                return "$text/portal.php"
            }
            var basePath = uri.rawPath?.trimEnd('/').orEmpty()
            val port = if (uri.port == -1) "" else ":${uri.port}"
            if (basePath.endsWith("portal.php", true)) return "${uri.scheme}://${uri.host}$port$basePath"
            if (basePath.endsWith("/c", true)) basePath = basePath.dropLast(2)
            return "${uri.scheme}://${uri.host}$port$basePath/portal.php"
        }

        fun normalizeMac(mac: String): String {
            val hex = mac.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }.uppercase()
            if (hex.length != 12) return mac.trim().uppercase()
            return hex.chunked(2).joinToString(":")
        }

        fun cleanCmd(cmd: String): String {
            val text = cmd.trim()
            val prefixes = arrayOf("ffmpeg ", "ffrt ", "ffrt2 ", "ffrt3 ", "ffrt4 ", "auto ")
            for (prefix in prefixes) {
                if (text.startsWith(prefix, true)) return text.substring(prefix.length).trim()
            }
            return text
        }

        private fun jsOf(root: JsonObject): JsonObject? {
            val js = root.get("js")
            return when {
                js != null && js.isJsonObject -> js.asJsonObject
                else -> root
            }
        }

        private fun items(root: JsonObject): List<JsonObject> {
            val js = root.get("js") ?: root
            val array = when {
                js.isJsonArray -> js.asJsonArray
                js.isJsonObject && js.asJsonObject.get("data")?.isJsonArray == true -> js.asJsonObject.getAsJsonArray("data")
                else -> return emptyList()
            }
            return array.mapNotNull { element: JsonElement -> if (element.isJsonObject) element.asJsonObject else null }
        }
    }
}
