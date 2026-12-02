package com.music.bitchord.playback

import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.SPOTIFY_ALBUM_PREFIX
import com.music.bitchord.data.model.SPOTIFY_ARTIST_PREFIX
import com.music.bitchord.data.model.SPOTIFY_TRACK_PREFIX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.isUnresolvedSpotify
import com.music.bitchord.data.spotify.SPOTIFY_PAGE_PREFIX
import com.music.bitchord.data.spotify.SpotifyUiAdapter
import com.music.bitchord.data.spotify.SpotifyWebApi
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.QueueCoordinator.asQueueEntry
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Most AutoPlay-suggested tracks kept queued ahead of the current one at once. */
const val MAX_QUEUED_AUTOPLAY = 10

/**
 * Whether AutoPlay is on for the music this device is playing.
 *
 * In a party it is the party's setting and not this phone's: AutoPlay is shared
 * there, so one member's preference cannot be what decides. [localPreference] is
 * `AppSettings.autoplay` and applies everywhere else.
 *
 * Shared by the playback service and by every surface that draws the toggle,
 * because they went their own ways once and the result was a button that lied:
 * the player read the local preference while the service obeyed the party's, so
 * a listener could sit under "AutoPlay on" getting no suggestions at all, press
 * it, and watch the label stay exactly as it was.
 */
fun autoplayEnabledFor(party: ListenTogether.State, localPreference: Boolean): Boolean =
    if (party.inParty) party.playback.autoplayEnabled else localPreference

/**
 * The one device in a party that tops the queue up, or null if there is none.
 *
 * Everybody runs this over the same membership and gets the same answer, which
 * is what stops five phones appending five different sets of suggestions to one
 * queue. The host supplies while it is connected; otherwise the lowest member id
 * takes over, chosen for being stable rather than for meaning anything.
 *
 * Except in a party locked to its host, where there is no stand-in. The server
 * refuses a `queueAdd` from a listener outright — `host_only`, whatever the
 * listener believes it is doing — so electing one produced a control that was
 * always refused, an error on that listener's phone and suggestions for nobody.
 * Returning null instead lets AutoPlay wait for the host, which is what the
 * party's own policy already says should happen.
 */
fun autoplaySupplierId(party: ListenTogether.State): String? {
    if (!party.inParty) return null
    val host = party.members.firstOrNull { it.isHost && it.connected }?.memberId
    if (party.hostOnlyControl) return host
    return host ?: party.members.asSequence()
        .filter { it.connected }
        .minByOrNull { it.memberId }
        ?.memberId
}

/**
 * Whether AutoPlay should forget its last seed and try the current track again.
 *
 * A completed load normally leaves its seed behind to de-duplicate the several
 * player callbacks caused by one queue edit. If that edit leaves the current
 * track with nothing after it, however, the seed is no longer useful: keeping
 * it would make an enabled AutoPlay queue stay empty forever.
 */
fun autoplayQueueNeedsRefresh(
    enabled: Boolean,
    repeatAll: Boolean,
    currentIndex: Int,
    itemCount: Int,
    loadInProgress: Boolean,
): Boolean = enabled &&
    !repeatAll &&
    !loadInProgress &&
    currentIndex >= 0 &&
    currentIndex == itemCount - 1

/**
 * Finds the YouTube id that should seed AutoPlay for a song. Module tracks do not
 * carry YouTube ids, so they are matched on YouTube before the radio request.
 * Spotify rows have no YouTube seed at all and return null.
 */
suspend fun youtubeSeedFor(song: Song): String? {
    // Spotify rows are played by Spotify and have no YouTube radio to seed.
    if (song.isUnresolvedSpotify ||
        song.videoId.startsWith(SPOTIFY_TRACK_PREFIX) ||
        song.videoId.startsWith(SPOTIFY_ALBUM_PREFIX) ||
        song.videoId.startsWith(SPOTIFY_ARTIST_PREFIX) ||
        song.videoId.startsWith(SPOTIFY_PAGE_PREFIX)
    ) return null
    if (SourceRegistry.parseTrackKey(song.videoId) == null) return song.videoId
    val target = TrackMatcher.targetOf(song)
    val query = TrackMatcher.queries(target).firstOrNull() ?: return null
    return YtMusicRepository.search(query, SearchFilter.SONGS)
        .getOrNull()
        ?.filterIsInstance<SearchResult.Track>()
        ?.map { it.song }
        ?.let { TrackMatcher.best(it, target) }
        ?.videoId
}

/**
 * Spotify's `/v1/recommendations` is deprecated (HTTP 403 for apps created after
 * 27 Nov 2024) and there is no replacement. This builds the closest equivalent
 * using the endpoints that still work: take the seed track's artist, look up
 * related artists, then take their top tracks. That gives sonically similar
 * music from artists Spotify itself considers related — the same signal that
 * powers Song Radio and Autoplay inside Spotify's own apps.
 */
suspend fun spotifySeedFor(song: Song): Result<List<Song>> = runCatching {
    val trackId = song.videoId.removePrefix(SPOTIFY_TRACK_PREFIX).takeIf { it.isNotBlank() }
        ?: return@runCatching emptyList()

    // Prefer the artist ID already on the song (SpotifyUiAdapter sets it) to
    // avoid a fragile title search. Fall back to searching for the track.
    val leadArtistId = song.artistId
        ?.takeIf { it.startsWith(SPOTIFY_ARTIST_PREFIX) }
        ?.removePrefix(SPOTIFY_ARTIST_PREFIX)
        ?.takeIf { it.isNotBlank() }
        ?: run {
            val query = "${song.title} ${song.artist}".trim()
            Log.i("Autoplay", "spotifySeedFor: no artistId on song, searching '$query'")
            val items = SpotifyWebApi.search(query, types = "track", limit = 5).tracks?.items.orEmpty()
            val exact = items.firstOrNull { it.id == trackId }
            val seedTrack = exact ?: items.firstOrNull()
            seedTrack?.artists?.firstOrNull()?.id
        }
        ?: run {
            Log.w("Autoplay", "spotifySeedFor: no lead artist for ${song.videoId} '${song.title}'")
            return@runCatching emptyList()
        }

    Log.i("Autoplay", "spotifySeedFor: seed=${song.videoId} leadArtist=$leadArtistId")

    // Related artists, then their top tracks — up to MAX_QUEUED_AUTOPLAY unique
    // tracks. Keep the fan out small: 5 related artists × 2 top tracks each.
    coroutineScope {
        val related = SpotifyWebApi.relatedArtists(leadArtistId)
            .filter { it.id.isNotBlank() }
            .take(5)
        Log.i("Autoplay", "spotifySeedFor: related=${related.size} for $leadArtistId")
        if (related.isEmpty()) return@coroutineScope emptyList()
        val pages = related.map { artist ->
            async {
                runCatching { SpotifyWebApi.artistTopTracks(artist.id).take(2) }
                    .onFailure { Log.w("Autoplay", "spotifySeedFor: topTracks failed for ${artist.id}", it) }
                    .getOrDefault(emptyList())
            }
        }.awaitAll().flatten()
        pages
            .distinctBy { it.id }
            .filter { it.id != trackId }
            .take(MAX_QUEUED_AUTOPLAY)
            .mapNotNull { track ->
                if (track.id.isBlank()) null else SpotifyUiAdapter.songOf(track)
            }
            .also { Log.i("Autoplay", "spotifySeedFor: produced ${it.size} tracks for ${song.videoId}") }
    }
}

/**
 * Loads, de-duplicates and resolves one AutoPlay batch. The playback service is
 * the only caller for the AutoPlay toggle; the player UI's explicit radio start
 * uses this same helper for its initial station batch.
 */
suspend fun loadAutoplayTracks(
    existing: List<Song>,
    seedSong: Song,
    limit: Int = MAX_QUEUED_AUTOPLAY,
): Result<List<Song>> {
    // Spotify rows are played by Spotify: seed from Spotify's own related
    // artists instead of YouTube radio. YouTube's `youtubeSeedFor` returns null
    // for them and would leave AutoPlay empty.
    if (seedSong.videoId.startsWith(SPOTIFY_TRACK_PREFIX)) {
        return spotifySeedFor(seedSong).map { songs ->
            songs.map {
                it.copy(
                    radioName = seedSong.radioName,
                    playbackSource = seedSong.playbackSource,
                    playbackSourceType = seedSong.playbackSourceType,
                    playbackSourceId = seedSong.playbackSourceId,
                ).asQueueEntry(QueueTier.AUTOPLAY)
            }
        }
    }
    val seed = youtubeSeedFor(seedSong) ?: return Result.success(emptyList())
    // A music video plays on with music videos, as YouTube Music does — unless
    // they would only be converted again, when the station's songs are the answer.
    val videos = seedSong.isVideo && seed == seedSong.videoId && !MusicOnlyPlayback.isActive()
    val related = YtMusicRepository.radio(seed, preferVideo = videos).getOrElse { return Result.failure(it) }
    val extra = QueueBuilder.extend(existing, related, limit, preferVideos = videos)
    if (extra.isEmpty()) return Result.success(emptyList())

    return Result.success(extra.map {
        it.copy(
            radioName = seedSong.radioName,
            playbackSource = seedSong.playbackSource,
            playbackSourceType = seedSong.playbackSourceType,
            playbackSourceId = seedSong.playbackSourceId,
        ).asQueueEntry(QueueTier.AUTOPLAY)
    })
}
