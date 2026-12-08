package com.titanplayer.tv

import android.util.LruCache
import com.titanplayer.core.GuideProgram
import com.titanplayer.core.SourceAccount
import com.titanplayer.core.XtreamClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class EpgCache(
    maxEntries: Int = 256,
    private val ttlMs: Long = 120_000L,
    private val networkDelayMs: Long = 1_200L
) {
    private data class Entry(val fetchedAtMs: Long, val programs: List<GuideProgram>)

    private val cache = LruCache<Int, Entry>(maxEntries)

    suspend fun currentProgramTitle(source: SourceAccount, streamId: Int, userAgent: String): String? {
        val now = System.currentTimeMillis()
        val cached = cache.get(streamId)
        val programs = if (cached != null && now - cached.fetchedAtMs < ttlMs) {
            cached.programs
        } else {
            // Defer network EPG during rapid channel surfing so video segments aren't delayed.
            delay(networkDelayMs)
            withContext(Dispatchers.IO) {
                runCatching { XtreamClient.shortEpg(source, streamId, userAgent) }.getOrNull()
            }?.also { list ->
                cache.put(streamId, Entry(System.currentTimeMillis(), list))
            }
        }
        val checkTime = System.currentTimeMillis()
        return programs?.firstOrNull { it.startEpochMs <= checkTime && it.endEpochMs > checkTime }?.title
    }

    fun clear() {
        cache.evictAll()
    }
}
