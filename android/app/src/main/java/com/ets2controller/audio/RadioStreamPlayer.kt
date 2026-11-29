package com.ets2controller.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.ets2controller.network.RadioStation
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Plays ETS2 live_streams.sii HTTP/HTTPS/Shoutcast/Icecast stations directly on Android via Media3 ExoPlayer.
 */
@OptIn(UnstableApi::class)
class RadioStreamPlayer(
    context: Context,
    private val onStateChanged: (
        isPlaying: Boolean,
        isBuffering: Boolean,
        station: RadioStation?,
        nowPlaying: String?,
        error: String?
    ) -> Unit
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val resolveExec = Executors.newSingleThreadExecutor()
    private val playGen = AtomicInteger(0)

    private val httpFactory = DefaultHttpDataSource.Factory()
        .setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) ETS2Cockpit/2.0")
        .setConnectTimeoutMs(8000)
        .setReadTimeoutMs(8000)
        .setAllowCrossProtocolRedirects(true)

    private val exoPlayer: ExoPlayer = ExoPlayer.Builder(appContext)
        .setMediaSourceFactory(DefaultMediaSourceFactory(appContext).setDataSourceFactory(httpFactory))
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            true
        )
        .build()

    @Volatile private var currentStation: RadioStation? = null
    @Volatile private var isBuffering: Boolean = false
    @Volatile private var isPlaying: Boolean = false
    @Volatile private var nowPlayingTitle: String? = null
    @Volatile private var volume: Float = 0.85f
    @Volatile private var lastError: String? = null
    @Volatile private var released: Boolean = false

    init {
        exoPlayer.volume = volume
        exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                isPlaying = playbackState == Player.STATE_READY && exoPlayer.playWhenReady
                notifyUi()
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) isBuffering = false
                notifyUi()
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                val t = mediaMetadata.title?.toString()?.trim()
                val artist = mediaMetadata.artist?.toString()?.trim()
                nowPlayingTitle = when {
                    !artist.isNullOrBlank() && !t.isNullOrBlank() -> "$artist - $t"
                    !t.isNullOrBlank() -> t
                    else -> mediaMetadata.displayTitle?.toString()?.trim()
                }
                notifyUi()
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                isPlaying = false
                lastError = error.cause?.localizedMessage ?: error.message ?: "Stream unavailable"
                notifyUi()
            }
        })
    }

    fun play(station: RadioStation) {
        if (released) return
        val gen = playGen.incrementAndGet()
        currentStation = station
        nowPlayingTitle = null
        lastError = null
        isBuffering = true
        isPlaying = false
        notifyUi()

        val rawUrl = station.url.trim()
        if (rawUrl.endsWith(".m3u", true) || rawUrl.endsWith(".m3u8", true) || rawUrl.endsWith(".pls", true)) {
            resolveExec.execute {
                val resolved = resolvePlaylistUrl(rawUrl) ?: rawUrl
                mainHandler.post {
                    if (!released && playGen.get() == gen) {
                        startExoUrl(resolved)
                    }
                }
            }
        } else {
            runOnMain {
                if (!released && playGen.get() == gen) {
                    startExoUrl(rawUrl)
                }
            }
        }
    }

    private fun startExoUrl(url: String) {
        try {
            exoPlayer.stop()
            exoPlayer.setMediaItem(MediaItem.fromUri(url))
            exoPlayer.prepare()
            exoPlayer.volume = volume
            exoPlayer.playWhenReady = true
        } catch (e: Exception) {
            isBuffering = false
            isPlaying = false
            lastError = e.localizedMessage ?: "Playback failed"
            notifyUi()
        }
    }

    private fun resolvePlaylistUrl(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "ETS2Cockpit/2.0")
            }
            conn.inputStream.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.startsWith("http://", true) || line.startsWith("https://", true)) {
                        return line
                    }
                    if (line.startsWith("File1=", true)) {
                        val sub = line.substringAfter('=').trim()
                        if (sub.startsWith("http://", true) || sub.startsWith("https://", true)) return sub
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun togglePlayPause(fallbackStation: RadioStation? = null) {
        runOnMain {
            if (released) return@runOnMain
            if (exoPlayer.playbackState == Player.STATE_READY || exoPlayer.playbackState == Player.STATE_BUFFERING) {
                exoPlayer.playWhenReady = !exoPlayer.playWhenReady
                isPlaying = exoPlayer.playWhenReady && exoPlayer.playbackState == Player.STATE_READY
                notifyUi()
            } else {
                (currentStation ?: fallbackStation)?.let { play(it) }
            }
        }
    }

    fun pauseIfPlaying() {
        runOnMain {
            if (released) return@runOnMain
            playGen.incrementAndGet()
            exoPlayer.playWhenReady = false
            isPlaying = false
            isBuffering = false
            notifyUi()
        }
    }

    fun setVolume(vol: Float) {
        volume = vol.coerceIn(0f, 1f)
        runOnMain {
            if (!released) exoPlayer.volume = volume
        }
    }

    fun release() {
        released = true
        playGen.incrementAndGet()
        resolveExec.shutdownNow()
        runOnMain {
            exoPlayer.release()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    private fun notifyUi() {
        mainHandler.post {
            if (!released) {
                onStateChanged(isPlaying, isBuffering, currentStation, nowPlayingTitle, lastError)
            }
        }
    }
}
