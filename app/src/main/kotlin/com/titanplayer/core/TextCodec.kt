package com.titanplayer.core

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

object TextCodec {
    private val xtreamTime: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
    }

    private val base64Table = IntArray(128) { -1 }.apply {
        for (i in 'A'..'Z') this[i.code] = i - 'A'
        for (i in 'a'..'z') this[i.code] = i - 'a' + 26
        for (i in '0'..'9') this[i.code] = i - '0' + 52
        this['+'.code] = 62
        this['/'.code] = 63
    }

    fun epgTitle(title: String?): String {
        val text = title?.trim().orEmpty()
        if (text.isEmpty() || text.contains(' ') || text.length < 8 || text.length % 4 != 0) return text
        val bytes = decodeBase64(text) ?: return text
        val decoded = String(bytes, Charsets.UTF_8).trim()
        if (decoded.isEmpty()) return text
        if (decoded.any { it.isISOControl() && it != '\n' && it != '\t' }) return text
        val letters = decoded.count { it.isLetterOrDigit() }
        return if (letters * 2 < decoded.length) text else decoded
    }

    fun countryOf(group: String?): String? {
        val value = group?.trim().orEmpty()
        val separator = value.indexOf(" | ")
        if (separator <= 0) return null
        val prefix = value.substring(0, separator).trim()
        return prefix.ifEmpty { null }
    }

    fun fromXtream(text: String?, unix: String?): Long? {
        unixMillis(unix)?.let { return it }
        unixMillis(text)?.let { return it }
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return try {
            xtreamTime.get()?.parse(raw)?.time
        } catch (_: Exception) {
            null
        }
    }

    fun cleanError(error: Throwable): String {
        if (error is java.io.IOException && error !is com.google.gson.JsonParseException) {
            val message = error.message.orEmpty()
            if (message.startsWith("HTTP ")) return message
            return "The server could not be reached."
        }
        if (error is com.google.gson.JsonParseException) return "The server returned an unexpected response."
        var message = error.message?.replace('\n', ' ').orEmpty().ifEmpty { "The request failed." }
        val secret = message.indexOf("password=", ignoreCase = true)
        if (secret >= 0) message = message.take(secret) + "password=(hidden)"
        return message.take(280)
    }

    private fun unixMillis(value: String?): Long? {
        val number = value?.trim()?.toLongOrNull() ?: return null
        return if (number < 10_000_000_000L) number * 1_000L else number
    }

    private fun decodeBase64(input: String): ByteArray? {
        val len = input.length
        if (len == 0 || len % 4 != 0) return null
        var padding = 0
        if (input[len - 1] == '=') padding++
        if (input[len - 2] == '=') padding++
        val out = ByteArray((len / 4) * 3 - padding)
        var outIdx = 0
        var i = 0
        while (i < len) {
            val c0 = base64Val(input[i])
            val c1 = base64Val(input[i + 1])
            val isPad2 = i + 2 >= len - padding && input[i + 2] == '='
            val isPad3 = i + 3 >= len - padding && input[i + 3] == '='
            val c2 = if (isPad2) 0 else base64Val(input[i + 2])
            val c3 = if (isPad3) 0 else base64Val(input[i + 3])
            if (c0 < 0 || c1 < 0 || c2 < 0 || c3 < 0) return null
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            if (outIdx < out.size) out[outIdx++] = ((triple shr 16) and 0xFF).toByte()
            if (outIdx < out.size) out[outIdx++] = ((triple shr 8) and 0xFF).toByte()
            if (outIdx < out.size) out[outIdx++] = (triple and 0xFF).toByte()
            i += 4
        }
        return out
    }

    private fun base64Val(c: Char): Int {
        val code = c.code
        return if (code in 0..127) base64Table[code] else -1
    }
}
