package com.autolyrics.car

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Surface
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import com.autolyrics.media.MediaTracker
import com.autolyrics.model.LyricsState
import com.autolyrics.model.LyricsStatus
import com.autolyrics.model.TrackInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor

/**
 * Draws the lyrics screen onto the Android Auto surface:
 *  - 4 lyric lines in the middle (previous, current big & bold, next two)
 *  - small album art in the top-right corner
 *  - "Title — Artist", a thin progress bar and small transport controls at the bottom
 *
 * Every size is a fraction of the visible height, so the layout scales with the car screen.
 * All callbacks arrive on the main thread.
 */
class LyricsSurfaceRenderer(
    private val carContext: CarContext,
    private val tracker: MediaTracker
) : SurfaceCallback {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private var stateJob: Job? = null
    private var running = false

    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var visibleArea: Rect? = null
    private var stableArea: Rect? = null

    // Touch targets of the controls, in surface pixels, refreshed on every frame.
    private val prevHit = RectF()
    private val playHit = RectF()
    private val nextHit = RectF()

    private val ticker = object : Runnable {
        override fun run() {
            draw()
            if (running) handler.postDelayed(this, FRAME_INTERVAL_MS)
        }
    }

    // Animation frames (~60 fps) while a line change, a scroll or a fling is in progress.
    private var needsAnotherFrame = false
    private var frameScheduled = false
    private val frameRunnable = Runnable {
        frameScheduled = false
        draw()
    }

    // Synced lyrics: the focus slides from line `animFrom` (fractional) to line `animTo`.
    private var animTrack: TrackInfo? = null
    private var animFrom = -1f
    private var animTo = -1
    private var animStart = 0L

    // Plain lyrics: manual scroll, in pixels from the top of the text.
    private var plainTrack: TrackInfo? = null
    private var plainLayouts: List<StaticLayout> = emptyList()
    private var plainLayoutKey: Any? = null
    private var plainScroll = 0f
    private var plainMaxScroll = 0f
    private var plainViewHeight = 0f
    private var flingVelocity = 0f      // px/s, positive moves the text up
    private var lastFrameTime = 0L
    private var scrollAnimFrom = 0f
    private var scrollAnimTo = 0f
    private var scrollAnimStart = 0L

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    /** Erases (DST_OUT) the text under it in proportion to its alpha: used for edge fades. */
    private val fadePaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    }
    /** Base paint for lyric lines; each line gets its own copy (a StaticLayout keeps its paint). */
    private val lyricPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val otherPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val infoPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val timePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val prefs = carContext.getSharedPreferences("auto_lyrics_prefs", android.content.Context.MODE_PRIVATE)

    /** User text size for the lyrics, changed with the A− / A+ buttons. */
    private var textScale = prefs.getFloat(PREF_TEXT_SCALE, DEFAULT_TEXT_SCALE)
        .coerceIn(MIN_TEXT_SCALE, MAX_TEXT_SCALE)

    /** Makes the lyrics bigger ([steps] > 0) or smaller, and remembers the size. */
    fun changeTextSize(steps: Int) {
        textScale = (textScale + steps * TEXT_SCALE_STEP).coerceIn(MIN_TEXT_SCALE, MAX_TEXT_SCALE)
        prefs.edit().putFloat(PREF_TEXT_SCALE, textScale).apply()
        draw()
    }

    private val iconPath = Path()
    private val artClip = Path()

    fun start() {
        running = true
        stateJob?.cancel()
        stateJob = scope.launch { tracker.state.collect { draw() } }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(frameRunnable)
        frameScheduled = false
        stateJob?.cancel()
        stateJob = null
    }

    fun release() {
        stop()
        scope.cancel()
        surface = null
    }

    // ---- SurfaceCallback -------------------------------------------------------------------

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        surface = surfaceContainer.surface
        surfaceWidth = surfaceContainer.width
        surfaceHeight = surfaceContainer.height
        draw()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        surface = null
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        this.visibleArea = Rect(visibleArea)
        draw()
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        this.stableArea = Rect(stableArea)
        draw()
    }

    /** Finger drag on the surface (Android Auto sends it because the template offers PAN). */
    override fun onScroll(distanceX: Float, distanceY: Float) {
        if (tracker.state.value.status != LyricsStatus.PLAIN_ONLY) return
        flingVelocity = 0f
        scrollAnimStart = 0L
        plainScroll = (plainScroll + distanceY).coerceIn(0f, plainMaxScroll)
        draw()
    }

    override fun onFling(velocityX: Float, velocityY: Float) {
        if (tracker.state.value.status != LyricsStatus.PLAIN_ONLY) return
        scrollAnimStart = 0L
        flingVelocity = -velocityY
        lastFrameTime = SystemClock.uptimeMillis()
        draw()
    }

    override fun onClick(x: Float, y: Float) {
        when {
            playHit.contains(x, y) -> tracker.playPause()
            prevHit.contains(x, y) -> tracker.skipToPrevious()
            nextHit.contains(x, y) -> tracker.skipToNext()
            else -> return
        }
        draw()
    }

    // ---- Drawing ---------------------------------------------------------------------------

    private fun draw() {
        val s = surface ?: return
        if (!s.isValid || surfaceWidth <= 0 || surfaceHeight <= 0) return
        // Software canvas on purpose: with lockHardwareCanvas() the render thread aborts the
        // process ("getFrame() called on a context with no surface!") when Android Auto
        // replaces the surface, e.g. switching between full screen and the dashboard panel.
        val canvas = try {
            s.lockCanvas(null)
        } catch (_: Exception) {
            return
        }
        needsAnotherFrame = false
        try {
            render(canvas, tracker.state.value)
        } finally {
            s.unlockCanvasAndPost(canvas)
        }
        if (needsAnotherFrame && running && !frameScheduled) {
            frameScheduled = true
            handler.postDelayed(frameRunnable, ANIM_FRAME_MS)
        }
    }

    private fun render(canvas: Canvas, state: LyricsState) {
        // Lay out in the *stable* area, which does not change when Android Auto shows or hides
        // its buttons (the visible area does, and the text would jump around). Use the full
        // height at the top anyway: the sync buttons hide themselves after a few seconds, and
        // while they are visible they may briefly sit over the album art.
        val bounds = (stableArea ?: visibleArea)?.takeIf { !it.isEmpty }
            ?: Rect(0, 0, surfaceWidth, surfaceHeight)
        val area = Rect(bounds.left, 0, bounds.right, bounds.bottom)
        val u = area.height() / 100f          // 1% of the visible height
        val pad = 3.5f * u

        val colors = state.albumColors
        val bgTop = colors?.dominant ?: DEFAULT_BG_TOP
        val bgBottom = colors?.dominantDark ?: DEFAULT_BG_BOTTOM
        val textColor = colors?.textPrimary ?: Color.WHITE
        val accent = colors?.vibrant ?: DEFAULT_ACCENT

        // Background over the whole surface (also behind Android Auto's own chrome).
        fill.shader = LinearGradient(
            0f, 0f, 0f, surfaceHeight.toFloat(), bgTop, bgBottom, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, surfaceWidth.toFloat(), surfaceHeight.toFloat(), fill)
        fill.shader = null

        // ---- Album art, top-right -----------------------------------------------------------
        val artSize = 22f * u
        val artRect = RectF(
            area.right - pad - artSize, area.top + pad,
            area.right - pad, area.top + pad + artSize
        )
        state.albumArt?.let { drawArt(canvas, it, artRect, 2f * u) }

        // ---- Bottom block: controls row, then "Title — Artist" above it ----------------------
        val ctrlCy = area.bottom - pad - 4f * u
        drawControls(canvas, area, u, pad, ctrlCy, state, textColor, accent)

        infoPaint.textSize = 5f * u
        infoPaint.color = textColor
        val track = state.track
        val info = when {
            track == null -> ""
            track.artist.isBlank() -> track.title
            else -> "${track.title} — ${track.artist}"
        }
        val infoBaseline = ctrlCy - 6.5f * u
        if (info.isNotEmpty()) {
            val maxW = area.width() - 2 * pad
            val shown = TextUtils.ellipsize(info, infoPaint, maxW, TextUtils.TruncateAt.END)
            val w = infoPaint.measureText(shown, 0, shown.length)
            canvas.drawText(shown, 0, shown.length, area.exactCenterX() - w / 2, infoBaseline, infoPaint)
        }

        // ---- Lyrics, in the middle -----------------------------------------------------------
        // Wide screen: full height, with equal side margins wide enough to keep clear of the
        // album art. Narrow screen (e.g. the split-screen dashboard panel): full width, below
        // the art.
        val wide = area.width() > area.height() * 1.6f
        val side = if (wide) artSize + 2 * pad else pad
        val lyricsTop = if (wide) area.top + pad else artRect.bottom + 1f * u
        val lyricsBottom = infoBaseline - infoPaint.textSize - 3f * u
        val lyricsRect = RectF(area.left + side, lyricsTop, area.right - side, lyricsBottom)
        drawLyrics(canvas, lyricsRect, u, state, textColor)
    }

    private fun drawArt(canvas: Canvas, art: Bitmap, dst: RectF, radius: Float) {
        canvas.save()
        artClip.reset()
        artClip.addRoundRect(dst, radius, radius, Path.Direction.CW)
        canvas.clipPath(artClip)
        // Center-crop to a square.
        val side = minOf(art.width, art.height)
        val src = Rect(
            (art.width - side) / 2, (art.height - side) / 2,
            (art.width + side) / 2, (art.height + side) / 2
        )
        canvas.drawBitmap(art, src, dst, bitmapPaint)
        canvas.restore()
    }

    private fun drawLyrics(canvas: Canvas, rect: RectF, u: Float, state: LyricsState, textColor: Int) {
        if (rect.height() <= 0f) return
        val width = rect.width().toInt().coerceAtLeast(1)

        // Status messages instead of lyrics.
        val message = when (state.status) {
            LyricsStatus.NO_MEDIA -> "Reproduce música para ver la letra"
            LyricsStatus.LOADING -> "Buscando letra…"
            LyricsStatus.NOT_FOUND -> "No se encontró la letra"
            LyricsStatus.ERROR -> "Error al buscar la letra"
            LyricsStatus.PLAIN_ONLY -> if (state.lines.isEmpty()) "No se encontró la letra" else null
            LyricsStatus.FOUND -> if (state.lines.isEmpty()) "Buscando letra…" else null
        }
        if (message != null) {
            otherPaint.textSize = 6f * u
            otherPaint.color = withAlpha(textColor, 0.55f)
            val layout = layout(message, otherPaint, width, 3)
            drawLayout(canvas, layout, rect.left, rect.centerY() - layout.height / 2f)
            return
        }

        // Draw into a layer so the top and bottom edges can fade the text out (lines entering
        // and leaving the area dissolve instead of being cut).
        val layer = canvas.saveLayer(rect, null)
        if (state.status == LyricsStatus.PLAIN_ONLY) {
            drawPlain(canvas, rect, width, u, state, textColor)
        } else {
            drawSynced(canvas, rect, width, u, state, textColor)
        }
        val fadeH = 5f * u
        fadePaint.shader = LinearGradient(
            0f, rect.top, 0f, rect.top + fadeH, Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
        canvas.drawRect(rect.left - 2f * u, rect.top, rect.right + 2f * u, rect.top + fadeH, fadePaint)
        fadePaint.shader = LinearGradient(
            0f, rect.bottom - fadeH, 0f, rect.bottom, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP
        )
        canvas.drawRect(rect.left - 2f * u, rect.bottom - fadeH, rect.right + 2f * u, rect.bottom, fadePaint)
        canvas.restoreToCount(layer)
    }

    /** Fractional line index shown in focus at [now], following the line-change animation. */
    private fun focusAt(now: Long): Float {
        if (animStart == 0L) return animTo.toFloat()
        val p = (now - animStart).toFloat() / LINE_ANIM_MS
        if (p >= 1f) {
            animStart = 0L
            return animTo.toFloat()
        }
        return animFrom + (animTo - animFrom) * easeOutCubic(p)
    }

    /**
     * Synced lyrics. Lines are stacked around a fractional "focus" index; when the current line
     * changes the focus slides to it, so the block moves up while the old line shrinks and dims
     * and the new one grows and brightens. Lines leaving the 4-line window fade out.
     */
    private fun drawSynced(
        canvas: Canvas, rect: RectF, width: Int, u: Float, state: LyricsState, textColor: Int
    ) {
        val lines = state.lines
        val idx = state.currentIndex.coerceIn(-1, lines.size - 1)
        val now = SystemClock.uptimeMillis()
        if (state.track != animTrack) {
            animTrack = state.track
            animTo = idx
            animStart = 0L
        } else if (idx != animTo) {
            val focusNow = focusAt(now)
            // Seeking far away: jump instead of scrolling through many lines.
            animFrom = if (abs(idx - focusNow) > MAX_ANIMATED_JUMP) idx.toFloat() else focusNow
            animTo = idx
            animStart = now
        }
        val focus = focusAt(now)
        if (animStart != 0L) needsAnotherFrame = true

        // Sizes, shrunk on short screens so that a 4-line block (1 previous, current, 2 next) fits.
        lyricPaint.typeface = TYPEFACE_NORMAL
        val baseSmall = 6.5f * u * textScale
        val baseBig = 10.5f * u * textScale
        lyricPaint.textSize = baseSmall
        val smallRow = lyricPaint.fontSpacing
        lyricPaint.typeface = TYPEFACE_BOLD
        lyricPaint.textSize = baseBig
        val bigRow = lyricPaint.fontSpacing
        val baseGap = 1.6f * u * textScale
        // The block that must fit: previous line, current line and the next two. When that does
        // not fit, keep the chosen size and fit previous + current + next only (lines further
        // down fade out at the edge); shrink only if even that does not fit.
        val fourLines = 3 * smallRow + bigRow + 3 * baseGap
        val threeLines = 2 * smallRow + bigRow + 2 * baseGap
        val typicalBlock = if (fourLines <= rect.height()) fourLines else threeLines
        val scale = (rect.height() / typicalBlock).coerceAtMost(1f)
        val small = baseSmall * scale
        val big = baseBig * scale
        val gap = baseGap * scale

        val dim = withAlpha(textColor, 0.55f)
        val first = floor(focus).toInt() - 2
        val last = ceil(focus).toInt() + 3
        val items = ArrayList<Pair<Int, StaticLayout>>()
        for (k in maxOf(first, -1)..minOf(last, lines.size - 1)) {
            // -1 is the note shown before the first line starts.
            val text = if (k < 0) NOTE else lines[k].text.trim().ifEmpty { NOTE }
            val emphasis = (1f - abs(k - focus)).coerceIn(0f, 1f)
            val lower = focus - 1f
            val upper = focus + 2f
            val visibility = when {
                k < lower -> 1f - (lower - k)
                k > upper -> 1f - (k - upper)
                else -> 1f
            }.coerceIn(0f, 1f)
            if (visibility <= 0f) continue
            val paint = TextPaint(lyricPaint).apply {
                typeface = if (emphasis >= 0.5f) TYPEFACE_BOLD else TYPEFACE_NORMAL
                textSize = small + (big - small) * emphasis
                val c = blend(dim, CURRENT_LINE_COLOR, emphasis)
                color = withAlpha(c, Color.alpha(c) / 255f * visibility)
            }
            items += k to layout(text, paint, width, if (emphasis >= 0.5f) 3 else 2)
        }
        if (items.isEmpty()) return

        // Stack the lines, then shift the stack so the focus point sits on a fixed anchor (where
        // the current line's centre would be if every line were a single row).
        val tops = FloatArray(items.size)
        var y = 0f
        items.forEachIndexed { i, (_, l) -> tops[i] = y; y += l.height + gap }
        fun centerOf(k: Int): Float? {
            val i = items.indexOfFirst { it.first == k }
            return if (i < 0) null else tops[i] + items[i].second.height / 2f
        }
        val kA = floor(focus).toInt()
        val frac = focus - kA
        val cA = centerOf(kA) ?: centerOf(animTo) ?: 0f
        val cB = centerOf(kA + 1) ?: cA
        val focusCenter = cA + (cB - cA) * frac
        val anchor = rect.top + (rect.height() - typicalBlock * scale) / 2f + smallRow * scale + gap + bigRow * scale / 2f
        val shift = anchor - focusCenter

        items.forEachIndexed { i, (_, l) ->
            val top = tops[i] + shift
            if (top + l.height >= rect.top && top <= rect.bottom) drawLayout(canvas, l, rect.left, top)
        }
    }

    /** Plain (unsynced) lyrics: the whole text as a list the driver scrolls by hand. */
    private fun drawPlain(
        canvas: Canvas, rect: RectF, width: Int, u: Float, state: LyricsState, textColor: Int
    ) {
        if (state.track != plainTrack) {
            plainTrack = state.track
            plainScroll = 0f
            flingVelocity = 0f
            scrollAnimStart = 0L
        }

        val size = 6.8f * u * textScale
        val key = listOf(System.identityHashCode(state.lines), width, size, textColor)
        if (key != plainLayoutKey) {
            plainLayoutKey = key
            val header = TextPaint(lyricPaint).apply {
                typeface = TYPEFACE_NORMAL
                textSize = 3.8f * u
                color = withAlpha(textColor, 0.5f)
            }
            val body = TextPaint(lyricPaint).apply {
                typeface = TYPEFACE_NORMAL
                textSize = size
                color = withAlpha(textColor, 0.92f)
            }
            plainLayouts = listOf(layout("LETRA SIN SINCRONIZAR · DESLIZA PARA LEER", header, width, 2)) +
                state.lines.map { layout(it.text.trim().ifEmpty { " " }, body, width, Int.MAX_VALUE) }
        }
        val gap = 1.4f * u
        val total = plainLayouts.sumOf { it.height.toDouble() }.toFloat() + gap * (plainLayouts.size - 1)
        plainMaxScroll = (total - rect.height() + 4f * u).coerceAtLeast(0f)
        plainViewHeight = rect.height()

        // Button scrolls (animated) and finger flings (decaying velocity).
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameTime) / 1000f).coerceIn(0f, 0.05f)
        lastFrameTime = now
        if (scrollAnimStart != 0L) {
            val p = (now - scrollAnimStart).toFloat() / SCROLL_ANIM_MS
            if (p >= 1f) {
                plainScroll = scrollAnimTo
                scrollAnimStart = 0L
            } else {
                plainScroll = scrollAnimFrom + (scrollAnimTo - scrollAnimFrom) * easeOutCubic(p)
                needsAnotherFrame = true
            }
        } else if (abs(flingVelocity) > MIN_FLING_VELOCITY) {
            plainScroll += flingVelocity * dt
            flingVelocity *= exp(-FLING_FRICTION * dt)
            needsAnotherFrame = true
        } else {
            flingVelocity = 0f
        }
        if (plainScroll <= 0f || plainScroll >= plainMaxScroll) flingVelocity = 0f
        plainScroll = plainScroll.coerceIn(0f, plainMaxScroll)

        var y = rect.top - plainScroll
        for (l in plainLayouts) {
            if (y + l.height >= rect.top && y <= rect.bottom) drawLayout(canvas, l, rect.left, y)
            y += l.height + gap
            if (y > rect.bottom) break
        }

        // Thin scroll indicator on the right edge of the text area.
        if (plainMaxScroll > 0f) {
            val trackH = rect.height()
            val thumbH = (trackH * rect.height() / (total + 4f * u)).coerceAtLeast(6f * u)
            val thumbTop = rect.top + (trackH - thumbH) * (plainScroll / plainMaxScroll)
            val x = rect.right - 0.8f * u
            fill.color = withAlpha(textColor, 0.35f)
            canvas.drawRoundRect(x, thumbTop, x + 0.8f * u, thumbTop + thumbH, 0.4f * u, 0.4f * u, fill)
        }
    }

    /** Scrolls plain lyrics by most of a screen: [direction] -1 = up, 1 = down. */
    fun scrollPage(direction: Int) {
        val from = plainScroll
        val to = (from + direction * plainViewHeight * 0.6f).coerceIn(0f, plainMaxScroll)
        flingVelocity = 0f
        scrollAnimFrom = from
        scrollAnimTo = to
        scrollAnimStart = SystemClock.uptimeMillis()
        draw()
    }

    private fun drawControls(
        canvas: Canvas, area: Rect, u: Float, pad: Float, cy: Float,
        state: LyricsState, textColor: Int, accent: Int
    ) {
        val iconColor = withAlpha(textColor, 0.9f)
        val icon = 3.2f * u
        val touch = 4f * u

        // Previous
        var x = area.left + pad + icon
        prevHit.set(x - icon - touch, cy - icon - touch, x + icon + touch, cy + icon + touch)
        fill.color = iconColor
        canvas.drawRect(x - icon, cy - icon, x - icon + 0.8f * u, cy + icon, fill)
        iconPath.reset()
        iconPath.moveTo(x + icon * 0.9f, cy - icon)
        iconPath.lineTo(x - icon * 0.6f, cy)
        iconPath.lineTo(x + icon * 0.9f, cy + icon)
        iconPath.close()
        canvas.drawPath(iconPath, fill)

        // Play / pause pill
        val pillW = 13f * u
        val pillH = 7.5f * u
        val pillLeft = x + icon + 3f * u
        val pill = RectF(pillLeft, cy - pillH / 2, pillLeft + pillW, cy + pillH / 2)
        playHit.set(pill.left - touch / 2, pill.top - touch, pill.right + touch / 2, pill.bottom + touch)
        fill.color = PILL_COLOR
        canvas.drawRoundRect(pill, pillH / 2, pillH / 2, fill)
        fill.color = PILL_ICON_COLOR
        val pcx = pill.centerX()
        val pIcon = 2.4f * u
        if (state.isPlaying) {
            val barW = 0.9f * u
            canvas.drawRect(pcx - 1.4f * barW - barW / 2, cy - pIcon, pcx - 1.4f * barW + barW / 2, cy + pIcon, fill)
            canvas.drawRect(pcx + 1.4f * barW - barW / 2, cy - pIcon, pcx + 1.4f * barW + barW / 2, cy + pIcon, fill)
        } else {
            iconPath.reset()
            iconPath.moveTo(pcx - pIcon * 0.7f, cy - pIcon)
            iconPath.lineTo(pcx + pIcon * 1.0f, cy)
            iconPath.lineTo(pcx - pIcon * 0.7f, cy + pIcon)
            iconPath.close()
            canvas.drawPath(iconPath, fill)
        }

        // Next
        x = pill.right + 3f * u + icon
        nextHit.set(x - icon - touch, cy - icon - touch, x + icon + touch, cy + icon + touch)
        fill.color = iconColor
        iconPath.reset()
        iconPath.moveTo(x - icon * 0.9f, cy - icon)
        iconPath.lineTo(x + icon * 0.6f, cy)
        iconPath.lineTo(x - icon * 0.9f, cy + icon)
        iconPath.close()
        canvas.drawPath(iconPath, fill)
        canvas.drawRect(x + icon - 0.8f * u, cy - icon, x + icon, cy + icon, fill)

        // Progress bar + time
        val duration = state.track?.durationMs ?: 0L
        val position = if (state.track == null) 0L
        else (tracker.getCurrentPositionMs() - state.offsetMs).coerceAtLeast(0L)
        timePaint.textSize = 3.6f * u
        timePaint.color = withAlpha(textColor, 0.75f)
        val time = if (duration > 0) "${fmt(position.coerceAtMost(duration))} / ${fmt(duration)}"
        else fmt(position)
        val timeW = timePaint.measureText(time)
        val timeX = area.right - pad - timeW
        canvas.drawText(time, timeX, cy - (timePaint.ascent() + timePaint.descent()) / 2, timePaint)

        val barLeft = x + icon + 4f * u
        val barRight = timeX - 2.5f * u
        if (barRight > barLeft) {
            val h = 0.7f * u
            fill.color = withAlpha(textColor, 0.25f)
            canvas.drawRoundRect(barLeft, cy - h / 2, barRight, cy + h / 2, h / 2, h / 2, fill)
            if (duration > 0) {
                val frac = (position.toFloat() / duration).coerceIn(0f, 1f)
                val px = barLeft + (barRight - barLeft) * frac
                fill.color = accent
                canvas.drawRoundRect(barLeft, cy - h / 2, px, cy + h / 2, h / 2, h / 2, fill)
                canvas.drawRoundRect(px - 0.4f * u, cy - 1.8f * u, px + 0.4f * u, cy + 1.8f * u, 0.4f * u, 0.4f * u, fill)
            }
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------

    private fun layout(text: String, paint: TextPaint, width: Int, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

    private fun drawLayout(canvas: Canvas, layout: StaticLayout, x: Float, y: Float) {
        canvas.save()
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun withAlpha(color: Int, alpha: Float): Int =
        Color.argb((alpha * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))

    private fun blend(from: Int, to: Int, t: Float): Int = Color.argb(
        (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).toInt(),
        (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt(),
        (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt(),
        (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
    )

    private fun easeOutCubic(p: Float): Float {
        val q = 1f - p.coerceIn(0f, 1f)
        return 1f - q * q * q
    }

    private fun fmt(ms: Long): String {
        val total = ms / 1000
        return "%d:%02d".format(total / 60, total % 60)
    }

    companion object {
        private const val PREF_TEXT_SCALE = "car_text_scale"
        private const val DEFAULT_TEXT_SCALE = 1.25f
        private const val MIN_TEXT_SCALE = 0.8f
        private const val MAX_TEXT_SCALE = 2.0f
        private const val TEXT_SCALE_STEP = 0.15f
        private const val FRAME_INTERVAL_MS = 250L
        private const val ANIM_FRAME_MS = 16L
        private const val LINE_ANIM_MS = 450f
        private const val MAX_ANIMATED_JUMP = 4
        private const val SCROLL_ANIM_MS = 350f
        private const val FLING_FRICTION = 3.5f
        private const val MIN_FLING_VELOCITY = 40f
        private val TYPEFACE_NORMAL = Typeface.create("sans-serif", Typeface.NORMAL)
        private val TYPEFACE_BOLD = Typeface.create("sans-serif", Typeface.BOLD)
        private const val NOTE = "♪"
        private val DEFAULT_BG_TOP = Color.parseColor("#3A3A40")
        private val DEFAULT_BG_BOTTOM = Color.parseColor("#1E1E22")
        private val DEFAULT_ACCENT = Color.parseColor("#C9C2FF")
        private const val CURRENT_LINE_COLOR = Color.WHITE
        private val PILL_COLOR = Color.parseColor("#DCD8F5")
        private val PILL_ICON_COLOR = Color.parseColor("#26252E")
    }
}
