package com.music.bitchord.data.spotify

import com.music.bitchord.data.TopPicks
import com.music.bitchord.data.model.SPOTIFY_ALBUM_PREFIX
import com.music.bitchord.data.model.SPOTIFY_ARTIST_PREFIX
import com.music.bitchord.data.model.SPOTIFY_TRACK_PREFIX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.TopPick
import com.music.bitchord.data.model.TopPickKind
import com.music.bitchord.data.model.TopPickMood
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale
import kotlin.random.Random

/**
 * Builds Home's "Top Picks for You" row from the official Spotify Web API and
 * resolves the queue behind a card.
 *
 * Every card is backed by Spotify's own catalogue: the listener's top artists,
 * their newest releases, related artists, the account's top tracks and
 * history, and Spotify's mood/playlist search. No YouTube endpoint is touched,
 * and playback still goes through [SpotifyPlayer] / Soloist because every
 * [Song] carries a `spotify:track:` id.
 */
object SpotifyTopPicks {

    private const val ARTISTS = 3
    private const val ARTIST_POOL = 10
    private const val MIN_FILTERED_QUEUE = 12
    private const val QUEUE_SIZE = 60
    private const val MOOD_PLAYLISTS = 3

    suspend fun build(
        local: TopPicks.LocalTaste,
        now: LocalDateTime = LocalDateTime.now(),
    ): List<TopPick> = coroutineScope {
        val artists = topArtists(local)
        val picked = weightedSample(artists.take(ARTIST_POOL), ARTISTS)

        val albumPages = picked.map { artist ->
            async {
                runCatching { SpotifyWebApi.artistAlbums(artist.id, limit = 12).items }
                    .getOrDefault(emptyList())
            }
        }.awaitAll()
        val albumsByArtist = picked.zip(albumPages).toMap()

        val related = runCatching {
            picked.firstOrNull()?.id?.let { SpotifyWebApi.relatedArtists(it) }.orEmpty()
        }.getOrDefault(emptyList())

        val recentIds = runCatching {
            SpotifyWebApi.recentlyPlayed(50).items.mapNotNull { history ->
                history.track.id.takeIf { it.isNotBlank() }?.let { SPOTIFY_TRACK_PREFIX + it }
            }
        }.getOrDefault(emptyList())

        val lead = latestRelease(picked, albumsByArtist)
        val rest = buildList {
            add(personalStation())
            add(moodPick(now, local))
            picked.getOrNull(0)?.let { andSimilar(it, related) }?.let(::add)
            picked.getOrNull(1)?.let { featured(it) }?.let(::add)
            newReleaseMix(picked, albumsByArtist)?.let(::add)
            picked.getOrNull(2)?.let { andSimilar(it, related) }?.let(::add)
            add(discoveryStation(recentIds))
        }.shuffled()

        (listOfNotNull(lead) + rest).distinctBy { it.kind to it.title }
    }

    /** The queue a card starts. Never called for [TopPickKind.LATEST_RELEASE], which opens an album page. */
    suspend fun queue(pick: TopPick): Result<List<Song>> = runCatching {
        when (pick.kind) {
            TopPickKind.LATEST_RELEASE -> emptyList()
            TopPickKind.PERSONAL_STATION -> personalQueue()
            TopPickKind.MOOD -> moodQueue(pick)
            TopPickKind.ARTIST_AND_SIMILAR -> artistQueue(pick, includeRelated = true)
            TopPickKind.FEATURED_ARTIST -> artistQueue(pick, includeRelated = false)
            TopPickKind.NEW_RELEASE_MIX -> newReleaseQueue(pick)
            TopPickKind.DISCOVERY_STATION -> discoveryQueue(pick)
        }.distinctBy { it.videoId }
    }

    /** A mood tile from Explore or Home's Find Your Mood grid. */
    fun moodStation(mood: TopPickMood, hints: List<String> = TopPicks.regionHints()): TopPick =
        TopPick(kind = TopPickKind.MOOD, mood = mood, hints = hints, spotify = true)

    // ---- Cards --------------------------------------------------------------

    private suspend fun topArtists(local: TopPicks.LocalTaste): List<SpotifyArtist> {
        val remote = runCatching { SpotifyWebApi.topArtists(ARTIST_POOL).items }
            .getOrDefault(emptyList())
            .filter { it.id.isNotBlank() }
        if (remote.isNotEmpty()) return remote
        // Signed out or Spotify has not ranked this account yet: keep the
        // local Replay chart's artists, which still have Spotify ids.
        return local.artists.mapNotNull { ref ->
            val id = ref.browseId
                ?.removePrefix(SPOTIFY_ARTIST_PREFIX)
                ?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            SpotifyArtist(id = id, name = ref.name)
        }
    }

    private fun latestRelease(
        artists: List<SpotifyArtist>,
        albumsByArtist: Map<SpotifyArtist, List<SpotifyAlbum>>,
    ): TopPick? {
        data class Candidate(
            val rank: Int,
            val artist: SpotifyArtist,
            val album: SpotifyAlbum,
            val date: LocalDate,
        )

        val candidates = artists.flatMapIndexed { rank, artist ->
            albumsByArtist[artist].orEmpty().mapNotNull { album ->
                val id = album.id.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Candidate(rank, artist, album, releaseDate(album) ?: LocalDate.MIN)
            }
        }
        val best = candidates.maxWithOrNull(
            compareBy<Candidate> { it.date }.thenBy { -it.rank },
        ) ?: return null
        return TopPick(
            kind = TopPickKind.LATEST_RELEASE,
            title = best.album.name,
            subtitle = best.album.artists.joinToString(", ") { it.name }
                .ifBlank { best.artist.name },
            artistName = best.artist.name,
            images = listOfNotNull(best.album.images.largestUrl()),
            browseId = SPOTIFY_ALBUM_PREFIX + best.album.id,
            spotify = true,
        )
    }

    private fun personalStation(): TopPick =
        TopPick(kind = TopPickKind.PERSONAL_STATION, spotify = true)

    private fun moodPick(now: LocalDateTime, local: TopPicks.LocalTaste): TopPick =
        TopPick(
            kind = TopPickKind.MOOD,
            mood = TopPicks.moodFor(now),
            hints = (local.genres.map { it.lowercase(Locale.ROOT) } + TopPicks.regionHints()).distinct(),
            spotify = true,
        )

    private fun andSimilar(artist: SpotifyArtist, related: List<SpotifyArtist>): TopPick? {
        val face = artist.images.largestUrl() ?: return null
        val relatedFaces = related
            .filter { it.id != artist.id }
            .mapNotNull { it.images.largestUrl() }
            .filter { it != face }
            .distinct()
            .take(2)
        return TopPick(
            kind = TopPickKind.ARTIST_AND_SIMILAR,
            title = artist.name,
            artistName = artist.name,
            artistBrowseId = SPOTIFY_ARTIST_PREFIX + artist.id,
            images = listOf(face) + relatedFaces,
            spotify = true,
        )
    }

    private fun featured(artist: SpotifyArtist): TopPick? {
        val face = artist.images.largestUrl() ?: return null
        return TopPick(
            kind = TopPickKind.FEATURED_ARTIST,
            title = artist.name,
            subtitle = artist.popularity.takeIf { it > 0 }?.let { "$it popularity" }.orEmpty(),
            artistName = artist.name,
            artistBrowseId = SPOTIFY_ARTIST_PREFIX + artist.id,
            images = listOf(face),
            spotify = true,
        )
    }

    private fun newReleaseMix(
        artists: List<SpotifyArtist>,
        albumsByArtist: Map<SpotifyArtist, List<SpotifyAlbum>>,
    ): TopPick? {
        val rows = artists
            .flatMap { albumsByArtist[it].orEmpty() }
            .filter { it.id.isNotBlank() }
            .distinctBy { it.id }
            .sortedByDescending { releaseDate(it) ?: LocalDate.MIN }
            .take(8)
        if (rows.size < 2) return null
        return TopPick(
            kind = TopPickKind.NEW_RELEASE_MIX,
            title = "New Release Mix",
            subtitle = rows.flatMap { it.artists }.map { it.name }.distinct().take(3).joinToString(", "),
            images = listOfNotNull(rows.firstOrNull()?.images?.largestUrl()),
            albumIds = rows.map { it.id },
            spotify = true,
        )
    }

    private fun discoveryStation(recentIds: List<String>): TopPick =
        TopPick(
            kind = TopPickKind.DISCOVERY_STATION,
            exclude = recentIds.take(200),
            spotify = true,
        )

    // ---- Queues -------------------------------------------------------------

    private suspend fun personalQueue(): List<Song> = coroutineScope {
        val top = async {
            runCatching { SpotifyWebApi.topTracks(50).items }.getOrDefault(emptyList())
        }
        val saved = async {
            runCatching { SpotifyWebApi.savedTracks(limit = 50) }.getOrDefault(emptyList())
        }
        val recent = async {
            runCatching {
                SpotifyWebApi.recentlyPlayed(50).items.mapNotNull { it.track }
            }.getOrDefault(emptyList())
        }
        (top.await() + saved.await() + recent.await())
            .songs()
            .distinctBy { it.videoId }
            .shuffled()
            .take(QUEUE_SIZE)
    }

    private suspend fun artistQueue(pick: TopPick, includeRelated: Boolean): List<Song> = coroutineScope {
        val id = pick.artistBrowseId
            ?.removePrefix(SPOTIFY_ARTIST_PREFIX)
            ?.takeIf { it.isNotBlank() }
            ?: return@coroutineScope emptyList()
        val top = async {
            runCatching { SpotifyWebApi.artistTopTracks(id) }.getOrDefault(emptyList())
        }
        val relatedTracks = if (!includeRelated) {
            emptyList()
        } else {
            val related = runCatching { SpotifyWebApi.relatedArtists(id) }
                .getOrDefault(emptyList())
                .filter { it.id != id }
                .take(2)
            related.map { artist ->
                async {
                    runCatching { SpotifyWebApi.artistTopTracks(artist.id) }.getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }
        (top.await() + relatedTracks).songs()
            .distinctBy { it.videoId }
            .shuffled()
            .take(QUEUE_SIZE)
    }

    private suspend fun newReleaseQueue(pick: TopPick): List<Song> = coroutineScope {
        val ids = pick.albumIds
            .ifEmpty {
                runCatching { SpotifyWebApi.newReleases(20).items.map { it.id } }
                    .getOrDefault(emptyList())
            }
            .filter { it.isNotBlank() }
            .distinct()
            .take(6)
        val pages = ids.map { id ->
            async {
                runCatching { SpotifyWebApi.albumTracks(id, limit = 50).items }
                    .getOrDefault(emptyList())
            }
        }.awaitAll()
        pages.flatten()
            .ifEmpty {
                runCatching { SpotifyWebApi.topTracks(50).items }.getOrDefault(emptyList())
            }
            .songs()
            .distinctBy { it.videoId }
            .shuffled()
            .take(QUEUE_SIZE)
    }

    private suspend fun discoveryQueue(pick: TopPick): List<Song> = coroutineScope {
        val seeds = runCatching { SpotifyWebApi.topArtists(10).items }
            .getOrDefault(emptyList())
            .filter { it.id.isNotBlank() }
        val related = seeds.take(3).map { artist ->
            async {
                runCatching { SpotifyWebApi.relatedArtists(artist.id) }
                    .getOrDefault(emptyList())
                    .filter { it.id != artist.id }
                    .take(2)
            }
        }.awaitAll().flatten().distinctBy { it.id }.take(6)

        val tracks = related.map { artist ->
            async {
                runCatching { SpotifyWebApi.artistTopTracks(artist.id) }.getOrDefault(emptyList())
            }
        }.awaitAll().flatten()

        var songs = tracks.songs()
            .filterNot { it.videoId in pick.exclude }
            .distinctBy { it.videoId }
            .shuffled()
        if (songs.size < MIN_FILTERED_QUEUE) {
            val top = runCatching { SpotifyWebApi.topTracks(50).items }
                .getOrDefault(emptyList())
                .songs()
            songs = (songs + top)
                .filterNot { it.videoId in pick.exclude }
                .distinctBy { it.videoId }
                .shuffled()
        }
        songs.take(QUEUE_SIZE)
    }

    private suspend fun moodQueue(pick: TopPick): List<Song> = coroutineScope {
        val mood = pick.mood ?: TopPickMood.FEEL_GOOD
        val found = runCatching {
            SpotifyWebApi.search(moodQuery(mood), types = "playlist", limit = 10)
                .playlists?.items.orEmpty()
        }.getOrDefault(emptyList())
            .filter { it.id.isNotBlank() }
        val playlists = found.ifEmpty {
            runCatching { SpotifyWebApi.categoryPlaylists(moodCategory(mood), limit = 10).items }
                .getOrDefault(emptyList())
        }.take(6).shuffled().take(MOOD_PLAYLISTS)

        val tracks = playlists.map { playlist ->
            async {
                runCatching {
                    SpotifyWebApi.playlistItems(playlist.id, limit = 100).items.mapNotNull { it.track }
                }.getOrDefault(emptyList())
            }
        }.awaitAll().flatten()

        val songs = tracks.songs().distinctBy { it.videoId }.shuffled()
        if (songs.size >= MIN_FILTERED_QUEUE) {
            return@coroutineScope songs.take(QUEUE_SIZE)
        }
        val fallback = runCatching { SpotifyWebApi.topTracks(50).items }
            .getOrDefault(emptyList())
            .songs()
        (songs + fallback).distinctBy { it.videoId }.shuffled().take(QUEUE_SIZE)
    }

    // ---- Helpers ------------------------------------------------------------

    private fun moodQuery(mood: TopPickMood): String = (when (mood) {
        TopPickMood.ENERGY -> "energy"
        TopPickMood.RELAX -> "relax"
        TopPickMood.FEELING_BLUE -> "sad"
        TopPickMood.FEEL_GOOD -> "feel good"
        TopPickMood.FOCUS -> "focus"
        TopPickMood.HEARTBREAK -> "heartbreak"
        TopPickMood.LOVE -> "love"
        TopPickMood.AFTER_HOURS -> "after hours"
        TopPickMood.ALONE_TIME -> "alone"
        TopPickMood.CHILL -> "chill"
        TopPickMood.COMMUTING -> "commute"
        TopPickMood.EATING_COOKING -> "dinner"
        TopPickMood.EVENING -> "evening"
        TopPickMood.FITNESS -> "workout"
        TopPickMood.GAMING -> "gaming"
        TopPickMood.HOME -> "chill"
        TopPickMood.MORNING -> "morning"
        TopPickMood.MOTIVATION -> "motivation"
        TopPickMood.OUTDOORS -> "outdoor"
        TopPickMood.PARTY -> "party"
        TopPickMood.SLEEP -> "sleep"
        TopPickMood.SOCIAL -> "party"
        TopPickMood.SPORTS -> "sports"
        TopPickMood.SUMMERTIME -> "summer"
        TopPickMood.HOLIDAY -> "holiday"
        TopPickMood.WEEKEND -> "weekend"
        TopPickMood.WELLBEING -> "wellness"
        TopPickMood.WORK -> "focus"
    }) + " playlist"

    private fun moodCategory(mood: TopPickMood): String = when (mood) {
        TopPickMood.ENERGY, TopPickMood.MOTIVATION, TopPickMood.FITNESS,
        TopPickMood.OUTDOORS, TopPickMood.SPORTS -> "workout"
        TopPickMood.RELAX, TopPickMood.CHILL, TopPickMood.EVENING,
        TopPickMood.ALONE_TIME, TopPickMood.HOME -> "chill"
        TopPickMood.FOCUS, TopPickMood.WORK -> "focus"
        TopPickMood.LOVE -> "romance"
        TopPickMood.PARTY, TopPickMood.SOCIAL, TopPickMood.WEEKEND,
        TopPickMood.AFTER_HOURS -> "party"
        TopPickMood.SLEEP -> "sleep"
        TopPickMood.WELLBEING -> "wellness"
        TopPickMood.GAMING -> "gaming"
        else -> "mood"
    }

    private fun <T> weightedSample(ranked: List<T>, count: Int): List<T> {
        val pool = ranked.withIndex().toMutableList()
        val picked = mutableListOf<T>()
        while (picked.size < count && pool.isNotEmpty()) {
            val weights = pool.map { (ranked.size - it.index).toDouble() }
            var roll = Random.nextDouble() * weights.sum()
            val index = weights.indexOfFirst { roll -= it; roll <= 0 }.coerceAtLeast(0)
            picked += pool.removeAt(index).value
        }
        return picked
    }

    private fun releaseDate(album: SpotifyAlbum): LocalDate? =
        album.releaseDate?.takeIf { it.isNotBlank() }?.let { date ->
            runCatching {
                when (date.length) {
                    4 -> LocalDate.parse("$date-01-01")
                    7 -> LocalDate.parse("$date-01")
                    else -> LocalDate.parse(date)
                }
            }.getOrNull()
        }

    private fun List<SpotifyTrackFull>.songs(): List<Song> = mapNotNull { track ->
        if (track.id.isBlank()) null else SpotifyUiAdapter.songOf(track)
    }

    private fun List<SpotifyImage>.largestUrl(): String? =
        maxByOrNull { (it.width ?: 0) * (it.height ?: 0) }?.url?.takeIf { it.isNotBlank() }
}
