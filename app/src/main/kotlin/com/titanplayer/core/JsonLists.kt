package com.titanplayer.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackInputStream

object JsonLists {
    fun forEachObject(stream: InputStream, visit: (JsonObject) -> Unit) {
        val input = PushbackInputStream(BufferedInputStream(stream, 16 * 1024), 3)
        val bom = ByteArray(3)
        val read = input.read(bom)
        if (!(read == 3 && bom[0] == 0xEF.toByte() && bom[1] == 0xBB.toByte() && bom[2] == 0xBF.toByte())) {
            if (read > 0) input.unread(bom, 0, read)
        }
        JsonReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
            reader.isLenient = true
            var found = false
            fun scan() {
                when (reader.peek()) {
                    JsonToken.BEGIN_ARRAY -> {
                        reader.beginArray()
                        val take = !found
                        if (take) found = true
                        while (reader.hasNext()) {
                            if (take && reader.peek() == JsonToken.BEGIN_OBJECT) {
                                val element = JsonParser.parseReader(reader)
                                if (element.isJsonObject) visit(element.asJsonObject)
                            } else {
                                scan()
                            }
                        }
                        reader.endArray()
                    }
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            reader.nextName()
                            if (found) reader.skipValue() else scan()
                        }
                        reader.endObject()
                    }
                    JsonToken.END_DOCUMENT -> Unit
                    else -> reader.skipValue()
                }
            }
            while (reader.peek() != JsonToken.END_DOCUMENT && !found) scan()
        }
    }
}

fun JsonObject.str(name: String): String {
    val element = get(name) ?: return ""
    if (!element.isJsonPrimitive) return ""
    val primitive = element.asJsonPrimitive
    return when {
        primitive.isBoolean -> if (primitive.asBoolean) "1" else "0"
        primitive.isNumber -> primitive.asNumber.toString().removeSuffix(".0")
        else -> primitive.asString
    }
}
