package com.music.bitchord.playback

import android.app.SearchManager
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import com.music.bitchord.data.model.SPOTIFY_ALBUM_PREFIX
import com.music.bitchord.data.model.SPOTIFY_ARTIST_PREFIX
import com.music.bitchord.data.model.SPOTIFY_TRACK_PREFIX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.spotify.SPOTIFY_PAGE_PREFIX
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What an intent from outside the app turned out to be asking for. */
sealed interface LinkRequest {
    /**
     * A Spotify track, addressed by the same `spotify:track:<id>` key a row in
     * BitChord's queue carries. A web link's bare id is rewritten to that key
     * here so the composition never has to know which shape arrived.
     */
    data class Track(val videoId: String) : LinkRequest

    /** An album, playlist or artist page, by its Spotify browse id. */
    data class Page(val browseId: String) : LinkRequest

    /**
     * Words rather than an id: "play Blinding Lights", or a shared search URL.
     *
     * [play] separates the two. A spoken request is an instruction — it should
     * start the best match, not leave a list on screen for someone whose phone
     * is in their pocket — while a search *link* is a page somebody meant to
     * show you.
     */
    data class Search(val query: String, val play: Boolean) : LinkRequest

    /** "Play music", with nothing said about what. */
    data object Resume : LinkRequest

    /**
     * An audio file another app asked to have played — "Open with" from a file
     * manager, a tapped attachment — by the `content://` or `file://` uri it
     * handed over. See [com.music.bitchord.data.LocalMediaRepository.songFromUri].
     */
    data class LocalFile(val uri: Uri) : LinkRequest
}

/**
 * Links and voice requests handed to BitChord from elsewhere on the device.
 *
 * The same relay [PlayerDeepLink] is, and for the same reason: what has to
 * happen — start a queue, push a page, run a search — is all inside
 * `BitChordApp`'s composition, which [MainActivity][com.music.bitchord.MainActivity]
 * has no handle on. The activity reads the intent, this holds the answer, and
 * the composition serves it once its controller and view model exist.
 *
 * Kept apart from [PlayerDeepLink] rather than folded into it because the two
 * are answered by different things at different times: opening the player is a
 * boolean the sheet reads, while this is a request that may take a network
 * round trip before anything happens on screen.
 */
object MusicLink {

    /**
     * Marks an intent as already read.
     *
     * MainActivity is `singleTask` and declares no `configChanges`, so a theme
     * or font-size change destroys and recreates it — with `getIntent()` still
     * returning the link that launched it. Without this, rotating the phone an
     * hour later would replay the shared song over whatever is playing.
     */
    private const val EXTRA_CONSUMED = "bitchord.linkConsumed"

    private val _pending = MutableStateFlow<LinkRequest?>(null)

    /** The outstanding request, or null. Cleared by [handled]. */
    val pending: StateFlow<LinkRequest?> = _pending.asStateFlow()

    /** Reads an incoming intent, and reports whether it carried a request. */
    fun consume(intent: Intent?): Boolean {
        if (intent == null || intent.getBooleanExtra(EXTRA_CONSUMED, false)) return false
        val request = when (intent.action) {
            // Only the audio filter in the manifest takes these two schemes, so
            // either one is a file to play rather than a link to look up.
            Intent.ACTION_VIEW -> intent.data?.let { uri ->
                if (uri.scheme == "content" || uri.scheme == "file") LinkRequest.LocalFile(uri) else parse(uri)
            }
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
                ?.let(::firstUrl)
                ?.let { parse(Uri.parse(it)) }
            // The assistant's "play <something>". An empty query is the whole
            // point of the Resume case: "play music" names nothing, and the
            // useful answer is to carry on with what was already on.
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> {
                val query = intent.getStringExtra(SearchManager.QUERY).orEmpty().trim()
                if (query.isEmpty()) LinkRequest.Resume else LinkRequest.Search(query, play = true)
            }
            else -> null
        } ?: return false
        intent.putExtra(EXTRA_CONSUMED, true)
        _pending.value = request
        return true
    }

    /**
     * Called once the request has actually been acted on.
     *
     * By whoever acted, not by whoever set it — this object outlives the
     * composition, and a request left standing would be served again by the
     * next one, which is the shared song starting over on the first
     * configuration change.
     */
    fun handled() {
        _pending.value = null
    }

    /**
     * What a Spotify web URL points at, or null for one this app has nothing
     * to show for.
     *
     * Only `open.spotify.com` is claimed in the manifest. A `spotify.link`
     * short URL is deliberately not resolved here: its destination is only
     * known after a redirect, and guessing would name the wrong row.
     */
    fun parse(uri: Uri): LinkRequest? {
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        val scheme = uri.scheme?.lowercase()
        val segments = uri.pathSegments.orEmpty()
        return when {
            scheme == "https" && (host == "open.spotify.com" || host == "spotify.com") -> {
                when (segments.firstOrNull()) {
                    "track" -> segments.getOrNull(1)?.let(::cleanId)?.let(::track)
                    "album" -> segments.getOrNull(1)?.let(::cleanId)
                        ?.let { LinkRequest.Page(SPOTIFY_ALBUM_PREFIX + it) }
                    "playlist" -> segments.getOrNull(1)?.let(::cleanId)
                        ?.let { LinkRequest.Page(SPOTIFY_PAGE_PREFIX + it) }
                    "artist" -> segments.getOrNull(1)?.let(::cleanId)
                        ?.let { LinkRequest.Page(SPOTIFY_ARTIST_PREFIX + it) }
                    else -> null
                }
            }
            scheme == "vitrone" -> {
                when (host) {
                    "track" -> segments.getOrNull(1)?.let(::cleanId)?.let(::track)
                    "album" -> segments.getOrNull(1)?.let(::cleanId)
                        ?.let { LinkRequest.Page(SPOTIFY_ALBUM_PREFIX + it) }
                    "playlist" -> segments.getOrNull(1)?.let(::cleanId)
                        ?.let { LinkRequest.Page(SPOTIFY_PAGE_PREFIX + it) }
                    "artist" -> segments.getOrNull(1)?.let(::cleanId)
                        ?.let { LinkRequest.Page(SPOTIFY_ARTIST_PREFIX + it) }
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun cleanId(id: String): String? = id.trim().takeIf { it.isNotEmpty() }

    private fun track(id: String): LinkRequest.Track? =
        cleanId(id)?.let { LinkRequest.Track(SPOTIFY_TRACK_PREFIX + it) }

    /** The first http(s) URL in shared text; share sheets rarely send a bare link. */
    private fun firstUrl(text: String): String? = URL_IN_TEXT.find(text)?.value

    private val URL_IN_TEXT = Regex("""https?://\S+""")
}

/** Public Vitrone URLs built from the ids already carried by BitChord rows.
 *
 * Share URLs point to this app's own scheme so tapping a shared link opens the
 * song in Vitrone rather than sending the listener to Spotify's web site.
 */
object SpotifyLinks {

    private const val BASE = "vitrone://track"

    /** The app URL for a row id, or null when the row has no Spotify id. */
    fun url(id: String): String? = when {
        id.startsWith(SPOTIFY_TRACK_PREFIX) -> "$BASE/${id.removePrefix(SPOTIFY_TRACK_PREFIX)}"
        id.startsWith(SPOTIFY_ALBUM_PREFIX) -> "vitrone://album/${id.removePrefix(SPOTIFY_ALBUM_PREFIX)}"
        id.startsWith(SPOTIFY_ARTIST_PREFIX) -> "vitrone://artist/${id.removePrefix(SPOTIFY_ARTIST_PREFIX)}"
        id.startsWith(SPOTIFY_PAGE_PREFIX) -> "vitrone://playlist/${id.removePrefix(SPOTIFY_PAGE_PREFIX)}"
        else -> null
    }

    /**
     * Share text for a song: its own page when Spotify knows the id, otherwise
     * a public Spotify search for the title and artist. Nothing about a row is
     * ever turned into a YouTube URL.
     */
    fun shareText(song: Song): String =
        url(song.videoId) ?: searchUrl(listOf(song.title, song.artist)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { "Spotify" })

    fun searchUrl(query: String): String = "https://open.spotify.com/search/${Uri.encode(query)}"
}

/**
 * A request from Android Auto's "sign in" browse item for the phone app to
 * open the Spotify sign-in screen. PlaybackService raises it; MainActivity
 * shows the same [SpotifyLoginScreen][com.music.bitchord.auth.SpotifyLoginScreen]
 * the account pages use, so there is one login callback in the app.
 */
object SpotifyLoginLink {
    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    fun request() {
        _pending.value = true
    }

    fun handled() {
        _pending.value = false
    }
}
