package com.music.bitchord.data.spotify

import com.music.bitchord.auth.SpotifySession
import com.music.bitchord.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Base64

/**
 * The app's single Spotify client: official Web API only.
 *
 * Every call goes to `https://api.spotify.com/v1/...` through [Http.transportClient]
 * with a token obtained from [SpotifySession.accessToken]. A 401 triggers one
 * [SpotifySession.refresh] and one retry; a short `Retry-After` (at most three
 * seconds) is honoured once; a 5xx is retried once. Nothing here waits
 * unboundedly, and no token is ever logged.
 *
 * Errors are thrown as [IllegalStateException] (or [IllegalArgumentException]
 * for invalid arguments) with a short message so callers can use
 * `runCatching { ... }`: the status, and for a 4xx the reason Spotify itself
 * gives ("Invalid limit"), which is what makes a 400 diagnosable. This API
 * returns metadata and controls Web API playback; [SpotifyTrackFull.previewUrl]
 * is not an audio stream and is never used for playback.
 */
object SpotifyWebApi {

    private const val HOST = "api.spotify.com"
    private const val MAX_PAGES = 200
    private const val IDS_PER_REQUEST = 50
    private const val SERVER_RETRY_DELAY_MS = 250L

    /**
     * The most results one search request may ask for. Since February 2026 a
     * development-mode app is held to 10 (it was 50, and the default 5); anything
     * larger is refused with a 400 "Invalid limit". More results than this need
     * a second request at a higher `offset`.
     */
    private const val SEARCH_MAX_LIMIT = 10

    private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    private val IMAGE_MEDIA_TYPE = "image/jpeg".toMediaType()
    private val EMPTY_JSON: RequestBody = "{}".toRequestBody(JSON_MEDIA_TYPE)

    private val json = Json {
        ignoreUnknownKeys = true
        // Spotify sends null for fields that are absent in older responses.
        coerceInputValues = true
        // Needed so optional request fields are omitted, not sent as null.
        explicitNulls = false
    }

    // ---- Profile and library ------------------------------------------------

    suspend fun currentUser(): SpotifyUserProfile =
        decode<SpotifyUserProfile>(call("GET", url("v1", "me")))

    suspend fun playlists(offset: Int = 0, limit: Int = 50): List<SpotifyPlaylistFull> =
        playlistsPage(offset, limit).items

    private suspend fun playlistsPage(offset: Int, limit: Int): Paged<SpotifyPlaylistFull> {
        val page = decode<Paged<PlaylistWire>>(
            call(
                "GET",
                url("v1", "me", "playlists", query = mapOf("offset" to offset, "limit" to limit)),
            ),
        )
        return Paged(
            items = page.items.map { it.toFull() },
            total = page.total,
            offset = page.offset,
            limit = page.limit,
            next = page.next,
        )
    }

    suspend fun allPlaylists(onPage: (List<SpotifyPlaylistFull>) -> Unit = {}): List<SpotifyPlaylistFull> =
        collectPages(50, { offset, limit -> playlistsPage(offset, limit) }, onPage)

    suspend fun savedTracks(offset: Int = 0, limit: Int = 50): List<SpotifyTrackFull> =
        savedTracksPage(offset, limit).items

    private suspend fun savedTracksPage(offset: Int, limit: Int): Paged<SpotifyTrackFull> {
        val page = decode<Paged<SavedTrackWire>>(
            call(
                "GET",
                url("v1", "me", "tracks", query = mapOf("offset" to offset, "limit" to limit)),
            ),
        )
        return Paged(
            items = page.items.map { it.track },
            total = page.total,
            offset = page.offset,
            limit = page.limit,
            next = page.next,
        )
    }

    suspend fun allSavedTracks(onPage: (List<SpotifyTrackFull>) -> Unit = {}): List<SpotifyTrackFull> =
        collectPages(50, { offset, limit -> savedTracksPage(offset, limit) }, onPage)

    // ---- Playlists ----------------------------------------------------------

    suspend fun playlist(id: String, fields: String? = null): SpotifyPlaylistFull {
        val wire = decode<PlaylistWire>(
            call("GET", url("v1", "playlists", id, query = mapOf("fields" to fields))),
        )
        return wire.toFull()
    }

    /** Uses `/items`, not the retired `/tracks`, and relinks tracks by [market]. */
    suspend fun playlistItems(
        id: String,
        offset: Int = 0,
        limit: Int = 100,
        market: String? = "from_token",
    ): Paged<SpotifyPlaylistItem> {
        val page = decode<Paged<PlaylistItemWire>>(
            call(
                "GET",
                url(
                    "v1", "playlists", id, "items",
                    query = mapOf("offset" to offset, "limit" to limit, "market" to market),
                ),
            ),
        )
        return Paged(
            items = page.items.map { it.toItem() },
            total = page.total,
            offset = page.offset,
            limit = page.limit,
            next = page.next,
        )
    }

    suspend fun allPlaylistItems(
        id: String,
        onPage: (List<SpotifyPlaylistItem>) -> Unit = {},
    ): List<SpotifyPlaylistItem> =
        collectPages(100, { offset, limit -> playlistItems(id, offset, limit) }, onPage)

    // ---- Catalogue ----------------------------------------------------------

    suspend fun album(id: String): SpotifyAlbum =
        decode<SpotifyAlbum>(call("GET", url("v1", "albums", id)))

    suspend fun albumTracks(id: String, offset: Int = 0, limit: Int = 50): Paged<SpotifyTrackFull> =
        decode<Paged<SpotifyTrackFull>>(
            call(
                "GET",
                url(
                    "v1", "albums", id, "tracks",
                    query = mapOf("offset" to offset, "limit" to limit),
                ),
            ),
        )

    suspend fun artist(id: String): SpotifyArtist =
        decode<SpotifyArtist>(call("GET", url("v1", "artists", id)))

    suspend fun artistAlbums(
        id: String,
        includeGroups: String = "album,single",
        limit: Int = 50,
    ): Paged<SpotifyAlbum> =
        decode<Paged<SpotifyAlbum>>(
            call(
                "GET",
                url(
                    "v1", "artists", id, "albums",
                    query = mapOf("include_groups" to includeGroups, "limit" to limit),
                ),
            ),
        )

    suspend fun artistTopTracks(id: String, market: String? = "from_token"): List<SpotifyTrackFull> =
        decode<TopTracksWire>(
            call(
                "GET",
                url("v1", "artists", id, "top-tracks", query = mapOf("market" to market)),
            ),
        ).tracks

    suspend fun relatedArtists(id: String): List<SpotifyArtist> =
        decode<RelatedArtistsWire>(call("GET", url("v1", "artists", id, "related-artists"))).artists

    /**
     * [limit] is held to [SEARCH_MAX_LIMIT]: a larger one is a 400 for every
     * development-mode app. The default is that maximum.
     */
    suspend fun search(
        query: String,
        types: String = "track,album,artist,playlist",
        limit: Int = SEARCH_MAX_LIMIT,
        market: String? = null,
    ): SpotifySearchResult {
        val wire = decode<SearchWire>(
            call(
                "GET",
                url(
                    "v1", "search",
                    query = mapOf(
                        "q" to query,
                        "type" to types,
                        "limit" to limit.coerceIn(1, SEARCH_MAX_LIMIT),
                        "offset" to 0,
                        "market" to market,
                    ),
                ),
            ),
        )
        return SpotifySearchResult(
            tracks = wire.tracks,
            albums = wire.albums,
            artists = wire.artists,
            playlists = wire.playlists?.let { page ->
                Paged(
                    items = page.items.mapNotNull { it?.toFull() },
                    total = page.total,
                    offset = page.offset,
                    limit = page.limit,
                    next = page.next,
                )
            },
        )
    }

    // ---- Discovery ----------------------------------------------------------

    suspend fun newReleases(limit: Int = 20): Paged<SpotifyAlbum> =
        decode<NewReleasesWire>(
            call("GET", url("v1", "browse", "new-releases", query = mapOf("limit" to limit))),
        ).albums ?: Paged()

    suspend fun categories(limit: Int = 50, offset: Int = 0): Paged<SpotifyCategory> {
        val wire = decode<CategoriesWire>(
            call("GET", url("v1", "browse", "categories", query = mapOf("limit" to limit, "offset" to offset))),
        ).categories ?: return Paged()
        return Paged(wire.items, wire.total, wire.offset, wire.limit, wire.next)
    }

    suspend fun allCategories(): List<SpotifyCategory> =
        collectPages(50, { offset, limit -> categories(limit, offset) }, {})

    suspend fun categoryPlaylists(categoryId: String, limit: Int = 50): Paged<SpotifyPlaylistFull> {
        val page = decode<CategoryPlaylistsWire>(
            call("GET", url("v1", "browse", "categories", categoryId, "playlists", query = mapOf("limit" to limit))),
        ).playlists ?: return Paged()
        return Paged(page.items.map { it.toFull() }, page.total, page.offset, page.limit, page.next)
    }

    suspend fun featuredPlaylists(limit: Int = 20): Paged<SpotifyPlaylistFull> =
        decode<FeaturedPlaylistsWire>(
            call("GET", url("v1", "browse", "featured-playlists", query = mapOf("limit" to limit))),
        ).playlists
            ?.items
            ?.map { it.toFull() }
            ?.let { items -> Paged(items, items.size, 0, limit, null) }
            ?: Paged()

    suspend fun topArtists(limit: Int = 20): Paged<SpotifyArtist> =
        decode<Paged<SpotifyArtist>>(
            call("GET", url("v1", "me", "top", "artists", query = mapOf("limit" to limit))),
        )

    suspend fun topTracks(limit: Int = 20): Paged<SpotifyTrackFull> =
        decode<Paged<SpotifyTrackFull>>(
            call("GET", url("v1", "me", "top", "tracks", query = mapOf("limit" to limit))),
        )

    suspend fun recentlyPlayed(limit: Int = 20): Paged<SpotifyPlayHistory> {
        val page = decode<Paged<PlayHistoryWire>>(
            call(
                "GET",
                url("v1", "me", "player", "recently-played", query = mapOf("limit" to limit)),
            ),
        )
        return Paged(
            items = page.items.map { it.toHistory() },
            total = page.total,
            offset = page.offset,
            limit = page.limit,
            next = page.next,
        )
    }

    // ---- Player -------------------------------------------------------------

    suspend fun devices(): List<SpotifyDevice> =
        decode<DevicesWire>(call("GET", url("v1", "me", "player", "devices"))).devices

    suspend fun playbackState(): SpotifyPlaybackState? {
        val text = call("GET", url("v1", "me", "player"))
        if (text.isBlank()) return null // 204: no active playback
        return decode<PlaybackWire>(text).toState()
    }

    suspend fun transferPlayback(deviceId: String, play: Boolean = false) {
        val payload = json.encodeToString(TransferWire(deviceIds = listOf(deviceId), play = play))
        call("PUT", url("v1", "me", "player"), bodyOf(payload))
    }

    /**
     * Starts [uris] or [contextUri] on [deviceId], optionally at [offsetUri]
     * and [positionMs]. With both collections absent this resumes playback.
     * Spotify accepts one of `uris` or `context_uri`, never both.
     */
    suspend fun play(
        uris: List<String>? = null,
        contextUri: String? = null,
        deviceId: String? = null,
        positionMs: Long? = null,
        offsetUri: String? = null,
    ) {
        require(uris == null || contextUri == null) { "Pass either uris or contextUri, not both" }
        val payload = json.encodeToString(
            PlayWire(
                contextUri = contextUri,
                uris = uris?.takeIf { it.isNotEmpty() },
                offset = offsetUri?.let { PlayOffsetWire(uri = it) },
                positionMs = positionMs,
            ),
        )
        call(
            "PUT",
            url("v1", "me", "player", "play", query = mapOf("device_id" to deviceId)),
            bodyOf(payload),
        )
    }

    suspend fun pause(deviceId: String? = null) {
        call("PUT", url("v1", "me", "player", "pause", query = mapOf("device_id" to deviceId)))
    }

    suspend fun resume(deviceId: String? = null) = play(deviceId = deviceId)

    suspend fun next(deviceId: String? = null) {
        call("PUT", url("v1", "me", "player", "next", query = mapOf("device_id" to deviceId)))
    }

    suspend fun previous(deviceId: String? = null) {
        call("PUT", url("v1", "me", "player", "previous", query = mapOf("device_id" to deviceId)))
    }

    suspend fun seek(positionMs: Long, deviceId: String? = null) {
        require(positionMs >= 0) { "positionMs must not be negative" }
        call(
            "PUT",
            url(
                "v1", "me", "player", "seek",
                query = mapOf("position_ms" to positionMs, "device_id" to deviceId),
            ),
        )
    }

    suspend fun setShuffle(state: Boolean, deviceId: String? = null) {
        call(
            "PUT",
            url(
                "v1", "me", "player", "shuffle",
                query = mapOf("state" to state, "device_id" to deviceId),
            ),
        )
    }

    suspend fun setRepeat(state: String, deviceId: String? = null) {
        require(state in setOf("track", "context", "off")) {
            "repeat state must be track, context or off"
        }
        call(
            "PUT",
            url(
                "v1", "me", "player", "repeat",
                query = mapOf("state" to state, "device_id" to deviceId),
            ),
        )
    }

    suspend fun setVolume(percent: Int, deviceId: String? = null) {
        require(percent in 0..100) { "volume percent must be between 0 and 100" }
        call(
            "PUT",
            url(
                "v1", "me", "player", "volume",
                query = mapOf("volume_percent" to percent, "device_id" to deviceId),
            ),
        )
    }

    suspend fun queue(): SpotifyQueue? {
        val text = call("GET", url("v1", "me", "player", "queue"))
        if (text.isBlank()) return null
        return decode<QueueWire>(text).toQueue()
    }

    suspend fun addToQueue(uri: String, deviceId: String? = null) {
        call(
            "POST",
            url(
                "v1", "me", "player", "queue",
                query = mapOf("uri" to uri, "device_id" to deviceId),
            ),
        )
    }

    // ---- Saved library ------------------------------------------------------

    suspend fun savedTracksContains(ids: List<String>): List<Boolean> =
        contains("v1", "me", "tracks", "contains", ids = ids)

    suspend fun saveTracks(ids: List<String>) = mutate("PUT", arrayOf("v1", "me", "tracks"), ids)

    suspend fun removeSavedTracks(ids: List<String>) =
        mutate("DELETE", arrayOf("v1", "me", "tracks"), ids)

    suspend fun savedAlbumsContains(ids: List<String>): List<Boolean> =
        contains("v1", "me", "albums", "contains", ids = ids)

    suspend fun saveAlbums(ids: List<String>) = mutate("PUT", arrayOf("v1", "me", "albums"), ids)

    suspend fun removeSavedAlbums(ids: List<String>) =
        mutate("DELETE", arrayOf("v1", "me", "albums"), ids)

    // ---- Following ----------------------------------------------------------

    suspend fun followedArtistsContains(ids: List<String>): List<Boolean> =
        contains(
            "v1", "me", "following", "contains",
            ids = ids,
            extraQuery = mapOf("type" to "artist"),
        )

    suspend fun followArtists(ids: List<String>) = mutate(
        "PUT",
        arrayOf("v1", "me", "following"),
        ids,
        extraQuery = mapOf("type" to "artist"),
    )

    suspend fun unfollowArtists(ids: List<String>) = mutate(
        "DELETE",
        arrayOf("v1", "me", "following"),
        ids,
        extraQuery = mapOf("type" to "artist"),
    )

    /**
     * Whether the current account follows each given playlist id, in order.
     * Spotify has no bulk "me/playlists/contains": the closest official check
     * is `/playlists/{id}/followers/contains?ids=<current user id>`, so one
     * request is made per playlist (the list itself bounds the work).
     */
    suspend fun followedPlaylistsContains(ids: List<String>): List<Boolean> {
        val clean = ids.filter { it.isNotBlank() }
        if (clean.isEmpty()) return emptyList()
        val me = currentUser().id
        return clean.map { playlistId ->
            val answers = decode<List<Boolean>>(
                call(
                    "GET",
                    url(
                        "v1", "playlists", playlistId, "followers", "contains",
                        query = mapOf("ids" to me),
                    ),
                ),
            )
            answers.firstOrNull() ?: false
        }
    }

    // ---- Playlist editing ---------------------------------------------------

    suspend fun createPlaylist(
        userId: String,
        name: String,
        description: String? = null,
        public: Boolean = false,
    ): SpotifyPlaylistFull {
        val payload = json.encodeToString(
            PlaylistDetailsWire(name = name, description = description, isPublic = public),
        )
        return decode<PlaylistWire>(
            call("POST", url("v1", "users", userId, "playlists"), bodyOf(payload)),
        ).toFull()
    }

    suspend fun updatePlaylist(
        id: String,
        name: String? = null,
        description: String? = null,
        public: Boolean? = null,
    ): SpotifyPlaylistFull {
        val payload = json.encodeToString(
            PlaylistDetailsWire(name = name, description = description, isPublic = public),
        )
        return decode<PlaylistWire>(
            call("PUT", url("v1", "playlists", id), bodyOf(payload)),
        ).toFull()
    }

    /** Appends track URIs, chunked at Spotify's 100-URI limit per request. */
    suspend fun addPlaylistItems(id: String, uris: List<String>, position: Int? = null) {
        uris.filter { it.isNotBlank() }.chunked(IDS_PER_REQUEST * 2)
            .forEachIndexed { index, chunk ->
                val payload = json.encodeToString(
                    AddItemsWire(uris = chunk, position = if (index == 0) position else null),
                )
                call("POST", url("v1", "playlists", id, "items"), bodyOf(payload))
            }
    }

    /** Removes every occurrence of each URI, chunked at Spotify's 100-item limit. */
    suspend fun removePlaylistItems(id: String, uris: List<String>, snapshotId: String? = null) {
        uris.filter { it.isNotBlank() }.chunked(IDS_PER_REQUEST * 2).forEach { chunk ->
            val payload = json.encodeToString(
                RemoveItemsWire(items = chunk.map { UriWire(it) }, snapshotId = snapshotId),
            )
            call("DELETE", url("v1", "playlists", id, "items"), bodyOf(payload))
        }
    }

    suspend fun reorderPlaylistItems(
        id: String,
        rangeStart: Int,
        insertBefore: Int,
        snapshotId: String? = null,
    ) {
        val payload = json.encodeToString(
            ReorderWire(rangeStart, insertBefore, snapshotId),
        )
        call("PUT", url("v1", "playlists", id, "items"), bodyOf(payload))
    }

    /** Spotify has no delete: unfollowing removes the playlist from the account. */
    suspend fun deletePlaylist(id: String) {
        call("DELETE", url("v1", "playlists", id))
    }

    suspend fun followPlaylist(id: String, public: Boolean = false) {
        val payload = json.encodeToString(FollowPlaylistWire(public))
        call("PUT", url("v1", "playlists", id, "followers"), bodyOf(payload))
    }

    suspend fun unfollowPlaylist(id: String) {
        call("DELETE", url("v1", "playlists", id, "followers"))
    }

    /** JPEG base64, at most 256 KB, matching Spotify's cover-upload contract. */
    suspend fun uploadPlaylistCover(id: String, jpegBase64: String) {
        val bytes = Base64.getDecoder().decode(jpegBase64)
        check(bytes.size <= 256 * 1024) { "Spotify playlist covers must be at most 256 KB" }
        call(
            "PUT",
            url("v1", "playlists", id, "images"),
            bytes.toRequestBody(IMAGE_MEDIA_TYPE),
        )
    }

    // ---- Paging, ids and transport -----------------------------------------

    /** Offset paging only; Spotify's absolute `next` URL is never followed. */
    private suspend fun <T> collectPages(
        pageSize: Int,
        fetch: suspend (offset: Int, limit: Int) -> Paged<T>,
        onPage: (List<T>) -> Unit,
    ): List<T> = withContext(Dispatchers.IO) {
        val all = ArrayList<T>()
        var offset = 0
        repeat(MAX_PAGES) {
            val page = fetch(offset, pageSize)
            if (page.items.isNotEmpty()) {
                all.addAll(page.items)
                onPage(page.items)
            }
            if (page.items.isEmpty() || page.next == null) return@withContext all
            offset += page.items.size
        }
        all
    }

    /** Answers from `*.contains` endpoints are bare booleans in request order. */
    private suspend fun contains(
        vararg segments: String,
        ids: List<String>,
        extraQuery: Map<String, Any?> = emptyMap(),
    ): List<Boolean> {
        val clean = ids.filter { it.isNotBlank() }
        if (clean.isEmpty()) return emptyList()
        val answers = ArrayList<Boolean>(clean.size)
        clean.chunked(IDS_PER_REQUEST).forEach { chunk ->
            answers.addAll(
                decode<List<Boolean>>(
                    call(
                        "GET",
                        url(segments.toList(), extraQuery + ("ids" to chunk.joinToString(","))),
                    ),
                ),
            )
        }
        return answers
    }

    private suspend fun mutate(
        method: String,
        segments: Array<String>,
        ids: List<String>,
        extraQuery: Map<String, Any?> = emptyMap(),
    ) {
        ids.filter { it.isNotBlank() }.chunked(IDS_PER_REQUEST).forEach { chunk ->
            call(
                method,
                url(segments.toList(), extraQuery + ("ids" to chunk.joinToString(","))),
            )
        }
    }

    private fun url(vararg segments: String, query: Map<String, Any?> = emptyMap()): String =
        url(segments.toList(), query)

    private fun url(segments: List<String>, query: Map<String, Any?>): String {
        val builder = HttpUrl.Builder().scheme("https").host(HOST)
        segments.forEach { builder.addPathSegment(it) }
        query.forEach { (key, value) ->
            if (value != null) builder.addQueryParameter(key, value.toString())
        }
        return builder.build().toString()
    }

    private fun bodyOf(text: String): RequestBody = text.toRequestBody(JSON_MEDIA_TYPE)

    private inline fun <reified T> decode(text: String): T = try {
        json.decodeFromString<T>(text)
    } catch (error: SerializationException) {
        // The JSON path in the message is what identifies a schema change; the
        // body itself is never logged, so no account data leaves the device.
        android.util.Log.w("SpotifyWebApi", "decode failed for ${T::class.java.simpleName}: ${error.message}")
        throw IllegalStateException("Spotify response could not be decoded", error)
    } catch (error: IllegalArgumentException) {
        android.util.Log.w("SpotifyWebApi", "decode failed for ${T::class.java.simpleName}: ${error.message}")
        throw IllegalStateException("Spotify response could not be decoded", error)
    }

    /**
     * The reason Spotify gives for a refusal (`{"error":{"message":"Invalid limit"}}`),
     * as `": Invalid limit"`, or nothing when the body says none. It is Spotify's
     * own text about the request, never the token, and without it a 400 says only
     * that something was wrong.
     */
    private fun errorDetail(body: String): String =
        runCatching { org.json.JSONObject(body).optJSONObject("error")?.optString("message") }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(160)
            ?.let { ": $it" }
            .orEmpty()

    private suspend fun call(
        method: String,
        url: String,
        body: RequestBody? = null,
    ): String {
        val webApi = runCatching { com.music.bitchord.BitChordApplication.spotifyWebApi }.getOrNull()
        val webToken = webApi?.validAccessToken()
        var token = webToken ?: SpotifySession.accessToken()
            ?: throw IllegalStateException("Spotify is not signed in")
        val usingWebApi = webToken != null
        var refreshed = false
        var rateLimited = false
        var serverRetried = false

        while (true) {
            val effectiveBody = body ?: if (method == "GET" || method == "HEAD") null else EMPTY_JSON
            val request = Request.Builder()
                .url(url)
                .method(method, effectiveBody)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .build()
            val response = try {
                execute(request)
            } catch (error: IOException) {
                throw IllegalStateException("Spotify request failed: network error", error)
            }

            when {
                response.code in 200..299 -> return response.text

                response.code == 401 && !refreshed -> {
                    refreshed = true
                    token = if (usingWebApi) {
                        webApi?.forceRefresh() ?: SpotifySession.refresh()
                    } else {
                        SpotifySession.refresh()
                    } ?: throw IllegalStateException("Spotify session expired. Please sign in again.")
                }

                response.code == 401 ->
                    throw IllegalStateException("Spotify request was not authorized (401)")

                response.code == 429 && !rateLimited -> {
                    rateLimited = true
                    val seconds = response.retryAfterSeconds
                    if (seconds == null || seconds !in 0..3) {
                        throw IllegalStateException("Spotify rate limit reached (429). Try again later.")
                    }
                    if (seconds > 0) delay(seconds * 1_000L)
                }

                response.code == 429 ->
                    throw IllegalStateException("Spotify rate limit reached (429). Try again later.")

                response.code in 500..599 && !serverRetried -> {
                    serverRetried = true
                    delay(SERVER_RETRY_DELAY_MS)
                }

                response.code in 500..599 ->
                    throw IllegalStateException("Spotify service error (${response.code})")

                else -> throw IllegalStateException(
                    "Spotify request failed (${response.code})${errorDetail(response.text)}",
                )
            }
        }
    }

    private suspend fun execute(request: Request): RawResponse = withContext(Dispatchers.IO) {
        Http.transportClient.newCall(request).execute().use { response ->
            // The body is consumed so the connection can be reused; only Spotify's
            // short error message is ever surfaced from it, see [errorDetail].
            RawResponse(
                code = response.code,
                text = response.body?.string().orEmpty(),
                retryAfterSeconds = response.header("Retry-After")?.trim()?.toLongOrNull(),
            )
        }
    }

    private data class RawResponse(
        val code: Int,
        val text: String,
        val retryAfterSeconds: Long?,
    )
}
