package com.titanplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class CoreTests {
    @Test
    fun m3uReadsAttributesCommasAndGuideUrl() {
        val text = """
            #EXTM3U url-tvg="http://guide.example/xmltv"
            #EXTINF:-1 tvg-id="bbc1" tvg-chno="1" group-title="UK" tvg-logo="http://logo",BBC One, HD
            http://example/bbc
        """.trimIndent()
        val playlist = M3uParser.parse(text)
        assertEquals("http://guide.example/xmltv", playlist.epgUrl)
        assertEquals(1, playlist.channels.size)
        assertEquals("BBC One, HD", playlist.channels[0].name)
        assertEquals("bbc1", playlist.channels[0].epgId)
        assertEquals(1, playlist.channels[0].number)
        assertEquals("UK", playlist.channels[0].group)
    }

    @Test
    fun jsonReadsWrappedArrayAndSkipsObjectsWithoutOne() {
        val wrapped = """{"js":{"data":[{"title":"${"a".repeat(20_000)}"},{"title":"two"}]}}"""
        val titles = ArrayList<String>()
        JsonLists.forEachObject(ByteArrayInputStream(wrapped.toByteArray())) { titles.add(it.str("title")) }
        assertEquals(2, titles.size)
        assertEquals(20_000, titles[0].length)
        assertEquals("two", titles[1])

        val none = ArrayList<String>()
        JsonLists.forEachObject(ByteArrayInputStream("""{"token":"abc"}""".toByteArray())) { none.add(it.toString()) }
        assertEquals(0, none.size)
        assertNull(none.firstOrNull())
    }

    @Test
    fun numberedChannelsSortFirst() {
        val channels = mutableListOf(Channel().apply { name = "Z"; number = 0 }, Channel().apply { name = "A"; number = 2 })
        XtreamClient.sortChannels(channels)
        assertEquals("A", channels[0].name)
    }

    @Test
    fun errorsHidePasswords() {
        val message = TextCodec.cleanError(IllegalStateException("GET http://host/player_api.php?username=u&password=secret failed"))
        assertEquals(true, message.contains("password=(hidden)"))
        assertEquals(false, message.contains("secret"))
    }

    @Test
    fun m3uSinglePassParsesCatchupFallbackAndUnquotedAttributes() {
        val text = """
            #EXTM3U
            #EXTGRP:Sports
            #EXTINF:-1 tvg-name="ESPN HD" tvg-chno=12 catchup="append" timeshift="7" catchup-source="?utc={utc}",
            http://example/espn
        """.trimIndent()
        val playlist = M3uParser.parse(text)
        assertEquals(1, playlist.channels.size)
        val ch = playlist.channels[0]
        assertEquals("ESPN HD", ch.name)
        assertEquals("Sports", ch.group)
        assertEquals(12, ch.number)
        assertEquals(true, ch.catchup)
        assertEquals("append", ch.catchupMode)
        assertEquals(7, ch.catchupDays)
        assertEquals("?utc={utc}", ch.catchupTemplate)
    }

    @Test
    fun finishM3uGeneratesExactSha256PrefixKey() {
        val source = SourceAccount().apply {
            id = "src1"
            name = "Test"
            kind = SourceKind.M3uUrl
        }
        val playlist = M3uParser.parse(
            """
            #EXTM3U
            #EXTINF:-1 tvg-chno="5",News
            http://example.com/live/news.ts
            """.trimIndent()
        )
        val catalog = CatalogService.finishM3u(source, playlist)
        assertEquals(1, catalog.channelList().size)
        val expectedHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest("http://example.com/live/news.ts".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it) }
            .take(16)
        assertEquals("src1:m3u:$expectedHash", catalog.channelList()[0].key)
    }

    @Test
    fun libraryStoreStreamsLibraryAndCatalogRoundTrip() {
        val dir = java.nio.file.Files.createTempDirectory("titan-store-test").toFile()
        try {
            val store = LibraryStore(dir)
            val lib = Library().apply {
                userAgent = "CustomAgent/2.0"
                networkCachingMs = 2500
                favoriteList().add("src1:live:42")
            }
            store.save(lib.snapshot())
            val loadedLib = store.load()
            assertEquals("CustomAgent/2.0", loadedLib.userAgent)
            assertEquals(2500, loadedLib.networkCachingMs)
            assertEquals(listOf("src1:live:42"), loadedLib.favoriteList())

            val catalog = SourceCatalog().apply {
                sourceId = "src1"
                sourceName = "Demo"
                channelList().add(Channel().apply { key = "src1:live:42"; name = "Demo TV"; number = 42 })
            }
            store.saveCatalog(catalog)
            val loadedCatalog = store.loadCatalog("src1")
            assertEquals("Demo", loadedCatalog?.sourceName)
            assertEquals(1, loadedCatalog?.channelList()?.size)
            assertEquals("Demo TV", loadedCatalog?.channelList()?.get(0)?.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sourceValidatorChecksUrlUsernamePasswordAndMac() {
        // Xtream requires valid URL + username + password
        assertEquals(SourceValidator.Field.Url, SourceValidator.validate(SourceKind.Xtream, "", "u", "p", "").errorField)
        assertEquals(SourceValidator.Field.Url, SourceValidator.validate(SourceKind.Xtream, "http://bad host", "u", "p", "").errorField)
        assertEquals(SourceValidator.Field.Username, SourceValidator.validate(SourceKind.Xtream, "demo.tv:8080", "", "p", "").errorField)
        assertEquals(SourceValidator.Field.Password, SourceValidator.validate(SourceKind.Xtream, "demo.tv:8080", "u", "", "").errorField)
        val okXtream = SourceValidator.validate(SourceKind.Xtream, "demo.tv:8080", "user", "pass", "")
        assertEquals(true, okXtream.isValid)
        assertEquals("http://demo.tv:8080", okXtream.normalizedUrl)

        // M3U requires valid URL and paired optional credentials
        assertEquals(SourceValidator.Field.Password, SourceValidator.validate(SourceKind.M3uUrl, "https://tv.test/list.m3u", "u", "", "").errorField)
        assertEquals(SourceValidator.Field.Username, SourceValidator.validate(SourceKind.M3uUrl, "https://tv.test/list.m3u", "", "p", "").errorField)
        assertEquals(true, SourceValidator.validate(SourceKind.M3uUrl, "https://tv.test/list.m3u", "", "", "").isValid)
        assertEquals(true, SourceValidator.validate(SourceKind.M3uUrl, "https://tv.test/list.m3u", "u", "p", "").isValid)

        // Stalker requires valid URL + 12-hex MAC
        assertEquals(SourceValidator.Field.Mac, SourceValidator.validate(SourceKind.Stalker, "portal.test/c", "", "", "1234").errorField)
        val okStalker = SourceValidator.validate(SourceKind.Stalker, "portal.test/c", "", "", "001a79aabbcc")
        assertEquals(true, okStalker.isValid)
        assertEquals("00:1A:79:AA:BB:CC", okStalker.normalizedMac)
    }

    @Test
    fun ftsPrefixQuerySanitizesSpecialChars() {
        assertEquals("name:espn* name:hd*", com.titanplayer.data.TitanDatabase.buildFtsPrefixQuery("ESPN - HD!"))
        assertEquals("name:bbc* name:1*", com.titanplayer.data.TitanDatabase.buildFtsPrefixQuery("  BBC:1  "))
        assertNull(com.titanplayer.data.TitanDatabase.buildFtsPrefixQuery("   ---   "))
    }

    @Test
    fun textCodecApi25SafeBase64AndTimestamps() {
        // "Evening News" in Base64 -> "RXZlbmluZyBOZXdz"
        assertEquals("Evening News", TextCodec.epgTitle("RXZlbmluZyBOZXdz"))
        assertEquals("Plain Show Title", TextCodec.epgTitle("Plain Show Title"))
        // 2026-01-01 00:00:00 UTC = 1767225600000L
        assertEquals(1767225600000L, TextCodec.fromXtream("2026-01-01 00:00:00", null))
        assertEquals(1767225600000L, TextCodec.fromXtream(null, "1767225600"))
    }
}
