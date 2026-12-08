package com.titanplayer.tv

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.extractor.DefaultExtractorsFactory
import com.titanplayer.core.Net

@OptIn(UnstableApi::class)
class PlayerEngine(
    context: Context,
    bufferMs: Int,
    hardwareDecoding: Boolean = true,
    private val onPlaybackError: ((message: String, retrying: Boolean) -> Unit)? = null
) {
    private val http = OkHttpDataSource.Factory(Net.playerClient)
    private val hlsFactory = HlsMediaSource.Factory(http)
        .setAllowChunklessPreparation(true)
    private val mainHandler = Handler(Looper.getMainLooper())
    val player: ExoPlayer

    private var lastUrl: String? = null
    private var lastUserAgent: String = ""
    private var lastReferer: String? = null
    private var retryCount = 0
    private var released = false

    private val retryRunnable = Runnable {
        if (released) return@Runnable
        val url = lastUrl ?: return@Runnable
        startInternal(url, lastUserAgent, lastReferer, resetRetry = false)
    }

    init {
        val cache = bufferMs.coerceIn(500, 15_000)
        // Fast initial start (~750ms-1000ms) paired with an aggressive 6s minBuffer
        // so ExoPlayer prefetches upcoming HLS/TS segments immediately and avoids
        // the 3-second post-start rebuffer freeze on live IPTV streams.
        val startBuffer = cache.coerceIn(750, 2_000)
        val rebuffer = (startBuffer + 750).coerceIn(1_500, 3_000)
        val minBuffer = maxOf(cache * 3, 6_000)
        val maxBuffer = maxOf(minBuffer * 3, 30_000)
        val load = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
            .setBufferDurationsMs(minBuffer, maxBuffer, startBuffer, rebuffer)
            .setBackBuffer(5_000, true)
            .setTargetBufferBytes(C.LENGTH_UNSET)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val renderers = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .apply {
                if (!hardwareDecoding) {
                    setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                        val all = MediaCodecSelector.DEFAULT.getDecoderInfos(
                            mimeType,
                            requiresSecureDecoder,
                            requiresTunnelingDecoder
                        )
                        val sw = all.filter { it.softwareOnly }
                        if (sw.isNotEmpty()) sw + all.filterNot { it.softwareOnly } else all
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    forceEnableMediaCodecAsynchronousQueueing()
                }
            }
        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        player = ExoPlayer.Builder(context, renderers)
            .setLoadControl(load)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http, extractors))
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        player.playWhenReady = true
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    retryCount = 0
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (released) return
                if (retryCount < MAX_RETRIES && lastUrl != null) {
                    retryCount++
                    onPlaybackError?.invoke("Stream interrupted — reconnecting…", true)
                    mainHandler.removeCallbacks(retryRunnable)
                    mainHandler.postDelayed(retryRunnable, RETRY_DELAY_MS)
                } else {
                    val reason = when (error.errorCode) {
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Stream offline or unreachable"
                        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "Stream unavailable (HTTP error)"
                        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                        PlaybackException.ERROR_CODE_DECODING_FAILED -> "Codec error — try toggling Hardware decoding"
                        else -> "Unable to play stream (${error.errorCodeName})"
                    }
                    onPlaybackError?.invoke(reason, false)
                }
            }
        })
    }

    fun play(url: String, userAgent: String, referer: String?) {
        startInternal(url, userAgent, referer, resetRetry = true)
    }

    private fun startInternal(url: String, userAgent: String, referer: String?, resetRetry: Boolean) {
        mainHandler.removeCallbacks(retryRunnable)
        lastUrl = url
        lastUserAgent = userAgent
        lastReferer = referer
        if (resetRetry) retryCount = 0
        val agent = userAgent.trim().ifEmpty { "TitanPlayer/1.0" }
        http.setUserAgent(agent)
        val headers = LinkedHashMap<String, String>(1)
        val ref = referer?.trim().orEmpty()
        if (ref.isNotEmpty()) headers["Referer"] = ref
        http.setDefaultRequestProperties(headers)
        player.stop()
        player.clearMediaItems()
        val mediaItem = MediaItem.fromUri(url)
        if (url.contains(".m3u8", ignoreCase = true)) {
            player.setMediaSource(hlsFactory.createMediaSource(mediaItem))
        } else {
            player.setMediaItem(mediaItem)
        }
        player.prepare()
        player.play()
    }

    fun pause() {
        mainHandler.removeCallbacks(retryRunnable)
        player.pause()
    }

    fun release() {
        released = true
        mainHandler.removeCallbacks(retryRunnable)
        player.release()
    }

    companion object {
        private const val MAX_RETRIES = 1
        private const val RETRY_DELAY_MS = 1_000L
    }
}
