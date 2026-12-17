package com.autolyrics

import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.content.SharedPreferences
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import com.autolyrics.ui.LyricsAdapter
import android.net.Uri
import android.widget.Toast
import com.autolyrics.media.MediaListenerService
import com.autolyrics.media.MediaTracker
import com.autolyrics.model.AlbumColors
import com.autolyrics.model.LyricsState
import com.autolyrics.model.LyricsStatus
import com.autolyrics.service.FloatingLyricsService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var mediaTracker: MediaTracker
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private lateinit var rootLayout: LinearLayout
    private lateinit var appBar: LinearLayout
    private lateinit var tvAppTitle: TextView
    private lateinit var tvAppSubtitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnPermission: Button
    private lateinit var ivAlbumArt: ImageView
    private lateinit var tvTrack: TextView
    private lateinit var tvSource: TextView
    /** Status messages (no song, loading...); the lyrics themselves are in [rvLyrics]. */
    private lateinit var tvLyrics: TextView
    private lateinit var rvLyrics: RecyclerView
    private lateinit var lyricsLayout: LinearLayoutManager
    private val lyricsAdapter = LyricsAdapter()
    private lateinit var delayBar: LinearLayout
    private lateinit var tvDelay: TextView
    private lateinit var divider: View
    private lateinit var fontSettingsPanel: LinearLayout
    private lateinit var tvFontSize: TextView
    private lateinit var switchAaKaraoke: SwitchCompat
    private lateinit var switchFloatingWidget: SwitchCompat
    private lateinit var btnFloatingWidget: Button
    private lateinit var btnJumpToCurrent: Button
    private lateinit var prefs: SharedPreferences
    private var lastScrolledIndex = -1
    private var currentColors: AlbumColors? = null
    private var lyricsFontSizeSp = 16
    private var lyricsFontFamily = "sans-serif"
    private var userScrolling = false

    /** Track whose lyrics the list shows, to start each new song at the top. */
    private var shownTrack: Any? = null

    private lateinit var btnTapSync: Button
    private lateinit var tvSyncStatus: TextView
    private var tapSyncActive = false
    private var tapSyncTargetLineIndex = -1
    private var tapSyncOffsets = mutableListOf<Long>()

    private val fontButtons = mutableMapOf<String, Button>()
    private val scrollResetRunnable = Runnable {
        userScrolling = false
        btnJumpToCurrent.visibility = View.GONE
        val state = mediaTracker.state.value
        if (state.status == LyricsStatus.FOUND && state.currentIndex >= 0) {
            lastScrolledIndex = state.currentIndex
            scrollToLine(state.currentIndex, smooth = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mediaTracker = MediaTracker.getInstance(this)
        prefs = getSharedPreferences("auto_lyrics_prefs", MODE_PRIVATE)

        rootLayout = findViewById(R.id.root_layout)
        appBar = findViewById(R.id.layout_app_bar)
        tvAppTitle = findViewById(R.id.tv_app_title)
        tvAppSubtitle = findViewById(R.id.tv_app_subtitle)
        tvStatus = findViewById(R.id.tv_status)
        btnPermission = findViewById(R.id.btn_permission)
        ivAlbumArt = findViewById(R.id.iv_album_art)
        tvTrack = findViewById(R.id.tv_track)
        tvSource = findViewById(R.id.tv_source)
        tvLyrics = findViewById(R.id.tv_lyrics)
        rvLyrics = findViewById(R.id.rv_lyrics)
        lyricsLayout = LinearLayoutManager(this)
        rvLyrics.layoutManager = lyricsLayout
        rvLyrics.adapter = lyricsAdapter
        rvLyrics.itemAnimator = null // rows change several times per second: no fade
        delayBar = findViewById(R.id.layout_delay)
        tvDelay = findViewById(R.id.tv_delay)
        divider = findViewById(R.id.divider)

        ivAlbumArt.clipToOutline = true
        btnJumpToCurrent = findViewById(R.id.btn_jump_to_current)

        setupScrollDetection()

        btnPermission.setOnClickListener {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        }

        findViewById<Button>(R.id.btn_delay_minus).setOnClickListener {
            mediaTracker.adjustOffset(-100)
        }
        findViewById<Button>(R.id.btn_delay_plus).setOnClickListener {
            mediaTracker.adjustOffset(100)
        }
        findViewById<Button>(R.id.btn_delay_reset).setOnClickListener {
            mediaTracker.resetOffset()
        }

        fontSettingsPanel = findViewById(R.id.layout_font_settings)
        tvFontSize = findViewById(R.id.tv_font_size)

        lyricsFontSizeSp = prefs.getInt("lyrics_font_size", 16)
        lyricsFontFamily = prefs.getString("lyrics_font_family", "sans-serif") ?: "sans-serif"

        applyFontSettings()

        findViewById<ImageButton>(R.id.btn_settings_toggle).setOnClickListener {
            fontSettingsPanel.visibility = if (fontSettingsPanel.visibility == View.VISIBLE)
                View.GONE else View.VISIBLE
        }

        findViewById<Button>(R.id.btn_performance_mode).setOnClickListener {
            startActivity(Intent(this, PerformanceActivity::class.java))
        }

        findViewById<Button>(R.id.btn_font_size_minus).setOnClickListener {
            if (lyricsFontSizeSp > 12) {
                lyricsFontSizeSp -= 2
                saveFontSettings()
                applyFontSettings()
            }
        }
        findViewById<Button>(R.id.btn_font_size_plus).setOnClickListener {
            if (lyricsFontSizeSp < 28) {
                lyricsFontSizeSp += 2
                saveFontSettings()
                applyFontSettings()
            }
        }

        val btnSans = findViewById<Button>(R.id.btn_font_sans)
        val btnSerif = findViewById<Button>(R.id.btn_font_serif)
        val btnMono = findViewById<Button>(R.id.btn_font_mono)
        val btnCursive = findViewById<Button>(R.id.btn_font_cursive)

        fontButtons["sans-serif"] = btnSans
        fontButtons["serif"] = btnSerif
        fontButtons["monospace"] = btnMono
        fontButtons["cursive"] = btnCursive

        btnSans.setOnClickListener { selectFont("sans-serif") }
        btnSerif.setOnClickListener { selectFont("serif") }
        btnMono.setOnClickListener { selectFont("monospace") }
        btnCursive.setOnClickListener { selectFont("cursive") }

        updateFontButtonHighlights()

        switchAaKaraoke = findViewById(R.id.switch_aa_karaoke)
        switchAaKaraoke.isChecked = prefs.getBoolean("aa_karaoke_enabled", true)

        switchAaKaraoke.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("aa_karaoke_enabled", isChecked).apply()
        }

        btnFloatingWidget = findViewById(R.id.btn_floating_widget)
        switchFloatingWidget = findViewById(R.id.switch_floating_widget)

        btnFloatingWidget.setOnClickListener {
            toggleFloatingWidget(!isFloatingWidgetRunning())
        }

        switchFloatingWidget.setOnClickListener {
            toggleFloatingWidget(switchFloatingWidget.isChecked)
        }

        btnTapSync = findViewById(R.id.btn_tap_sync)
        tvSyncStatus = findViewById(R.id.tv_sync_status)

        btnTapSync.setOnClickListener { onTapSyncPressed() }

        findViewById<Button>(R.id.btn_quick_minus_1s).setOnClickListener {
            mediaTracker.adjustOffset(-1000)
            showSyncStatus("Offset: ${formatOffset(mediaTracker.state.value.offsetMs)}")
        }
        findViewById<Button>(R.id.btn_quick_minus_half).setOnClickListener {
            mediaTracker.adjustOffset(-500)
            showSyncStatus("Offset: ${formatOffset(mediaTracker.state.value.offsetMs)}")
        }
        findViewById<Button>(R.id.btn_quick_plus_half).setOnClickListener {
            mediaTracker.adjustOffset(500)
            showSyncStatus("Offset: ${formatOffset(mediaTracker.state.value.offsetMs)}")
        }
        findViewById<Button>(R.id.btn_quick_plus_1s).setOnClickListener {
            mediaTracker.adjustOffset(1000)
            showSyncStatus("Offset: ${formatOffset(mediaTracker.state.value.offsetMs)}")
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                mediaTracker.state.collect { state ->
                    updatePermissionUi()
                    updateDelayDisplay(state.offsetMs)
                    updateAlbumArt(state)
                    applyThemeColors(state.albumColors)

                    if (state.track != null) {
                        val artistText = if (state.track.artist.isNotBlank())
                            state.track.artist else "Unknown Artist"
                        tvTrack.text = "${state.track.title}\n$artistText"
                        tvTrack.visibility = View.VISIBLE
                    } else {
                        tvTrack.text = ""
                        tvTrack.visibility = View.GONE
                    }

                    if (state.source.isNotBlank()) {
                        tvSource.text = state.source
                        tvSource.visibility = View.VISIBLE
                    } else {
                        tvSource.visibility = View.GONE
                    }

                    renderLyrics(state)
                }
            }
        }
    }

    /** Status message, or the lyrics list (synced: follows the song; plain: scrolled by hand). */
    private fun renderLyrics(state: LyricsState) {
        val message = when (state.status) {
            LyricsStatus.NO_MEDIA -> "Play a song to see lyrics here.\n\nLyrics will also appear on Android Auto."
            LyricsStatus.LOADING -> "Loading lyrics…"
            LyricsStatus.NOT_FOUND -> "No lyrics found for this track."
            LyricsStatus.ERROR -> "No connection.\nLyrics will load when you're back online."
            LyricsStatus.PLAIN_ONLY, LyricsStatus.FOUND ->
                if (state.lines.isEmpty()) "No lyrics found for this track." else null
        }
        if (message != null) {
            tvLyrics.text = message
            tvLyrics.visibility = View.VISIBLE
            rvLyrics.visibility = View.GONE
            btnJumpToCurrent.visibility = View.GONE
            shownTrack = null
            return
        }
        tvLyrics.visibility = View.GONE
        rvLyrics.visibility = View.VISIBLE

        val plain = state.status == LyricsStatus.PLAIN_ONLY
        lyricsAdapter.setLines(state.lines, plain, if (plain) "Lyrics are not synced · scroll to read" else null)
        if (state.track != shownTrack) {
            shownTrack = state.track
            lastScrolledIndex = -1
            userScrolling = false
            handler.removeCallbacks(scrollResetRunnable)
            btnJumpToCurrent.visibility = View.GONE
            lyricsLayout.scrollToPositionWithOffset(0, 0)
        }
        if (plain) {
            lyricsAdapter.setCurrent(-1, -1)
            return
        }

        lyricsAdapter.setCurrent(state.currentIndex, state.currentWordIndex)
        if (state.currentIndex != lastScrolledIndex && state.currentIndex >= 0) {
            lastScrolledIndex = state.currentIndex
            if (!userScrolling) scrollToLine(state.currentIndex, smooth = true)
        }
    }

    private fun updateAlbumArt(state: LyricsState) {
        val art = state.albumArt
        if (art != null) {
            ivAlbumArt.setImageBitmap(art)
            ivAlbumArt.visibility = View.VISIBLE
        } else {
            ivAlbumArt.setImageDrawable(null)
            ivAlbumArt.visibility = View.GONE
        }
    }

    private fun applyThemeColors(colors: AlbumColors?) {
        if (colors == currentColors) return
        currentColors = colors

        if (colors != null) {
            val gradient = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(colors.dominant, colors.dominantDark)
            )
            rootLayout.background = gradient

            appBar.setBackgroundColor(lighten(colors.dominant, 1.3f))
            delayBar.setBackgroundColor(lighten(colors.dominantDark, 1.2f))
            divider.setBackgroundColor(lighten(colors.dominant, 1.8f))

            tvAppTitle.setTextColor(colors.textPrimary)
            tvAppSubtitle.setTextColor(colors.textDim)
            tvTrack.setTextColor(colors.vibrant)
            tvLyrics.setTextColor(colors.textPrimary)
        } else {
            rootLayout.setBackgroundColor(DEFAULT_BG)
            appBar.setBackgroundColor(DEFAULT_APP_BAR)
            delayBar.setBackgroundColor(DEFAULT_DELAY_BAR)
            divider.setBackgroundColor(DEFAULT_DIVIDER)

            tvAppTitle.setTextColor(Color.parseColor("#E0E0FF"))
            tvAppSubtitle.setTextColor(Color.parseColor("#8888AA"))
            tvTrack.setTextColor(Color.parseColor("#BB86FC"))
            tvLyrics.setTextColor(Color.parseColor("#CCCCDD"))
        }
        updateLyricsStyle()
    }

    private fun updateLyricsStyle() {
        val colors = currentColors
        lyricsAdapter.setStyle(
            sizeSp = lyricsFontSizeSp.toFloat(),
            typeface = Typeface.create(lyricsFontFamily, Typeface.NORMAL),
            text = colors?.textPrimary ?: Color.parseColor("#CCCCDD"),
            dim = colors?.textDim ?: DEFAULT_DIM,
            highlight = colors?.vibrant ?: DEFAULT_HIGHLIGHT
        )
    }

    private fun lighten(color: Int, factor: Float): Int {
        val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun updateDelayDisplay(offsetMs: Long) {
        val sign = when {
            offsetMs > 0 -> "+"
            else -> ""
        }
        tvDelay.text = "Song sync: ${sign}${offsetMs}ms"
    }

    override fun onResume() {
        super.onResume()
        updatePermissionUi()
        updateFloatingWidgetUi()
    }

    private fun isFloatingWidgetRunning(): Boolean {
        val running = FloatingLyricsService.isRunning
        val prefRunning = prefs.getBoolean("floating_widget_running", false)
        if (!running && prefRunning) {
            prefs.edit().putBoolean("floating_widget_running", false).apply()
        }
        return running
    }

    private fun toggleFloatingWidget(enable: Boolean) {
        if (enable) {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(
                    this,
                    "Please grant 'Display over other apps' permission",
                    Toast.LENGTH_LONG
                ).show()
                updateFloatingWidgetUi()
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } catch (e: Exception) {
                    Toast.makeText(this, "Error opening overlay settings", Toast.LENGTH_SHORT).show()
                }
                return
            }
            try {
                val serviceIntent = Intent(this, FloatingLyricsService::class.java)
                ContextCompat.startForegroundService(this, serviceIntent)
                Toast.makeText(this, "Floating lyrics window started", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Could not start overlay: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        } else {
            val serviceIntent = Intent(this, FloatingLyricsService::class.java)
            stopService(serviceIntent)
            prefs.edit().putBoolean("floating_widget_running", false).apply()
            Toast.makeText(this, "Floating lyrics window stopped", Toast.LENGTH_SHORT).show()
        }
        handler.postDelayed({ updateFloatingWidgetUi() }, 300)
    }

    private fun updateFloatingWidgetUi() {
        val isRunning = isFloatingWidgetRunning()
        switchFloatingWidget.isChecked = isRunning
        if (isRunning) {
            btnFloatingWidget.backgroundTintList = android.content.res.ColorStateList.valueOf(
                Color.parseColor("#4A2A6E")
            )
            btnFloatingWidget.setTextColor(Color.parseColor("#EEDDFF"))
        } else {
            btnFloatingWidget.backgroundTintList = android.content.res.ColorStateList.valueOf(
                Color.parseColor("#2A2A3E")
            )
            btnFloatingWidget.setTextColor(Color.parseColor("#CCCCDD"))
        }
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    private fun updatePermissionUi() {
        val enabled = isNotificationListenerEnabled()
        if (enabled) {
            tvStatus.visibility = View.GONE
            btnPermission.visibility = View.GONE
        } else {
            tvStatus.text = "⚠  Notification access required"
            tvStatus.setBackgroundResource(R.drawable.bg_status_warn)
            tvStatus.visibility = View.VISIBLE
            btnPermission.visibility = View.VISIBLE
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        )
        val component = ComponentName(this, MediaListenerService::class.java)
        return flat?.contains(component.flattenToString()) == true
    }

    private fun setupScrollDetection() {
        rvLyrics.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                // Only the user's finger starts DRAGGING (our own scrolls are SETTLING).
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    handler.removeCallbacks(scrollResetRunnable)
                    if (mediaTracker.state.value.status == LyricsStatus.FOUND) {
                        userScrolling = true
                        btnJumpToCurrent.visibility = View.VISIBLE
                    }
                } else if (newState == RecyclerView.SCROLL_STATE_IDLE && userScrolling) {
                    // Follow the song again after a while without touching.
                    handler.removeCallbacks(scrollResetRunnable)
                    handler.postDelayed(scrollResetRunnable, 8000)
                }
            }
        })

        btnJumpToCurrent.setOnClickListener {
            handler.removeCallbacks(scrollResetRunnable)
            scrollResetRunnable.run()
        }
    }

    /** Scrolls so that lyric line [index] sits about a third of the way down the list. */
    private fun scrollToLine(index: Int, smooth: Boolean) {
        val position = lyricsAdapter.positionOf(index)
        val offset = rvLyrics.height / 3
        if (!smooth || rvLyrics.height == 0) {
            lyricsLayout.scrollToPositionWithOffset(position, offset)
            return
        }
        val scroller = object : LinearSmoothScroller(this) {
            override fun calculateDtToFit(
                viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int, snapPreference: Int
            ): Int = (boxStart + offset) - viewStart

            override fun calculateSpeedPerPixel(displayMetrics: android.util.DisplayMetrics): Float =
                60f / displayMetrics.densityDpi
        }
        scroller.targetPosition = position
        lyricsLayout.startSmoothScroll(scroller)
    }

    private fun selectFont(family: String) {
        lyricsFontFamily = family
        saveFontSettings()
        applyFontSettings()
        updateFontButtonHighlights()
    }

    private fun saveFontSettings() {
        prefs.edit()
            .putInt("lyrics_font_size", lyricsFontSizeSp)
            .putString("lyrics_font_family", lyricsFontFamily)
            .apply()
    }

    private fun applyFontSettings() {
        tvLyrics.textSize = lyricsFontSizeSp.toFloat()
        tvLyrics.typeface = Typeface.create(lyricsFontFamily, Typeface.NORMAL)
        tvFontSize.text = "${lyricsFontSizeSp}sp"
        updateLyricsStyle()
    }

    private fun updateFontButtonHighlights() {
        val selectedTint = Color.parseColor("#3A3A5E")
        val normalTint = Color.parseColor("#2A2A3E")
        fontButtons.forEach { (family, button) ->
            button.backgroundTintList = android.content.res.ColorStateList.valueOf(
                if (family == lyricsFontFamily) selectedTint else normalTint
            )
        }
    }

    private fun onTapSyncPressed() {
        val state = mediaTracker.state.value
        if (state.status != LyricsStatus.FOUND || !state.isPlaying) {
            showSyncStatus("Play a synced song first")
            return
        }

        if (!tapSyncActive) {
            tapSyncActive = true
            tapSyncOffsets.clear()
            val nextIdx = (state.currentIndex + 1).coerceAtMost(state.lines.size - 1)
            tapSyncTargetLineIndex = nextIdx
            setTapSyncActiveStyle(true)
            btnTapSync.text = "⏎  TAP when you hear it (1/3)"
            val lineText = state.lines.getOrNull(nextIdx)?.text?.take(60) ?: "…"
            showSyncStatus("Listen for:\n\"$lineText\"")
        } else {
            val targetLine = state.lines.getOrNull(tapSyncTargetLineIndex)
            if (targetLine != null && targetLine.timeMs > 0) {
                // Lyrics time = player position + offset, so the line heard now at rawPos
                // needs offset = line time - rawPos (the sign used to be reversed).
                val rawPos = getCurrentRawPositionMs()
                tapSyncOffsets.add(targetLine.timeMs - rawPos)
            }

            if (tapSyncOffsets.size >= 3) {
                val avgOffset = tapSyncOffsets.average().toLong()
                mediaTracker.setOffset(avgOffset)
                showSyncStatus("Synced! Offset: ${formatOffset(avgOffset)}")
                tapSyncActive = false
                setTapSyncActiveStyle(false)
                btnTapSync.text = "Tap to Sync"
            } else {
                tapSyncTargetLineIndex = (tapSyncTargetLineIndex + 1).coerceAtMost(state.lines.size - 1)
                btnTapSync.text = "⏎  TAP when you hear it (${tapSyncOffsets.size + 1}/3)"
                val lineText = state.lines.getOrNull(tapSyncTargetLineIndex)?.text?.take(60) ?: "…"
                showSyncStatus("Listen for:\n\"$lineText\"")
            }
        }
    }

    private fun setTapSyncActiveStyle(active: Boolean) {
        if (active) {
            btnTapSync.backgroundTintList = android.content.res.ColorStateList.valueOf(
                Color.parseColor("#4A2A6E")
            )
            btnTapSync.setTextColor(Color.parseColor("#EEDDFF"))
        } else {
            btnTapSync.backgroundTintList = android.content.res.ColorStateList.valueOf(
                Color.parseColor("#2A2A3E")
            )
            btnTapSync.setTextColor(Color.parseColor("#CCCCDD"))
        }
    }

    private fun getCurrentRawPositionMs(): Long {
        return try {
            mediaTracker.getCurrentPositionMs() - mediaTracker.state.value.offsetMs
        } catch (_: Exception) { 0L }
    }

    private val hideSyncStatusRunnable = Runnable {
        if (!tapSyncActive) {
            tvSyncStatus.visibility = View.GONE
        }
    }

    private fun showSyncStatus(text: String) {
        tvSyncStatus.text = text
        tvSyncStatus.visibility = View.VISIBLE
        handler.removeCallbacks(hideSyncStatusRunnable)
        handler.postDelayed(hideSyncStatusRunnable, 8000)
    }

    private fun formatOffset(ms: Long): String {
        val sign = if (ms >= 0) "+" else ""
        return "${sign}${ms}ms"
    }

    companion object {
        private val DEFAULT_BG = Color.parseColor("#121212")
        private val DEFAULT_APP_BAR = Color.parseColor("#1E1E2E")
        private val DEFAULT_DELAY_BAR = Color.parseColor("#1A1A2A")
        private val DEFAULT_DIVIDER = Color.parseColor("#2A2A3A")
        private val DEFAULT_HIGHLIGHT = Color.parseColor("#FFD54F")
        private val DEFAULT_DIM = Color.parseColor("#99FFFFFF")
    }
}
