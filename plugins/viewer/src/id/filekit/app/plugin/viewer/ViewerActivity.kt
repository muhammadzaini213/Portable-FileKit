package id.filekit.app.plugin.viewer

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import id.filekit.plugin.Protocol
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Looks at pictures and plays audio and video (spec/VIEWER.md). FileKit starts it with the files of
 * one kind in a folder; it reads them through temporary grants and changes nothing.
 */
class ViewerActivity : Activity(), Player.Events {

    private class Item(val uri: Uri, val kind: String)

    private var items = emptyList<Item>()
    private var index = 0
    private val item get() = items[index]
    private val isPicture get() = item.kind == "image"
    private val isVideo get() = item.kind == "video"

    /** This screen's resources, in FileKit's language and theme. */
    private lateinit var ui: Context
    private lateinit var player: Player
    private lateinit var stage: FrameLayout
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var title: TextView
    private lateinit var count: TextView
    private lateinit var picture: PictureView
    private lateinit var video: TextureView
    private lateinit var song: LinearLayout
    private lateinit var cover: ImageView
    private lateinit var songName: TextView
    private lateinit var songArtist: TextView
    private lateinit var problem: LinearLayout
    private lateinit var problemText: TextView
    private lateinit var seekRow: View
    private lateinit var seekBar: SeekBar
    private lateinit var timeNow: TextView
    private lateinit var timeAll: TextView
    private lateinit var playButton: ImageButton
    private lateinit var speedButton: TextView
    private var playerButtons = emptyList<View>()
    private lateinit var turnButton: View
    private lateinit var previousButton: View
    private lateinit var nextButton: View

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    /** Goes up with each file, so that a slow answer for an earlier one is dropped. */
    private var turn = 0
    private var barsShown = true
    private var dragging = false
    private var videoWidth = 0
    private var videoHeight = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val clip = intent.clipData
        val kinds = intent.getStringArrayExtra(Protocol.EXTRA_KINDS)
        if (clip == null || kinds == null || clip.itemCount == 0 || clip.itemCount != kinds.size) return finish()
        items = List(clip.itemCount) { Item(clip.getItemAt(it).uri ?: return finish(), kinds[it]) }
        index = (savedInstanceState?.getInt(KEY_INDEX) ?: intent.getIntExtra(Protocol.EXTRA_INDEX, 0)).coerceIn(items.indices)

        ui = themed()
        player = Player(this, this)
        setContentView(build())
        window.setBackgroundDrawable(ColorDrawable(ui.tint(R.color.bg)))
        // Dark icons on a light bar came with Android 6 (above) and 8 (below).
        val dark = ui.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        window.statusBarColor = if (dark || Build.VERSION.SDK_INT >= 23) ui.tint(R.color.bg) else Color.BLACK
        window.navigationBarColor = if (dark || Build.VERSION.SDK_INT >= 26) ui.tint(R.color.bg) else Color.BLACK
        showBars(true)
        show(index, at = savedInstanceState?.getInt(KEY_POSITION) ?: 0, play = savedInstanceState == null)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        if (items.isEmpty()) return
        out.putInt(KEY_INDEX, index)
        if (!isPicture) out.putInt(KEY_POSITION, player.position)
    }

    /**
     * Leaving the screen stops the sound: playing in the background needs a permission, and this
     * plugin has none. Only a song goes on when the screen of the phone turns off.
     */
    override fun onStop() {
        super.onStop()
        if (items.isEmpty()) return
        val screenOff = !(getSystemService(POWER_SERVICE) as PowerManager).isInteractive
        if (player.isPlaying && !(screenOff && item.kind == "audio")) player.pause()
        main.removeCallbacks(tick)
    }

    override fun onStart() {
        super.onStart()
        if (items.isNotEmpty() && !isPicture) onState()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (items.isNotEmpty()) player.close()
        worker.shutdownNow()
        super.onDestroy()
    }

    // --- Which file -------------------------------------------------------------------

    private fun go(step: Int, play: Boolean = true) {
        val next = index + step
        if (next in items.indices) show(next, at = 0, play = play)
    }

    private fun show(which: Int, at: Int, play: Boolean) {
        index = which
        turn++
        val mine = turn
        player.close()
        picture.show(null)
        cover.setImageDrawable(null)
        videoWidth = 0; videoHeight = 0
        val name = nameOf(item.uri)
        title.text = name
        count.text = "${index + 1} / ${items.size}"
        count.visibility = if (items.size > 1) View.VISIBLE else View.GONE
        problem.visibility = View.GONE
        picture.visibility = if (isPicture) View.VISIBLE else View.GONE
        picture.contentDescription = name
        video.visibility = if (isVideo) View.VISIBLE else View.GONE
        song.visibility = if (item.kind == "audio") View.VISIBLE else View.GONE
        seekRow.visibility = if (isPicture) View.GONE else View.VISIBLE
        playerButtons.forEach { it.visibility = if (isPicture) View.GONE else View.VISIBLE }
        turnButton.visibility = if (isPicture) View.VISIBLE else View.GONE
        enable(previousButton, index > 0)
        enable(nextButton, index < items.lastIndex)
        showBars(true)
        val uri = item.uri
        when (item.kind) {
            "image" -> worker.execute {
                // Out of memory counts as "cannot be shown" too.
                val drawable = try { Pictures.load(this, uri) } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
                main.post { if (turn == mine) { if (drawable != null) picture.show(drawable) else fail(R.string.cannot_show) } }
            }
            else -> {
                if (item.kind == "audio") aboutSong(uri, name, mine)
                showTime(at, 0)
                player.open(uri, at, play)
            }
        }
        onState()
    }

    private fun aboutSong(uri: Uri, name: String, mine: Int) {
        songName.text = name.substringBeforeLast('.')
        songArtist.visibility = View.GONE
        cover.setImageResource(R.drawable.ic_music)
        cover.imageTintList = ColorStateList.valueOf(ui.tint(R.color.accent_text))
        worker.execute {
            val found = MediaMetadataRetriever()
            try {
                found.setDataSource(this, uri)
                val named = found.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim().orEmpty()
                val artist = found.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim().orEmpty()
                val art = found.embeddedPicture?.let(::smallCover)
                main.post {
                    if (turn != mine) return@post
                    if (named.isNotEmpty()) songName.text = named
                    songArtist.text = artist
                    songArtist.visibility = if (artist.isEmpty()) View.GONE else View.VISIBLE
                    if (art != null) { cover.imageTintList = null; cover.setImageBitmap(art) }
                }
            } catch (e: Exception) {
                // No details: the file name is enough, and the player says if it cannot play it.
            } finally {
                runCatching { found.release() }
            }
        }
    }

    private fun smallCover(bytes: ByteArray) = BitmapFactory.Options().run {
        inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
        inSampleSize = 1
        while (maxOf(outWidth, outHeight) / inSampleSize > 1024) inSampleSize *= 2
        inJustDecodeBounds = false
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
    }

    private fun nameOf(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment.orEmpty()

    private fun fail(text: Int) {
        picture.visibility = View.GONE
        video.visibility = View.GONE
        song.visibility = View.GONE
        problemText.text = ui.getString(text)
        problem.visibility = View.VISIBLE
        showBars(true)
    }

    private fun openWith() {
        if (!isPicture) player.pause()
        val uri = item.uri
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, contentResolver.getType(uri) ?: "${item.kind}/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(view, ui.getString(R.string.open_with))
                // FileKit would only come back here.
                .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName("id.filekit.app", "id.filekit.app.OpenActivity"))))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, ui.getString(R.string.no_app), Toast.LENGTH_LONG).show()
        }
    }

    // --- What the player says -----------------------------------------------------------

    override fun onReady() = showTime(player.position, player.duration)

    override fun onSize(width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
        fitVideo()
    }

    override fun onState() {
        val playing = !isPicture && player.isPlaying
        playButton.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        playButton.contentDescription = ui.getString(if (playing) R.string.pause else R.string.play)
        // A film keeps the screen on; a song does not have to.
        if (playing && isVideo) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        main.removeCallbacks(tick)
        main.removeCallbacks(hide)
        if (playing) {
            main.post(tick)
            hideSoon()
        } else {
            if (!isPicture && player.duration > 0) showTime(player.position, player.duration)
            showBars(true)
        }
    }

    /** The next song follows by itself; a film stops at its end. */
    override fun onEnd() {
        if (item.kind == "audio" && index < items.lastIndex) go(1)
    }

    override fun onFailed() = fail(R.string.cannot_play)

    private val tick = object : Runnable {
        override fun run() {
            if (!dragging) showTime(player.position, player.duration)
            main.postDelayed(this, 250)
        }
    }

    private fun showTime(now: Int, all: Int) {
        seekBar.max = maxOf(1, all)
        seekBar.progress = now
        timeNow.text = clock(now)
        timeAll.text = clock(all)
    }

    private fun clock(ms: Int): String {
        val s = ms / 1000
        return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }

    private fun fitVideo() {
        if (videoWidth <= 0 || videoHeight <= 0 || stage.width == 0) return
        val scale = minOf(stage.width / videoWidth.toFloat(), stage.height / videoHeight.toFloat())
        val w = (videoWidth * scale).toInt()
        val h = (videoHeight * scale).toInt()
        val now = video.layoutParams
        if (now.width != w || now.height != h) video.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    // --- The bars -------------------------------------------------------------------------

    /** Hidden bars give a picture or a film the whole screen; a tap brings them back. */
    private fun showBars(shown: Boolean) {
        barsShown = shown
        topBar.visibility = if (shown) View.VISIBLE else View.INVISIBLE
        bottomBar.visibility = if (shown) View.VISIBLE else View.INVISIBLE
        val dark = ui.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        if (!dark) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        if (!shown) flags = flags or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = flags
    }

    private val hide = Runnable { showBars(false) }

    private fun hideSoon() {
        main.removeCallbacks(hide)
        // With a screen reader nothing disappears by itself.
        val reader = (getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager).isTouchExplorationEnabled
        if (isVideo && player.isPlaying && !reader) main.postDelayed(hide, 3500)
    }

    private fun toggleBars() {
        if (item.kind == "audio" || problem.visibility == View.VISIBLE) return
        showBars(!barsShown)
        if (barsShown) hideSoon()
    }

    private fun seekBy(ms: Int) {
        player.seek(player.position + ms)
        if (!player.isPlaying) showTime((player.position + ms).coerceIn(0, player.duration), player.duration)
        hideSoon()
    }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        if (items.isEmpty()) return super.onKeyDown(code, event)
        val done: (() -> Unit)? = when (code) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> { -> go(1) }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { -> go(-1) }
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (isPicture) { -> go(1) } else null
            KeyEvent.KEYCODE_DPAD_LEFT -> if (isPicture) { -> go(-1) } else null
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_SPACE ->
                if (isPicture) null else { -> player.toggle() }
            KeyEvent.KEYCODE_MEDIA_PLAY -> if (isPicture) null else { -> player.play() }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> if (isPicture) null else { -> player.pause() }
            else -> null
        }
        done?.invoke() ?: return super.onKeyDown(code, event)
        return true
    }

    // --- Building the screen ----------------------------------------------------------------

    /** FileKit's language and theme are settings of the app, so they come with the intent. */
    private fun themed(): Context {
        val config = Configuration(resources.configuration)
        intent.getStringExtra(Protocol.EXTRA_LANGUAGE)?.let { config.setLocale(Locale.forLanguageTag(it)) }
        val night = when (intent.getStringExtra(Protocol.EXTRA_THEME)) {
            "light" -> Configuration.UI_MODE_NIGHT_NO
            "dark" -> Configuration.UI_MODE_NIGHT_YES
            else -> config.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        return ContextThemeWrapper(createConfigurationContext(config), R.style.Theme_Viewer)
    }

    private fun dp(value: Int) = (value * ui.resources.displayMetrics.density).toInt()

    private fun text(size: Float, color: Int, bold: Boolean = false) = TextView(ui).apply {
        textSize = size
        setTextColor(ui.tint(color))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun iconButton(icon: Int, label: Int, run: () -> Unit) = ImageButton(ui).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(ui.tint(R.color.text))
        contentDescription = ui.getString(label)
        background = null
        setPadding(dp(12), dp(12), dp(12), dp(12))
        setOnClickListener { run() }
    }

    private fun enable(view: View, on: Boolean) {
        view.isEnabled = on
        view.alpha = if (on) 1f else 0.35f
        view.visibility = if (items.size > 1) View.VISIBLE else View.GONE
    }

    private fun build(): View {
        picture = PictureView(ui, ::toggleBars) { go(it) }
        video = TextureView(ui).apply {
            isOpaque = true
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) { player.surface = Surface(texture) }
                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) = Unit
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                    val old = player.surface
                    player.surface = null
                    old?.release()
                    return true
                }
            }
        }
        cover = ImageView(ui).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        songName = text(20f, R.color.text, bold = true).apply { gravity = Gravity.CENTER; maxLines = 3; ellipsize = TextUtils.TruncateAt.END }
        songArtist = text(15f, R.color.muted).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) }
        song = LinearLayout(ui).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), dp(16))
            addView(cover, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(songName)
            addView(songArtist)
        }
        problemText = text(16f, R.color.text).apply { gravity = Gravity.CENTER }
        problem = LinearLayout(ui).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(16), dp(32), dp(16))
            addView(problemText)
            addView(text(15f, R.color.on_accent, bold = true).apply {
                text = ui.getString(R.string.open_with)
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(20), 0, dp(20), 0)
                background = GradientDrawable().apply { setColor(ui.tint(R.color.accent)); cornerRadius = dp(24).toFloat() }
                isClickable = true
                isFocusable = true
                setOnClickListener { openWith() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
        }
        val fill = { FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT) }
        stage = FrameLayout(ui).apply {
            addView(video, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            addView(picture, fill())
            addView(song, fill())
            addView(problem, fill())
            setOnClickListener { toggleBars() }
            addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                if (r - l != or - ol || b - t != ob - ot) post { fitVideo() }
            }
        }
        topBar = buildTop()
        bottomBar = buildBottom()
        // Pictures and films lie under the bars and use the whole screen; the rest keeps clear of them.
        return FrameLayout(ui).apply {
            setBackgroundColor(ui.tint(R.color.bg))
            addView(stage, fill())
            addView(topBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))
            addView(bottomBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val (top, bottom) = topBar.height to bottomBar.height
                for (view in listOf(song, problem)) {
                    val margins = view.layoutParams as FrameLayout.LayoutParams
                    if (margins.topMargin != top || margins.bottomMargin != bottom) {
                        margins.topMargin = top
                        margins.bottomMargin = bottom
                        view.post { view.requestLayout() }
                    }
                }
            }
        }
    }

    private fun buildTop(): View {
        title = text(16f, R.color.text, bold = true).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.MIDDLE }
        count = text(12f, R.color.muted)
        turnButton = iconButton(R.drawable.ic_rotate, R.string.turn) { picture.turn() }
        return LinearLayout(ui).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setBackgroundColor(ui.tint(R.color.bg))
            isClickable = true // a tap on the bar is not a tap on the picture
            addView(iconButton(R.drawable.ic_back, R.string.back) { finish() })
            addView(LinearLayout(ui).apply {
                orientation = LinearLayout.VERTICAL
                addView(title)
                addView(count)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(turnButton)
            addView(iconButton(R.drawable.ic_open_with, R.string.open_with) { openWith() })
        }
    }

    private fun buildBottom(): View {
        timeNow = text(13f, R.color.muted)
        timeAll = text(13f, R.color.muted)
        seekBar = SeekBar(ui).apply {
            contentDescription = ui.getString(R.string.position)
            progressTintList = ColorStateList.valueOf(ui.tint(R.color.accent_text))
            thumbTintList = ColorStateList.valueOf(ui.tint(R.color.accent_text))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, byPerson: Boolean) {
                    if (!byPerson) return
                    timeNow.text = clock(value)
                    if (!dragging) player.seek(value) // the keys of a keyboard
                }
                override fun onStartTrackingTouch(bar: SeekBar) { dragging = true; main.removeCallbacks(hide) }
                override fun onStopTrackingTouch(bar: SeekBar) { dragging = false; player.seek(bar.progress); hideSoon() }
            })
        }
        seekRow = LinearLayout(ui).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), 0)
            addView(timeNow)
            addView(seekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(timeAll)
        }
        previousButton = iconButton(R.drawable.ic_previous, R.string.previous) { go(-1) }
        nextButton = iconButton(R.drawable.ic_next, R.string.next) { go(1) }
        val rewind = iconButton(R.drawable.ic_rewind, R.string.rewind) { seekBy(-10_000) }
        val forward = iconButton(R.drawable.ic_forward, R.string.forward) { seekBy(10_000) }
        playButton = iconButton(R.drawable.ic_play, R.string.play) { player.toggle() }.apply {
            imageTintList = ColorStateList.valueOf(ui.tint(R.color.on_accent))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ui.tint(R.color.accent)) }
        }
        speedButton = text(15f, R.color.text, bold = true).apply {
            text = speedLabel()
            contentDescription = "${ui.getString(R.string.speed)} ${speedLabel()}"
            gravity = Gravity.CENTER
            minWidth = dp(52)
            minHeight = dp(48)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                player.nextSpeed()
                text = speedLabel()
                contentDescription = "${ui.getString(R.string.speed)} ${speedLabel()}"
                hideSoon()
            }
        }
        playerButtons = listOf(rewind, playButton, forward, speedButton)
        return LinearLayout(ui).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.tint(R.color.bg))
            isClickable = true
            addView(seekRow)
            addView(LinearLayout(ui).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(8), dp(10))
                addView(previousButton)
                addView(rewind)
                addView(playButton, LinearLayout.LayoutParams(dp(56), dp(56)).apply { setMargins(dp(8), 0, dp(8), 0) })
                addView(forward)
                addView(nextButton)
                if (player.canChangeSpeed) addView(speedButton)
            })
        }
    }

    private fun speedLabel() = "${player.speed.toString().removeSuffix(".0")}×"

    private companion object {
        const val KEY_INDEX = "index"
        const val KEY_POSITION = "position"
    }
}

@Suppress("DEPRECATION")
private fun Context.tint(id: Int): Int = if (Build.VERSION.SDK_INT >= 23) getColor(id) else resources.getColor(id)
