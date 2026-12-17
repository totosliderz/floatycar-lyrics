package com.autolyrics.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.autolyrics.MainActivity
import com.autolyrics.R
import com.autolyrics.media.MediaTracker
import com.autolyrics.model.LyricLine
import com.autolyrics.model.LyricsState
import com.autolyrics.model.LyricsStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

class FloatingLyricsService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var windowManager: WindowManager
    private lateinit var inflater: LayoutInflater
    private var floatingView: View? = null
    private var settingsView: View? = null
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var prefs: SharedPreferences

    private lateinit var tvTrackInfo: TextView
    private lateinit var tvLyricText: TextView
    private lateinit var svLyrics: ScrollView
    private lateinit var btnClose: View
    private lateinit var btnEdit: TextView
    private lateinit var btnResize: View
    private lateinit var btnOpenApp: ImageView
    private lateinit var btnOpenSource: ImageView
    private lateinit var layoutPersistentControls: View
    private lateinit var btnMediaPrev: TextView
    private lateinit var btnMediaPlayPause: TextView
    private lateinit var btnMediaNext: TextView

    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f
    private var initialWidth = 0
    private var initialHeight = 0
    private var isDragging = false

    private var showTrackInfo = true
    private var showControls = false
    private var lyricFontSizeSp = 14
    private var lyricColor = Color.parseColor("#FFD54F")
    private var bgAlpha = 238

    private var lastState: LyricsState = LyricsState()
    private var lastRenderKey: Any? = null
    private var plainMode = false
    private var plainTrack: Any? = null
    private var sourcePackage: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = getSharedPreferences("auto_lyrics_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("floating_widget_running", true).apply()

        showTrackInfo = prefs.getBoolean("floating_show_track_info", true)
        showControls = prefs.getBoolean("floating_show_controls", false)
        lyricFontSizeSp = prefs.getInt("floating_font_size_sp", 14)
        lyricColor = prefs.getInt("floating_lyric_color", Color.parseColor("#FFD54F"))
        bgAlpha = prefs.getInt("floating_bg_alpha", 238)

        startForegroundServiceNotification()
        setupFloatingWindow()
        observeLyrics()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundServiceNotification()
        return START_STICKY
    }

    private fun startForegroundServiceNotification() {
        val channelId = "floating_lyrics_channel"
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Floating Lyrics Overlay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows active lyrics in a floating window"
            }
            notificationManager.createNotificationChannel(channel)
        }

        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Auto Lyrics Floating Widget")
            .setContentText("Floating lyrics overlay is active")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private val overlayType: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun setupFloatingWindow() {
        try {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val contextThemeWrapper = ContextThemeWrapper(this, R.style.Theme_AutoLyrics)
            inflater = LayoutInflater.from(contextThemeWrapper)
            val view = inflater.inflate(R.layout.floating_lyrics_widget, null)

            tvTrackInfo = view.findViewById(R.id.tv_floating_track)
            tvLyricText = view.findViewById(R.id.tv_floating_lyric)
            svLyrics = view.findViewById(R.id.sv_floating_lyric)
            btnClose = view.findViewById(R.id.btn_close_floating)
            btnEdit = view.findViewById(R.id.btn_edit_floating)
            btnResize = view.findViewById(R.id.btn_resize_floating)
            btnOpenApp = view.findViewById(R.id.btn_open_app)
            btnOpenSource = view.findViewById(R.id.btn_open_source)
            layoutPersistentControls = view.findViewById(R.id.layout_persistent_controls)
            btnMediaPrev = view.findViewById(R.id.btn_media_prev)
            btnMediaPlayPause = view.findViewById(R.id.btn_media_play_pause)
            btnMediaNext = view.findViewById(R.id.btn_media_next)

            tvTrackInfo.visibility = if (showTrackInfo) View.VISIBLE else View.GONE
            layoutPersistentControls.visibility = if (showControls) View.VISIBLE else View.GONE

            tvLyricText.textSize = lyricFontSizeSp.toFloat()
            tvLyricText.setTextColor(lyricColor)
            view.background?.mutate()?.alpha = bgAlpha

            btnClose.setOnClickListener { stopSelf() }
            btnEdit.setOnClickListener { toggleSettingsPanel() }

            btnOpenApp.setOnClickListener {
                launchApp(packageManager.getLaunchIntentForPackage(packageName)
                    ?: Intent(this, MainActivity::class.java))
            }
            btnOpenSource.setOnClickListener {
                val pkg = sourcePackage ?: return@setOnClickListener
                launchApp(packageManager.getLaunchIntentForPackage(pkg))
            }

            val tracker = MediaTracker.getInstance(this)
            btnMediaPrev.setOnClickListener { tracker.skipToPrevious() }
            btnMediaPlayPause.setOnClickListener { tracker.playPause() }
            btnMediaNext.setOnClickListener { tracker.skipToNext() }

            // Re-fit the lyric lines whenever the window is resized.
            tvLyricText.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                if (r - l != or - ol || b - t != ob - ot) {
                    tvLyricText.post { renderLyrics(lastState) }
                }
            }

            val displayMetrics = resources.displayMetrics
            val defaultWidth = (280 * displayMetrics.density).toInt().coerceAtMost(displayMetrics.widthPixels - 32)
            val savedWidth = prefs.getInt("floating_width_px", defaultWidth)
                .coerceIn((180 * displayMetrics.density).toInt(), displayMetrics.widthPixels - 32)

            val savedHeight = prefs.getInt("floating_height_px", WindowManager.LayoutParams.WRAP_CONTENT)
            val targetHeight = if (savedHeight > 0) {
                savedHeight.coerceIn((80 * displayMetrics.density).toInt(), displayMetrics.heightPixels - 100)
            } else {
                WindowManager.LayoutParams.WRAP_CONTENT
            }

            val maxX = (displayMetrics.widthPixels - savedWidth).coerceAtLeast(0)
            val maxY = (displayMetrics.heightPixels - 100).coerceAtLeast(0)

            val savedX = prefs.getInt("floating_pos_x", 30).coerceIn(0, maxX)
            val savedY = prefs.getInt("floating_pos_y", 200).coerceIn(0, maxY)

            layoutParams = WindowManager.LayoutParams(
                savedWidth,
                targetHeight,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = savedX
                y = savedY
            }

            floatingView = view
            setupDragListener()
            setupResizeListener()

            windowManager.addView(view, layoutParams)
        } catch (e: Exception) {
            Log.e("FloatingLyricsService", "Error setting up overlay window", e)
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    applicationContext,
                    "Overlay error: ${e.localizedMessage}",
                    Toast.LENGTH_LONG
                ).show()
            }
            stopSelf()
        }
    }

    private fun launchApp(intent: Intent?) {
        if (intent == null) {
            Toast.makeText(this, "No se pudo abrir la app", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            Log.e("FloatingLyricsService", "Could not launch app", e)
            Toast.makeText(this, "No se pudo abrir la app", Toast.LENGTH_SHORT).show()
        }
    }

    // ── Settings panel (separate floating window) ──────────────────────────

    private fun toggleSettingsPanel() {
        if (settingsView != null) closeSettingsPanel() else openSettingsPanel()
    }

    private fun openSettingsPanel() {
        if (settingsView != null) return
        val panel = inflater.inflate(R.layout.floating_settings_panel, null)

        val btnToggleInfo = panel.findViewById<TextView>(R.id.btn_toggle_info)
        val btnToggleControls = panel.findViewById<TextView>(R.id.btn_toggle_controls)
        val tvFontSizeVal = panel.findViewById<TextView>(R.id.tv_font_size_val)
        val seekAlpha = panel.findViewById<SeekBar>(R.id.seek_bg_alpha)
        val tvAlphaVal = panel.findViewById<TextView>(R.id.tv_bg_alpha_val)

        fun refreshToggles() {
            btnToggleInfo.text = if (showTrackInfo) "🎵 Info ON" else "🎵 Info OFF"
            btnToggleControls.text = if (showControls) "⏯ Controles ON" else "⏯ Controles OFF"
        }
        refreshToggles()
        tvFontSizeVal.text = "${lyricFontSizeSp}sp"

        // Tap outside the card or on ✕ closes the panel.
        panel.findViewById<View>(R.id.settings_scrim).setOnClickListener { closeSettingsPanel() }
        panel.findViewById<View>(R.id.btn_settings_close).setOnClickListener { closeSettingsPanel() }

        btnToggleInfo.setOnClickListener {
            showTrackInfo = !showTrackInfo
            prefs.edit().putBoolean("floating_show_track_info", showTrackInfo).apply()
            tvTrackInfo.visibility = if (showTrackInfo) View.VISIBLE else View.GONE
            refreshToggles()
        }
        btnToggleControls.setOnClickListener {
            showControls = !showControls
            prefs.edit().putBoolean("floating_show_controls", showControls).apply()
            layoutPersistentControls.visibility = if (showControls) View.VISIBLE else View.GONE
            refreshToggles()
        }

        panel.findViewById<View>(R.id.btn_font_minus).setOnClickListener {
            if (lyricFontSizeSp > 10) applyLyricFontSize(lyricFontSizeSp - 2)
            tvFontSizeVal.text = "${lyricFontSizeSp}sp"
        }
        panel.findViewById<View>(R.id.btn_font_plus).setOnClickListener {
            if (lyricFontSizeSp < 30) applyLyricFontSize(lyricFontSizeSp + 2)
            tvFontSizeVal.text = "${lyricFontSizeSp}sp"
        }

        mapOf(
            R.id.color_yellow to "#FFD54F",
            R.id.color_white to "#FFFFFF",
            R.id.color_cyan to "#00E5FF",
            R.id.color_green to "#00E676",
            R.id.color_pink to "#FF4081",
            R.id.color_orange to "#FF9100"
        ).forEach { (id, hex) ->
            panel.findViewById<View>(id).setOnClickListener { applyLyricColor(Color.parseColor(hex)) }
        }

        // Opacity slider: 10%..100%, applied live while dragging.
        seekAlpha.min = 10
        seekAlpha.max = 100
        val currentPct = (bgAlpha * 100 / 255).coerceIn(10, 100)
        seekAlpha.progress = currentPct
        tvAlphaVal.text = "$currentPct%"
        seekAlpha.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                tvAlphaVal.text = "$progress%"
                if (fromUser) applyWindowAlpha(progress * 255 / 100, persist = false)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {
                applyWindowAlpha(sb.progress * 255 / 100, persist = true)
            }
        })

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        try {
            windowManager.addView(panel, params)
            settingsView = panel
            btnEdit.setTextColor(lyricColor)
        } catch (e: Exception) {
            Log.e("FloatingLyricsService", "Error showing settings panel", e)
        }
    }

    private fun closeSettingsPanel() {
        val panel = settingsView ?: return
        settingsView = null
        try {
            windowManager.removeView(panel)
        } catch (_: Exception) { }
        btnEdit.setTextColor(Color.parseColor("#AAAACC"))
    }

    private fun applyLyricFontSize(sizeSp: Int) {
        lyricFontSizeSp = sizeSp
        tvLyricText.textSize = lyricFontSizeSp.toFloat()
        prefs.edit().putInt("floating_font_size_sp", lyricFontSizeSp).apply()
        renderLyrics(lastState)
    }

    private fun applyLyricColor(color: Int) {
        lyricColor = color
        tvLyricText.setTextColor(color)
        if (settingsView != null) btnEdit.setTextColor(color)
        prefs.edit().putInt("floating_lyric_color", color).apply()
        renderLyrics(lastState)
    }

    private fun applyWindowAlpha(alpha: Int, persist: Boolean = true) {
        bgAlpha = alpha
        floatingView?.background?.mutate()?.alpha = bgAlpha
        floatingView?.invalidate()
        if (persist) prefs.edit().putInt("floating_bg_alpha", bgAlpha).apply()
    }

    // ── Drag / resize ──────────────────────────────────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragListener() {
        val drag = View.OnTouchListener { _, event -> onDragTouch(event) }
        floatingView?.setOnTouchListener(drag)
        // The lyrics area scrolls plain lyrics by hand; otherwise it moves the window too.
        svLyrics.setOnTouchListener { v, event -> if (plainMode) false else drag.onTouch(v, event) }
    }

    private fun onDragTouch(event: MotionEvent): Boolean {
        return run {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = (event.rawX - initialTouchX).toInt()
                    val deltaY = (event.rawY - initialTouchY).toInt()

                    if (abs(deltaX) > 5 || abs(deltaY) > 5) {
                        isDragging = true
                        layoutParams.x = initialX + deltaX
                        layoutParams.y = initialY + deltaY
                        windowManager.updateViewLayout(floatingView, layoutParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        prefs.edit()
                            .putInt("floating_pos_x", layoutParams.x)
                            .putInt("floating_pos_y", layoutParams.y)
                            .apply()
                    }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupResizeListener() {
        btnResize.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialWidth = layoutParams.width
                    initialHeight = if (layoutParams.height > 0) layoutParams.height else floatingView!!.height
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = (event.rawX - initialTouchX).toInt()
                    val deltaY = (event.rawY - initialTouchY).toInt()

                    val displayMetrics = resources.displayMetrics
                    val minWidthPx = (180 * displayMetrics.density).toInt()
                    val minHeightPx = (80 * displayMetrics.density).toInt()

                    val newWidth = (initialWidth + deltaX).coerceIn(minWidthPx, displayMetrics.widthPixels - 32)
                    val newHeight = (initialHeight + deltaY).coerceIn(minHeightPx, displayMetrics.heightPixels - 100)

                    layoutParams.width = newWidth
                    layoutParams.height = newHeight
                    windowManager.updateViewLayout(floatingView, layoutParams)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    prefs.edit()
                        .putInt("floating_width_px", layoutParams.width)
                        .putInt("floating_height_px", layoutParams.height)
                        .apply()
                    true
                }
                else -> false
            }
        }
    }

    // ── Lyrics ─────────────────────────────────────────────────────────────

    private fun observeLyrics() {
        val tracker = MediaTracker.getInstance(this)
        serviceScope.launch {
            tracker.state.collectLatest { state ->
                updateUi(state)
            }
        }
    }

    private fun updateUi(state: LyricsState) {
        if (floatingView == null) return
        lastState = state

        val track = state.track
        tvTrackInfo.text = if (track != null) "${track.title} • ${track.artist}" else "Auto Lyrics"
        btnMediaPlayPause.text = if (state.isPlaying) "⏸" else "▶"

        updateSourceIcon()
        renderLyrics(state)
    }

    /** Shows the icon of the app that is playing (Spotify, YouTube Music…). */
    private fun updateSourceIcon() {
        val pkg = MediaTracker.getInstance(this).activePackageName
        if (pkg == sourcePackage) return
        sourcePackage = pkg
        val icon = pkg?.let {
            try { packageManager.getApplicationIcon(it) } catch (_: Exception) { null }
        }
        if (icon != null) {
            btnOpenSource.setImageDrawable(icon)
            btnOpenSource.visibility = View.VISIBLE
        } else {
            btnOpenSource.setImageDrawable(null)
            btnOpenSource.visibility = View.GONE
        }
    }

    private fun renderLyrics(state: LyricsState) {
        if (floatingView == null) return

        val message = when (state.status) {
            LyricsStatus.NO_MEDIA -> "Play a song to see lyrics"
            LyricsStatus.LOADING -> "Loading lyrics…"
            LyricsStatus.NOT_FOUND -> "No lyrics found"
            LyricsStatus.ERROR -> "No connection"
            LyricsStatus.PLAIN_ONLY -> if (state.lines.isEmpty()) "No lyrics found" else null
            LyricsStatus.FOUND -> if (state.lines.isEmpty()) "Waiting for lyrics..." else null
        }

        val availW = tvLyricText.width - tvLyricText.paddingLeft - tvLyricText.paddingRight
        val availH = svLyrics.height - tvLyricText.paddingTop - tvLyricText.paddingBottom
        val plain = message == null && state.status == LyricsStatus.PLAIN_ONLY
        // Plain lyrics do not follow the song: the index is not part of their key.
        val idx = if (plain) -1 else state.currentIndex

        val key = listOf(
            message, state.lines, idx, plain, availW, availH,
            lyricColor, lyricFontSizeSp, layoutParams.height
        )
        if (key == lastRenderKey) return
        lastRenderKey = key

        plainMode = plain
        if (plain) {
            // Plain (unsynced) lyrics: the whole text; the reader scrolls it by hand.
            val sb = SpannableStringBuilder()
            state.lines.forEach { line ->
                if (sb.isNotEmpty()) sb.append("\n")
                sb.append(line.text.ifBlank { " " })
            }
            tvLyricText.text = sb
            if (state.track != plainTrack) {
                plainTrack = state.track
                svLyrics.post { svLyrics.scrollTo(0, 0) }
            }
            return
        }
        plainTrack = null
        svLyrics.scrollTo(0, 0)

        if (message != null) {
            tvLyricText.text = SpannableStringBuilder(message).apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return
        }

        val lines = state.lines
        // Before the first timed line: show a ♪ marker followed by the upcoming lines.
        val anchor = idx.coerceIn(-1, lines.size - 1)

        // Window with automatic height: keep it compact (previous, current, next).
        if (layoutParams.height <= 0 || availW <= 0 || availH <= 0) {
            tvLyricText.text = buildLyricsText(lines, anchor, 1, 1)
            return
        }

        // Fixed height: add lines around the current one while they still fit.
        var before = 0
        var after = 0
        var text = buildLyricsText(lines, anchor, 0, 0)
        var preferAfter = true
        var canBefore = true
        var canAfter = true
        while (canBefore || canAfter) {
            val tryAfter = (preferAfter && canAfter) || !canBefore
            val nb = if (tryAfter) before else before + 1
            val na = if (tryAfter) after + 1 else after
            val inRange = if (tryAfter) anchor + na < lines.size else anchor - nb >= 0
            if (!inRange) {
                if (tryAfter) canAfter = false else canBefore = false
            } else {
                val candidate = buildLyricsText(lines, anchor, nb, na)
                if (measureHeight(candidate, availW) <= availH) {
                    before = nb
                    after = na
                    text = candidate
                } else {
                    if (tryAfter) canAfter = false else canBefore = false
                }
            }
            preferAfter = !preferAfter
        }
        tvLyricText.text = text
    }

    private fun buildLyricsText(
        lines: List<LyricLine>,
        anchor: Int,
        before: Int,
        after: Int
    ): CharSequence {
        val sb = SpannableStringBuilder()
        val dimColor = withAlpha(lyricColor, 0.45f)

        fun appendLine(text: String, current: Boolean) {
            if (sb.isNotEmpty()) sb.append("\n")
            val start = sb.length
            sb.append(text)
            val end = sb.length
            if (current) {
                sb.setSpan(ForegroundColorSpan(lyricColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else {
                sb.setSpan(ForegroundColorSpan(dimColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(0.85f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        if (anchor < 0) appendLine("♪ ♪ ♪", current = true)

        val from = (anchor - before).coerceAtLeast(0)
        val to = (anchor + after).coerceAtMost(lines.size - 1)
        for (i in from..to) {
            if (i < 0) continue
            val current = i == anchor
            appendLine(lines[i].text.ifBlank { "♪" }, current)
        }
        return sb
    }

    private fun measureHeight(text: CharSequence, width: Int): Int =
        StaticLayout.Builder.obtain(text, 0, text.length, tvLyricText.paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(tvLyricText.lineSpacingExtra, tvLyricText.lineSpacingMultiplier)
            .setIncludePad(tvLyricText.includeFontPadding)
            .build()
            .height

    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha * 255).toInt().coerceIn(0, 255)
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        prefs.edit().putBoolean("floating_widget_running", false).apply()
        serviceScope.cancel()
        closeSettingsPanel()
        if (floatingView != null) {
            try {
                windowManager.removeView(floatingView)
            } catch (_: Exception) { }
            floatingView = null
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        @Volatile
        var isRunning: Boolean = false
    }
}
