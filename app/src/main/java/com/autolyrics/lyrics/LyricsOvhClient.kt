package com.autolyrics.lyrics

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/**
 * lyrics.ovh: plain (unsynced) lyrics only. Used as the last source, when neither SyncLRC nor
 * LRCLIB has lyrics for the song.
 */
object LyricsOvhClient {

    private val client get() = Http.client

    private val gson = Gson()
    private const val BASE_URL = "https://api.lyrics.ovh/v1"

    private data class Response(@SerializedName("lyrics") val lyrics: String?)

    /** Plain lyrics text, or null if lyrics.ovh does not have the song or cannot be reached. */
    fun getLyrics(trackName: String, artistName: String): String? {
        if (trackName.isBlank() || artistName.isBlank()) return null
        fetch(artistName, trackName)?.let { return it }
        // "Artist A, Artist B" / "A & B" / "A feat. B": try the main artist alone.
        val main = artistName.split(MULTI_ARTIST).first().trim()
        return if (main.isNotEmpty() && main != artistName) fetch(main, trackName) else null
    }

    private fun fetch(artist: String, title: String): String? {
        val url = BASE_URL.toHttpUrl().newBuilder()
            .addPathSegment(artist)
            .addPathSegment(title)
            .build()
        val request = Request.Builder().url(url).build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val text = gson.fromJson(response.body?.string(), Response::class.java)?.lyrics
                clean(text)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Normalizes line breaks and drops the "Paroles de la chanson … par …" first line it sometimes adds. */
    private fun clean(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').lines()
            .dropWhile { it.isBlank() }
        val body = if (lines.firstOrNull()?.startsWith("Paroles de la chanson") == true) lines.drop(1) else lines
        return body.joinToString("\n").trim().ifEmpty { null }
    }

    private val MULTI_ARTIST = Regex("""\s*(,|&|\bfeat\.?|\bft\.?|\bx\b|\by\b)\s*""", RegexOption.IGNORE_CASE)
}
