package com.titanplayer.core

enum class SourceKind {
    Xtream,
    M3uUrl,
    M3uFile,
    Stalker
}

class SourceAccount {
    var id: String = java.util.UUID.randomUUID().toString().replace("-", "")
    var name: String? = ""
    var kind: SourceKind = SourceKind.Xtream
    var server: String? = ""
    var username: String? = ""
    var password: String? = ""
    var mac: String? = ""
    var epgUrl: String? = ""
    var referer: String? = ""
}

class Channel {
    var key: String? = ""
    var sourceId: String? = ""
    var name: String? = ""
    var group: String? = "Uncategorized"
    var country: String? = null
    var logo: String? = null
    var streamUrl: String? = ""
    var epgId: String? = null
    var number: Int = 0
    var providerStreamId: Int? = null
    var stalkerCmd: String? = null
    var catchup: Boolean = false
    var catchupDays: Int = 0
    var catchupMode: String? = ""
    var catchupTemplate: String? = ""

    fun label(favorite: Boolean): String {
        val title = name.orEmpty().trim().ifEmpty { "Channel" }
        val numbered = if (number > 0) "$number  $title" else title
        return if (favorite) "★  $numbered" else numbered
    }
}

class VodItem {
    var key: String? = ""
    var sourceId: String? = ""
    var name: String? = ""
    var category: String? = "Movies"
    var poster: String? = null
    var plot: String? = ""
    var year: String? = null
    var rating: String? = null
    var streamUrl: String? = ""
    var detailsLoaded: Boolean = false

    fun label(): String = name.orEmpty().trim().ifEmpty { "Movie" }
}

class SeriesItem {
    var key: String? = ""
    var sourceId: String? = ""
    var providerId: String? = ""
    var name: String? = ""
    var category: String? = "Series"
    var poster: String? = null
    var plot: String? = ""
    var detailsLoaded: Boolean = false
    var seasons: MutableList<SeasonItem>? = ArrayList()

    fun label(): String = name.orEmpty().trim().ifEmpty { "Series" }

    fun seasonList(): MutableList<SeasonItem> {
        if (seasons == null) seasons = ArrayList()
        return seasons!!
    }
}

class SeasonItem {
    var number: Int = 0
    var episodes: MutableList<EpisodeItem>? = ArrayList()

    fun episodeList(): MutableList<EpisodeItem> {
        if (episodes == null) episodes = ArrayList()
        return episodes!!
    }
}

class EpisodeItem {
    var id: String? = ""
    var number: Int = 0
    var title: String? = ""
    var plot: String? = ""
    var streamUrl: String? = ""

    fun label(season: Int): String {
        val name = title.orEmpty().trim().ifEmpty { "Episode $number" }
        return "S$season E$number  $name"
    }
}

class GuideProgram {
    var title: String? = ""
    var description: String? = ""
    var startEpochMs: Long = 0
    var endEpochMs: Long = 0
}

class SourceCatalog {
    var sourceId: String? = ""
    var sourceName: String? = ""
    var discoveredEpgUrl: String? = null
    var error: String? = null
    var channels: MutableList<Channel>? = ArrayList()
    var movies: MutableList<VodItem>? = ArrayList()
    var series: MutableList<SeriesItem>? = ArrayList()

    fun channelList(): MutableList<Channel> {
        if (channels == null) channels = ArrayList()
        return channels!!
    }

    fun movieList(): MutableList<VodItem> {
        if (movies == null) movies = ArrayList()
        return movies!!
    }

    fun seriesList(): MutableList<SeriesItem> {
        if (series == null) series = ArrayList()
        return series!!
    }

    fun hasMedia(): Boolean = channelList().isNotEmpty() || movieList().isNotEmpty() || seriesList().isNotEmpty()
}

class Library {
    var sources: MutableList<SourceAccount>? = ArrayList()
    var favorites: MutableList<String>? = ArrayList()
    var userAgent: String? = "TitanPlayer/1.0"
    var networkCachingMs: Int = 1000
    var hardwareDecoding: Boolean = true
    var lastChannelKey: String? = null
    var openLastChannel: Boolean = false

    fun ready() {
        if (sources == null) sources = ArrayList()
        if (favorites == null) favorites = ArrayList()
        if (userAgent.isNullOrBlank()) userAgent = "TitanPlayer/1.0"
        if (networkCachingMs !in 200..15_000) networkCachingMs = 1000
    }

    fun sourceList(): MutableList<SourceAccount> {
        ready()
        return sources!!
    }

    fun favoriteList(): MutableList<String> {
        ready()
        return favorites!!
    }

    fun snapshot(): Library = Library().also { copy ->
        copy.sources = ArrayList(sourceList())
        copy.favorites = ArrayList(favoriteList())
        copy.userAgent = userAgent
        copy.networkCachingMs = networkCachingMs
        copy.hardwareDecoding = hardwareDecoding
        copy.lastChannelKey = lastChannelKey
        copy.openLastChannel = openLastChannel
        copy.ready()
    }
}
