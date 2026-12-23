package id.filekit.app.plugin.viewer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface

/** Plays one file with Android's MediaPlayer, and stops when a call comes in or the headphones are pulled out. */
class Player(private val context: Context, private val events: Events) {

    interface Events {
        fun onReady()
        fun onSize(width: Int, height: Int)
        /** Playing started, paused or ended. */
        fun onState()
        fun onEnd()
        fun onFailed()
    }

    private var player: MediaPlayer? = null
    private var ready = false
    /** What the person wants; playing starts as soon as the file is ready. */
    private var wanted = false
    private var startAt = 0
    var speed = 1f
        private set

    var surface: Surface? = null
        set(value) {
            field = value
            runCatching { player?.setSurface(value) }
        }

    val isPlaying get() = ready && runCatching { player?.isPlaying }.getOrNull() == true
    val duration get() = if (ready) maxOf(0, player?.duration ?: 0) else 0
    val position get() = if (ready) runCatching { player?.currentPosition }.getOrNull() ?: 0 else startAt

    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) pause()
        }
        .build()
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = pause()
    }
    private var listening = false

    fun open(uri: Uri, at: Int, play: Boolean) {
        close()
        wanted = play
        startAt = at
        val mine = MediaPlayer()
        player = mine
        mine.setOnPreparedListener {
            if (player !== mine) return@setOnPreparedListener
            ready = true
            if (startAt > 0) mine.seekTo(startAt)
            events.onReady()
            if (wanted) play()
        }
        mine.setOnVideoSizeChangedListener { _, w, h -> if (player === mine) events.onSize(w, h) }
        mine.setOnCompletionListener {
            if (player !== mine) return@setOnCompletionListener
            wanted = false
            quiet()
            events.onState()
            events.onEnd()
        }
        mine.setOnErrorListener { _, _, _ ->
            if (player === mine) { close(); events.onFailed() }
            true
        }
        try {
            mine.setAudioAttributes(attributes)
            mine.setDataSource(context, uri)
            mine.setSurface(surface)
            mine.prepareAsync()
        } catch (e: Exception) {
            close()
            events.onFailed()
        }
    }

    fun play() {
        wanted = true
        val mine = player ?: return
        if (!ready) return
        // Without the focus a call or an alarm is using the sound.
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { wanted = false; return events.onState() }
        if (!listening) {
            context.registerReceiver(unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            listening = true
        }
        mine.start()
        applySpeed()
        events.onState()
    }

    fun pause() {
        wanted = false
        if (isPlaying) player?.pause()
        quiet()
        events.onState()
    }

    fun toggle() = if (isPlaying) pause() else play()

    fun seek(to: Int) {
        if (!ready) return
        val at = to.coerceIn(0, maxOf(0, duration))
        // The exact place, not only the nearest whole picture (Android 8 has this).
        player?.seekTo(at.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    fun nextSpeed() {
        speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]
        if (isPlaying) applySpeed()
    }

    /** Setting a speed also starts a paused player, so it waits until something plays. */
    private fun applySpeed() {
        val mine = player ?: return
        runCatching { mine.playbackParams = mine.playbackParams.setSpeed(speed) }
    }

    private fun quiet() {
        audio.abandonAudioFocusRequest(focus)
        if (listening) runCatching { context.unregisterReceiver(unplugged) }
        listening = false
    }

    fun close() {
        quiet()
        ready = false
        wanted = false
        player?.release()
        player = null
    }

    private companion object {
        val SPEEDS = floatArrayOf(1f, 1.25f, 1.5f, 2f, 0.5f).toList()
    }
}
