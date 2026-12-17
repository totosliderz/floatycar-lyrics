package com.autolyrics.ui

import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.autolyrics.model.LyricLine

/**
 * The phone's lyrics list: one row per line. Only the rows that change (old and new current
 * line, or the current line's karaoke word) are redrawn, instead of rebuilding the whole text
 * several times per second.
 */
class LyricsAdapter : RecyclerView.Adapter<LyricsAdapter.Holder>() {

    class Holder(val text: TextView) : RecyclerView.ViewHolder(text)

    private var lines: List<LyricLine> = emptyList()
    private var header: String? = null
    private var plain = false
    private var currentIndex = -1
    private var currentWord = -1

    private var textSizeSp = 16f
    private var typeface: Typeface = Typeface.SANS_SERIF
    private var textColor = Color.parseColor("#CCCCDD")
    private var dimColor = Color.parseColor("#99FFFFFF")
    private var highlightColor = Color.parseColor("#FFD54F")

    private val headerOffset get() = if (header != null) 1 else 0

    /**
     * Shows new lyrics. [plain]: unsynced lyrics, all lines shown alike. [header] is an optional
     * first row (e.g. "not synced").
     */
    fun setLines(lines: List<LyricLine>, plain: Boolean, header: String?) {
        if (lines === this.lines && plain == this.plain && header == this.header) return
        this.lines = lines
        this.plain = plain
        this.header = header
        currentIndex = -1
        currentWord = -1
        notifyDataSetChanged()
    }

    /** Marks the line being sung; -1 for none (plain lyrics, or before the first line). */
    fun setCurrent(index: Int, word: Int) {
        if (index == currentIndex && word == currentWord) return
        val old = currentIndex
        currentIndex = index
        currentWord = word
        if (old != index && old >= 0) notifyItemChanged(old + headerOffset)
        if (index >= 0) notifyItemChanged(index + headerOffset)
    }

    fun setStyle(sizeSp: Float, typeface: Typeface, text: Int, dim: Int, highlight: Int) {
        if (sizeSp == textSizeSp && typeface == this.typeface && text == textColor &&
            dim == dimColor && highlight == highlightColor
        ) return
        textSizeSp = sizeSp
        this.typeface = typeface
        textColor = text
        dimColor = dim
        highlightColor = highlight
        notifyDataSetChanged()
    }

    /** Adapter position of lyric line [index]. */
    fun positionOf(index: Int) = index + headerOffset

    override fun getItemCount() = lines.size + headerOffset

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val tv = TextView(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = (resources.displayMetrics.density * 8).toInt()
            setPadding(pad * 2, pad, pad * 2, pad)
            setLineSpacing(0f, 1.15f)
        }
        return Holder(tv)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val tv = holder.text
        tv.typeface = typeface
        if (header != null && position == 0) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp * 0.75f)
            tv.setTextColor(dimColor)
            tv.text = header
            return
        }
        val index = position - headerOffset
        val line = lines[index]
        val text = line.text.ifBlank { "♪" }
        val current = index == currentIndex
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (current) textSizeSp * 1.15f else textSizeSp)

        when {
            plain -> {
                // Plain lyrics (no current line): everything readable.
                tv.setTextColor(textColor)
                tv.text = text
            }
            !current -> {
                tv.setTextColor(dimColor)
                tv.text = text
            }
            line.words.isNotEmpty() && currentWord >= 0 -> {
                tv.setTextColor(textColor)
                tv.text = karaoke(line)
            }
            else -> {
                tv.setTextColor(highlightColor)
                tv.text = SpannableStringBuilder(text).apply {
                    setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
    }

    /** Current line with the word being sung highlighted. */
    private fun karaoke(line: LyricLine): CharSequence {
        val sb = SpannableStringBuilder()
        line.words.forEachIndexed { i, word ->
            if (i > 0) sb.append(" ")
            val start = sb.length
            sb.append(word.text)
            if (i == currentWord) {
                sb.setSpan(ForegroundColorSpan(highlightColor), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(
                    BackgroundColorSpan(Color.argb(51, Color.red(highlightColor), Color.green(highlightColor), Color.blue(highlightColor))),
                    start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }
}
