package com.autolyrics.lyrics

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object SyncLrcClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()
    private const val BASE_URL = "https://synclrc.tharuk.pro"
    private const val USER_AGENT = "AutoLyrics v1.4 (https://github.com/efrayim-dev/auto-lyrics)"

    data class SyncLrcResponse(
        @SerializedName("id") val id: String?,
        @SerializedName("track") val track: String?,
        @SerializedName("artist") val artist: String?,
        @SerializedName("lyrics") val lyrics: String?,
        @SerializedName("type") val type: String?
    )

    enum class LyricsType(val value: String) {
        KARAOKE("karaoke"),
        SYNCED("synced"),
        PLAIN("plain")
    }

    data class SyncLrcResult(
        val lyrics: String,
        val type: LyricsType
    )

    fun getLyrics(trackName: String, artistName: String): SyncLrcResult? {
        for (type in LyricsType.entries) {
            val result = try {
                fetchLyrics(trackName, artistName, type)
            } catch (_: java.io.IOException) {
                // Server unreachable or timing out: asking for the other types would only add
                // another wait each before falling back to LRCLIB.
                return null
            }
            if (result != null) return result
        }
        return null
    }

    private fun fetchLyrics(
        trackName: String,
        artistName: String,
        type: LyricsType
    ): SyncLrcResult? {
        val url = "$BASE_URL/lyrics".toHttpUrl().newBuilder()
            .addQueryParameter("track", trackName)
            .addQueryParameter("artist", artistName)
            .addQueryParameter("type", type.value)
            .build()

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string() ?: return@use null
                val parsed = gson.fromJson(body, SyncLrcResponse::class.java) ?: return@use null
                val lyrics = parsed.lyrics
                if (lyrics.isNullOrBlank()) return@use null
                SyncLrcResult(lyrics, typeOf(lyrics, parsed.type, type))
            }
        } catch (e: java.io.IOException) {
            throw e
        } catch (_: Exception) {
            null // unexpected answer (bad JSON...)
        }
    }

    private val LINE_TIMESTAMP = Regex("""\[\d{1,2}:\d{2}(\.\d{1,3})?]""")
    private val WORD_TIMESTAMP = Regex("""<\d{1,2}:\d{2}(\.\d{1,3})?>""")

    /**
     * Decides the lyrics type from the text itself. The server may answer a karaoke or synced
     * request with plain lyrics (or leave out "type"); taking the requested type at its word made
     * plain lyrics go through the LRC parser, which found no timed lines, and the song ended as
     * "no lyrics".
     */
    private fun typeOf(lyrics: String, reported: String?, requested: LyricsType): LyricsType {
        val timedLines = lyrics.lineSequence().count { LINE_TIMESTAMP.containsMatchIn(it) }
        if (timedLines == 0) return LyricsType.PLAIN
        val claimed = when (reported) {
            "karaoke" -> LyricsType.KARAOKE
            "synced" -> LyricsType.SYNCED
            "plain" -> LyricsType.SYNCED // has timestamps after all
            else -> requested
        }
        return if (claimed == LyricsType.KARAOKE && !WORD_TIMESTAMP.containsMatchIn(lyrics)) {
            LyricsType.SYNCED
        } else claimed
    }
}
