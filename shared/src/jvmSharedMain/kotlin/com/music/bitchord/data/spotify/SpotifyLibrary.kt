package com.music.bitchord.data.spotify

import com.music.bitchord.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** A Spotify playlist's page id in the detail stack: this plus the playlist id (or [SpotifyLibrary.LIKED_ID]). */
const val SPOTIFY_PAGE_PREFIX = "spotify:playlist:"
const val SPOTIFY_CATEGORY_PREFIX = "spotify:category:"

data class SpotifyPlaylist(
    val id: String,
    val name: String,
    val owner: String?,
    val imageUrl: String?,
)

data class SpotifyTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Int,
    val imageUrl: String?,
)

/**
 * The Spotify catalogue BitChord's UI already knows how to display.
 *
 * This is now a thin official Web API client: only `https://api.spotify.com/v1`.
 * The old private web-player GraphQL pathfinder queries, persisted-query
 * hashes, `sp_dc` cookie harvesting and web-player headers are gone. The app
 * installs [auth] from its single encrypted PKCE session at startup, so the
 * library, playlists and player all use the same account.
 */
object SpotifyLibrary {
    /** Bearer from the app's one Spotify session. */
    class Tokens(val bearer: String, val clientToken: String? = null)

    fun interface Auth {
        suspend fun tokens(): Tokens?
    }

    /** Installed by each application at start-up; until then every call fails as signed out. */
    @Volatile
    var auth: Auth? = null

    /** A refresh hook installed by the app, used once when the Web API answers 401. */
    @Volatile
    var refresh: (suspend () -> Unit)? = null

    const val LIKED_ID = "liked"

    private const val API = "https://api.spotify.com/v1"
    private const val LIKED_COVER = "https://misc.scdn.co/liked-songs/liked-songs-640.png"
    private const val MAX_PAGES = 200

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    /** Every playlist in the library, however many pages it takes. */
    suspend fun playlists(): List<SpotifyPlaylist> = withContext(Dispatchers.IO) {
        val collected = paged("me/playlists", 50, {}, ::parseWebPlaylistsPage)
        // Spotify's playlists endpoint excludes Liked Songs; keep the familiar
        // first row without pretending it is an ordinary playlist.
        listOf(SpotifyPlaylist(LIKED_ID, "Liked Songs", null, LIKED_COVER)) + collected
    }

    /**
     * Every track of a playlist, however long. [onPage] gets the running list
     * after each page, so a thousand-song playlist fills in as it loads
     * rather than appearing all at once at the end.
     */
    suspend fun tracks(
        playlistId: String,
        onPage: (List<SpotifyTrack>) -> Unit = {},
    ): List<SpotifyTrack> = withContext(Dispatchers.IO) {
        val path = if (playlistId == LIKED_ID) "me/tracks" else "playlists/$playlistId/items"
        val limit = if (playlistId == LIKED_ID) 50 else 100
        val parser: (JsonObject) -> List<SpotifyTrack> = { page ->
            if (playlistId == LIKED_ID) parseWebSavedTracksPage(page) else parseWebPlaylistTracksPage(page)
        }
        val collected = paged(path, limit, onPage, parser)
        collected
    }

    /**
     * The playlist's cover at the largest official image size. The library
     * list carries a thumbnail; the detail header asks for the full artwork.
     */
    suspend fun cover(playlistId: String): String? = withContext(Dispatchers.IO) {
        if (playlistId == LIKED_ID) return@withContext LIKED_COVER
        val root = get("playlists/$playlistId") {
            addQueryParameter(
                "fields",
                "id,name,images,owner.display_name,snapshot_id,tracks.total",
            )
        }
        root.arr("images").orEmpty().largestImage()
    }

    private suspend fun <T> paged(
        path: String,
        limit: Int,
        onPage: (List<T>) -> Unit,
        parse: (JsonObject) -> List<T>,
    ): List<T> {
        val collected = mutableListOf<T>()
        var offset = 0
        repeat(MAX_PAGES) {
            val page = get(path) {
                addQueryParameter("limit", limit.toString())
                addQueryParameter("offset", offset.toString())
            }
            val rawItems = page.arr("items").orEmpty()
            val items = parse(page)
            collected += items
            onPage(collected.toList())
            val total = page.int("total") ?: (offset + rawItems.size)
            val next = page["next"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }
            offset += rawItems.size
            if (rawItems.isEmpty() || next == null || offset >= total) return collected
        }
        return collected
    }

    private suspend fun get(
        path: String,
        query: okhttp3.HttpUrl.Builder.() -> Unit = {},
    ): JsonObject {
        for (attempt in 0..1) {
            val token = auth?.tokens()?.bearer
                ?: throw IllegalStateException("Spotify sign-in required")
            val url = "$API/$path".toHttpUrl().newBuilder().apply(query).build()
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
            var retry = false
            var result: JsonObject? = null
            Http.transportClient.newCall(request).execute().use { response ->
                val payload = response.body.string()
                if (response.code == 401 && attempt == 0) {
                    retry = true
                } else if (!response.isSuccessful) {
                    val message = runCatching {
                        json.parseToJsonElement(payload).jsonObject.obj("error")?.str("message")
                    }.getOrNull()
                    throw IllegalStateException(
                        "Spotify request failed (${response.code})${message?.let { ": $it" }.orEmpty()}",
                    )
                } else {
                    result = json.parseToJsonElement(payload).jsonObject
                }
            }
            if (retry) {
                refresh?.invoke()
                continue
            }
            result?.let { return it }
        }
        throw IllegalStateException("Spotify sign-in expired")
    }
}


/** Parses `GET /v1/me/playlists` into the rows the library screen draws. */
internal fun parseWebPlaylistsPage(root: JsonObject): List<SpotifyPlaylist> =
    root.arr("items").orEmpty().mapNotNull { element ->
        val obj = element.jsonObject
        val id = obj.str("id") ?: return@mapNotNull null
        val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        SpotifyPlaylist(
            id = id,
            name = name,
            owner = obj.obj("owner")?.str("display_name"),
            imageUrl = obj.arr("images").orEmpty().firstImage(),
        )
    }

/** Parses `GET /v1/playlists/{id}/items`; every item wraps its track/item. */
internal fun parseWebPlaylistTracksPage(root: JsonObject): List<SpotifyTrack> =
    root.arr("items").orEmpty().mapNotNull { element ->
        val obj = element.jsonObject
        val track = obj.obj("item") ?: obj.obj("track") ?: return@mapNotNull null
        parseTrack(track)
    }

/** Parses `GET /v1/me/tracks` — the same wrapper as playlist items. */
internal fun parseWebSavedTracksPage(root: JsonObject): List<SpotifyTrack> =
    parseWebPlaylistTracksPage(root)

private fun parseTrack(track: JsonObject): SpotifyTrack? {
    val id = track.str("id") ?: return null
    val title = track.str("name")?.takeIf { it.isNotBlank() } ?: return null
    return SpotifyTrack(
        id = id,
        title = title,
        artist = track.arr("artists").orEmpty().joinToString(", ") { artist ->
            artist.jsonObject.str("name").orEmpty()
        }.trim(',', ' '),
        album = track.obj("album")?.str("name"),
        durationMs = track.longOrNull2("duration_ms")?.toInt() ?: 0,
        imageUrl = track.obj("album")?.arr("images").orEmpty().largestImage(),
    )
}

private fun List<JsonElement>.firstImage(): String? = firstOrNull()?.jsonObject?.str("url")

private fun List<JsonElement>.largestImage(): String? =
    mapNotNull { element ->
        val url = element.jsonObject.str("url") ?: return@mapNotNull null
        val area = (element.jsonObject.int("width") ?: 0) *
            (element.jsonObject.int("height") ?: 0)
        url to area
    }.maxByOrNull { it.second }?.first

private fun JsonObject.str(key: String): String? =
    this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull

private fun JsonObject.int(key: String): Int? =
    this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull

private fun JsonObject.longOrNull2(key: String): Long? =
    this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.longOrNull

private fun JsonObject.obj(key: String): JsonObject? =
    this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonObject }.getOrNull() }

private fun JsonObject.arr(key: String): JsonArray? =
    this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonArray }.getOrNull() }
