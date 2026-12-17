package com.autolyrics.lyrics

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object LrcLibClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()
    private const val BASE_URL = "https://lrclib.net/api"
    private const val USER_AGENT = "AutoLyrics v1.0 (https://github.com/user/auto-lyrics)"

    data class LrcLibResponse(
        @SerializedName("id") val id: Int?,
        @SerializedName("trackName") val trackName: String?,
        @SerializedName("artistName") val artistName: String?,
        @SerializedName("albumName") val albumName: String?,
        // Seconds; LRCLIB often sends decimals (253.497542): an Int here made Gson fail on the
        // whole response, so songs with such entries (often the plain-only ones) got no lyrics.
        @SerializedName("duration") val duration: Double?,
        @SerializedName("instrumental") val instrumental: Boolean?,
        @SerializedName("plainLyrics") val plainLyrics: String?,
        @SerializedName("syncedLyrics") val syncedLyrics: String?
    )

    fun getLyrics(
        trackName: String,
        artistName: String,
        albumName: String,
        durationSec: Int
    ): LrcLibResponse? {
        // Exact matches (each asked once; /get returns synced and plain lyrics together).
        val exact = if (durationSec > 0 && albumName.isNotBlank()) {
            getExact(trackName, artistName, albumName, durationSec)
        } else null
        if (exact?.syncedLyrics != null) return exact

        // Search for synced lyrics (duration-guarded).
        var searchResults = searchAll(trackName, artistName)
        if (searchResults.none { it.hasLyrics() }) {
            // The strict search (title + artist fields) misses when the player's metadata differs
            // from LRCLIB's: try a free-text search before giving up.
            val wanted = normalize(trackName)
            searchResults = searchFree("$artistName $trackName".trim()).filter {
                val found = normalize(it.trackName ?: "")
                found.isNotEmpty() && wanted.isNotEmpty() && (found.contains(wanted) || wanted.contains(found))
            }
        }
        searchResults.firstOrNull { it.syncedLyrics != null && withinDuration(it, durationSec) }
            ?.let { return it }

        val exactNoAlbum = if (durationSec > 0) getExact(trackName, artistName, "", durationSec) else null
        if (exactNoAlbum?.syncedLyrics != null) return exactNoAlbum

        // Plain lyrics: exact matches first, then search results close in duration, then any.
        // Plain text does not depend on timing, so a different duration (live or remastered
        // versions) does not matter for the last step.
        if (!exact?.plainLyrics.isNullOrBlank()) return exact
        if (!exactNoAlbum?.plainLyrics.isNullOrBlank()) return exactNoAlbum
        searchResults.firstOrNull { !it.plainLyrics.isNullOrBlank() && withinDuration(it, durationSec) }
            ?.let { return it }
        return searchResults.firstOrNull { !it.plainLyrics.isNullOrBlank() }
    }

    /** Lowercase letters and digits only, for comparing titles. */
    private fun normalize(s: String): String =
        java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
            .filter { it.isLetterOrDigit() }

    private fun LrcLibResponse.hasLyrics() =
        !syncedLyrics.isNullOrBlank() || !plainLyrics.isNullOrBlank()

    private fun withinDuration(result: LrcLibResponse, durationSec: Int): Boolean {
        if (durationSec <= 0 || result.duration == null) return true
        return kotlin.math.abs(result.duration - durationSec) <= 10.0
    }

    private fun getExact(
        trackName: String,
        artistName: String,
        albumName: String,
        durationSec: Int
    ): LrcLibResponse? {
        val urlBuilder = "$BASE_URL/get".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", trackName)
            .addQueryParameter("artist_name", artistName)
            .addQueryParameter("album_name", albumName)
            .addQueryParameter("duration", durationSec.toString())

        val request = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", USER_AGENT)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    gson.fromJson(response.body?.string(), LrcLibResponse::class.java)
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun searchAll(trackName: String, artistName: String): List<LrcLibResponse> {
        val urlBuilder = "$BASE_URL/search".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", trackName)

        if (artistName.isNotBlank()) {
            urlBuilder.addQueryParameter("artist_name", artistName)
        }
        return search(urlBuilder.build())
    }

    /** Free-text search over title, artist and album. */
    private fun searchFree(query: String): List<LrcLibResponse> {
        if (query.isBlank()) return emptyList()
        return search(
            "$BASE_URL/search".toHttpUrl().newBuilder().addQueryParameter("q", query).build()
        )
    }

    private fun search(url: okhttp3.HttpUrl): List<LrcLibResponse> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val type = object : TypeToken<List<LrcLibResponse>>() {}.type
                    gson.fromJson(response.body?.string(), type) ?: emptyList()
                } else emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
