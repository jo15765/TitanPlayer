package com.titanplayer.core

class ParsedChannel {
    var name: String = "Channel"
    var group: String = "Uncategorized"
    var logo: String? = null
    var epgId: String? = null
    var url: String = ""
    var number: Int = 0
    var catchup: Boolean = false
    var catchupDays: Int = 0
    var catchupMode: String = ""
    var catchupTemplate: String = ""
}

class M3uPlaylist {
    var epgUrl: String? = null
    val channels: MutableList<ParsedChannel> = ArrayList()
}

object M3uParser {
    fun parse(text: String): M3uPlaylist = parse(text.lineSequence())

    fun parse(lines: Sequence<String>): M3uPlaylist {
        val playlist = M3uPlaylist()
        var pendingGroup: String? = null
        var current: ParsedChannel? = null
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTM3U", ignoreCase = true)) {
                playlist.epgUrl = attribute(line, "url-tvg") ?: attribute(line, "x-tvg-url")
                continue
            }
            if (line.startsWith("#EXTGRP:", ignoreCase = true)) {
                pendingGroup = line.substring(8).trim()
                continue
            }
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                current = parseExtInf(line)
                if ((current.group.isBlank() || current.group == "Uncategorized") && !pendingGroup.isNullOrBlank()) {
                    current.group = pendingGroup
                }
                continue
            }
            if (line.startsWith("#")) continue
            val item = current ?: continue
            item.url = line
            item.catchup = item.catchupMode.isNotEmpty() || item.catchupDays > 0 || item.catchupTemplate.isNotEmpty()
            if (item.url.isNotBlank()) playlist.channels.add(item)
            current = null
        }
        return playlist
    }

    fun parseExtInf(line: String): ParsedChannel {
        val colon = line.indexOf(':')
        val body = if (colon >= 0) line.substring(colon + 1) else line
        val (meta, name) = splitName(body)
        val channel = ParsedChannel()
        channel.name = name.trim().ifEmpty { "Channel" }
        var tvgName: String? = null
        var catchupDays: Int? = null
        var timeshift: Int? = null
        var index = 0
        val length = meta.length
        while (index < length) {
            while (index < length && (meta[index].isWhitespace() || meta[index] == ',')) index++
            if (index >= length) break
            val keyStart = index
            while (index < length && meta[index] != '=' && !meta[index].isWhitespace()) index++
            if (index >= length || meta[index] != '=') {
                while (index < length && !meta[index].isWhitespace()) index++
                continue
            }
            val key = meta.substring(keyStart, index)
            index++ // skip '='
            if (index >= length) break
            val value: String
            if (meta[index] == '"' || meta[index] == '\'') {
                val quote = meta[index]
                val valStart = index + 1
                val valEnd = meta.indexOf(quote, valStart)
                if (valEnd < 0) {
                    value = meta.substring(valStart)
                    index = length
                } else {
                    value = meta.substring(valStart, valEnd)
                    index = valEnd + 1
                }
            } else {
                val valStart = index
                while (index < length && !meta[index].isWhitespace()) index++
                value = meta.substring(valStart, index)
            }
            when {
                key.equals("tvg-logo", ignoreCase = true) ->
                    if (channel.logo == null) channel.logo = value.trim().ifEmpty { null }
                key.equals("tvg-id", ignoreCase = true) ->
                    if (channel.epgId == null) channel.epgId = value.trim().ifEmpty { null }
                key.equals("group-title", ignoreCase = true) ->
                    if (channel.group == "Uncategorized") channel.group = value.trim().ifEmpty { "Uncategorized" }
                key.equals("catchup", ignoreCase = true) ->
                    if (channel.catchupMode.isEmpty()) channel.catchupMode = value
                key.equals("catchup-source", ignoreCase = true) ->
                    if (channel.catchupTemplate.isEmpty()) channel.catchupTemplate = value
                key.equals("catchup-days", ignoreCase = true) ->
                    if (catchupDays == null) catchupDays = value.toIntOrNull()
                key.equals("timeshift", ignoreCase = true) ->
                    if (timeshift == null) timeshift = value.toIntOrNull()
                key.equals("tvg-chno", ignoreCase = true) ->
                    if (channel.number == 0) channel.number = value.toIntOrNull() ?: 0
                key.equals("tvg-name", ignoreCase = true) ->
                    if (tvgName == null) tvgName = value.trim().ifEmpty { null }
            }
        }
        channel.catchupDays = catchupDays ?: timeshift ?: 0
        if (channel.name == "Channel" && !tvgName.isNullOrEmpty()) {
            channel.name = tvgName
        }
        return channel
    }

    fun splitName(body: String): Pair<String, String> {
        var quoted = false
        var quote = '\u0000'
        for (i in body.indices) {
            val character = body[i]
            if (quoted) {
                if (character == quote) quoted = false
                continue
            }
            if (character == '"' || character == '\'') {
                quoted = true
                quote = character
                continue
            }
            if (character == ',') return body.substring(0, i) to body.substring(i + 1)
        }
        return body to ""
    }

    fun attribute(text: String, key: String): String? {
        val pattern = "$key="
        var index = 0
        while (index < text.length) {
            val found = text.indexOf(pattern, index, ignoreCase = true)
            if (found < 0) return null
            if (found > 0 && !text[found - 1].isWhitespace() && text[found - 1] != '#' && text[found - 1] != ',') {
                index = found + pattern.length
                continue
            }
            val value = found + pattern.length
            if (value >= text.length) return null
            if (text[value] == '"' || text[value] == '\'') {
                val mark = text[value]
                val end = text.indexOf(mark, value + 1)
                return if (end < 0) text.substring(value + 1) else text.substring(value + 1, end)
            }
            var bare = value
            while (bare < text.length && !text[bare].isWhitespace()) bare++
            return text.substring(value, bare)
        }
        return null
    }
}
