package com.music.bitchord.data.spotify

import com.music.bitchord.R
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SPOTIFY_ALBUM_PREFIX
import com.music.bitchord.data.model.SPOTIFY_ARTIST_PREFIX
import com.music.bitchord.data.model.SPOTIFY_TRACK_PREFIX
import com.music.bitchord.data.spotify.SPOTIFY_CATEGORY_PREFIX
import com.music.bitchord.data.spotify.SPOTIFY_PAGE_PREFIX
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.HomeFeed
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.KeyedMix
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.LibraryState
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.SubscriptionState
import com.music.bitchord.data.model.UserPlaylist
import android.content.Context

/**
 * Maps official Spotify Web API answers onto the models BitChord's existing
 * screens already draw.
 *
 * Nothing here invents a second catalogue or a second account: every byte
 * comes from [SpotifyWebApi], which always uses the one encrypted PKCE
 * session. The adapter deliberately returns the repository's existing page
 * types so Home, Search and Library keep their layouts, animations and
 * interactions.
 */
object SpotifyUiAdapter {

    const val ALBUM_PREFIX = SPOTIFY_ALBUM_PREFIX
    const val ARTIST_PREFIX = SPOTIFY_ARTIST_PREFIX

    fun isSpotifyBrowse(id: String): Boolean =
        id.startsWith(ALBUM_PREFIX) || id.startsWith(ARTIST_PREFIX) || id.startsWith(SPOTIFY_PAGE_PREFIX)

    fun albumIdOf(id: String): String = id.removePrefix(ALBUM_PREFIX)

    fun artistIdOf(id: String): String = id.removePrefix(ARTIST_PREFIX)

    suspend fun home(): Result<HomeFeed> = runCatching {
        coroutineScope {
            val shelves = mutableListOf<HomeShelf>()

            // All home shelves are independent — fetch them in parallel so the
            // home screen is populated as fast as possible instead of waiting
            // for each Spotify round trip in turn.
            val newReleases = async { SpotifyWebApi.newReleases(20).items.map { it.asShelfItem() } }
            val topArtists = async { SpotifyWebApi.topArtists(20).items.map { it.asShelfItem() } }
            val topTracks = async { SpotifyWebApi.topTracks(20).items.map { it.asShelfItem() } }
            val categories = async { SpotifyWebApi.allCategories() }
            val featuredPlaylists = async { SpotifyWebApi.featuredPlaylists(20).items.map { it.asShelfItem() } }

            newReleases.await().takeIf { it.isNotEmpty() }
                ?.let { shelves += HomeShelf("New releases", it, subtitle = "Spotify") }
            topArtists.await().takeIf { it.isNotEmpty() }
                ?.let { shelves += HomeShelf("Your favourite artists", it, subtitle = "Spotify") }
            topTracks.await().takeIf { it.isNotEmpty() }
                ?.let { shelves += HomeShelf("On repeat", it, subtitle = "Spotify", layout = ShelfLayout.LIST) }
            categories.await().takeIf { it.isNotEmpty() }
                ?.map { cat ->
                    ShelfItem(
                        title = cat.name,
                        subtitle = "",
                        thumbnailUrl = cat.icons.largestUrl(),
                        videoId = null,
                        browseId = SPOTIFY_CATEGORY_PREFIX + cat.id,
                    )
                }
                ?.takeIf { it.isNotEmpty() }
                ?.let { shelves += HomeShelf("Browse", it, subtitle = "Spotify") }
            featuredPlaylists.await().takeIf { it.isNotEmpty() }
                ?.let { shelves += HomeShelf("Featured", it, subtitle = "Spotify") }

            HomeFeed(shelves, null)
        }
    }

    suspend fun homeRecentlyPlayed(): Result<HomeShelf?> = runCatching {
        SpotifyWebApi.recentlyPlayed(50).items
            .mapNotNull { history -> history.track.takeIf { it.id.isNotBlank() }?.asShelfItem() }
            .takeIf { it.isNotEmpty() }
            // The same title the YouTube feed used, so Home's Recents setting
            // still hides this shelf and its list layout is picked up there.
            ?.let { HomeShelf(YtMusicRepository.RECENT_TITLE, it, subtitle = "Spotify", layout = ShelfLayout.LIST) }
    }

    suspend fun library(context: Context): Result<LibraryPage> = runCatching {
        val liked = SpotifyWebApi.allSavedTracks { page ->
            LikeState.seedLiked(page.map { it.spotifySongId() }.toSet())
        }
        val playlists = SpotifyWebApi.allPlaylists()
        val shelves = mutableListOf<HomeShelf>()
        val likedItem = ShelfItem(
            title = "Liked Songs",
            subtitle = "Spotify",
            thumbnailUrl = "https://misc.scdn.co/liked-songs/liked-songs-640.png",
            videoId = null,
            browseId = SPOTIFY_PAGE_PREFIX + "liked",
        )
        val playlistItems = listOf(likedItem) + playlists.map { it.asShelfItem() }
        if (playlistItems.isNotEmpty()) {
            shelves += HomeShelf(
                context.getString(R.string.playlists),
                playlistItems,
                subtitle = "Spotify",
            )
        }
        LibraryPage(
            likedSongs = liked.map { it.asSong(context) },
            librarySongs = emptyList(),
            shelves = shelves,
            likedContinuation = null,
        )
    }

    /** Playlists for the picker; [UserPlaylist.browseId] keeps the Spotify URI. */
    suspend fun userPlaylists(): Result<List<UserPlaylist>> = runCatching {
        SpotifyWebApi.allPlaylists().map { playlist ->
            UserPlaylist(
                playlistId = playlist.id,
                title = playlist.name,
                subtitle = playlist.ownerDisplayName.orEmpty(),
                thumbnailUrl = playlist.images.largestUrl(),
                browseOverride = SPOTIFY_PAGE_PREFIX + playlist.id,
            )
        }
    }

    /**
     * Radio's "Mixed for you" page, rebuilt from the account's own Spotify
     * playlists. Spotify has no Web API for its personalised Daily Mixes, so
     * the page shows the collections the account can actually open: Liked
     * Songs as the one everyone gets, then every playlist they follow or own.
     */
    suspend fun mixes(): Result<List<KeyedMix>> = runCatching {
        val liked = KeyedMix(
            item = ShelfItem(
                title = "Liked Songs",
                subtitle = "Spotify",
                thumbnailUrl = "https://misc.scdn.co/liked-songs/liked-songs-640.png",
                videoId = null,
                browseId = SPOTIFY_PAGE_PREFIX + "liked",
            ),
            englishTitle = "Liked Music",
        )
        val playlists = SpotifyWebApi.allPlaylists()
            .filter { it.id.isNotBlank() }
            .map { playlist -> KeyedMix(playlist.asShelfItem(), playlist.name) }

        // Stations for you: one radio station per top artist, as Square's
        // Radio screen does. Each artist becomes a mix whose browse id points
        // at the artist's page.
        val topArtists = SpotifyWebApi.topArtists(30).items
            .map { artist ->
                KeyedMix(
                    item = ShelfItem(
                        title = "Radio of ${artist.name}",
                        subtitle = artist.name,
                        thumbnailUrl = artist.images.largestUrl(),
                        videoId = null,
                        browseId = ARTIST_PREFIX + artist.id,
                    ),
                    englishTitle = "Radio of ${artist.name}",
                )
            }

        (listOf(liked) + playlists + topArtists)
            .distinctBy { it.item.browseId ?: it.item.title }
    }

    suspend fun search(query: String, filter: SearchFilter): Result<YtMusicRepository.SearchPage> = runCatching {
        val types = when (filter) {
            SearchFilter.ALL -> "track,album,artist,playlist"
            SearchFilter.SONGS -> "track"
            SearchFilter.ALBUMS -> "album"
            SearchFilter.ARTISTS -> "artist"
            SearchFilter.PLAYLISTS -> "playlist"
            SearchFilter.VIDEOS -> return@runCatching emptySearchPage()
            SearchFilter.LIBRARY -> return@runCatching librarySearchPage(query)
        }
        val result = SpotifyWebApi.search(query, types = types, limit = 40)
        val rows = mutableListOf<SearchResult>()
        result.tracks?.items?.forEachIndexed { index, track ->
            if (track.id.isBlank()) return@forEachIndexed
            val song = track.asSongStub()
            rows += if (filter == SearchFilter.ALL && index == 0) {
                SearchResult.TopTrack(song)
            } else {
                SearchResult.Track(song)
            }
        }
        result.albums?.items?.forEach { album ->
            rows += SearchResult.Browse(
                BrowseItem(
                    browseId = ALBUM_PREFIX + album.id,
                    title = album.name,
                    subtitle = album.artists.joinToString(", ") { it.name },
                    thumbnailUrl = album.images.largestUrl(),
                    type = BrowseType.ALBUM,
                ),
            )
        }
        result.artists?.items?.forEach { artist ->
            rows += SearchResult.Browse(
                BrowseItem(
                    browseId = ARTIST_PREFIX + artist.id,
                    title = artist.name,
                    subtitle = "Artist",
                    thumbnailUrl = artist.images.largestUrl(),
                    type = BrowseType.ARTIST,
                ),
            )
        }
        result.playlists?.items?.forEach { playlist ->
            rows += SearchResult.Browse(
                BrowseItem(
                    browseId = SPOTIFY_PAGE_PREFIX + playlist.id,
                    title = playlist.name,
                    subtitle = playlist.ownerDisplayName.orEmpty(),
                    thumbnailUrl = playlist.images.largestUrl(),
                    type = BrowseType.PLAYLIST,
                ),
            )
        }
        YtMusicRepository.SearchPage(rows.distinctBy { it.identityKey() }, null)
    }

    /** Spotify has no music videos; keep the filter honest instead of showing tracks. */
    private fun emptySearchPage() = YtMusicRepository.SearchPage(emptyList(), null)

    /** The Library search filter is answered on-device from the synced library. */
    private suspend fun librarySearchPage(query: String): YtMusicRepository.SearchPage {
        val tracks = SpotifyWebApi.allSavedTracks()
            .filter { it.name.contains(query, true) || it.artists.any { artist -> artist.name.contains(query, true) } }
            .map { SearchResult.Track(it.asSongStub()) as SearchResult }
        val playlists = SpotifyWebApi.allPlaylists()
            .filter { it.name.contains(query, true) }
            .map { playlist ->
                SearchResult.Browse(
                    BrowseItem(
                        browseId = SPOTIFY_PAGE_PREFIX + playlist.id,
                        title = playlist.name,
                        subtitle = playlist.ownerDisplayName.orEmpty(),
                        thumbnailUrl = playlist.images.largestUrl(),
                        type = BrowseType.PLAYLIST,
                    ),
                ) as SearchResult
            }
        return YtMusicRepository.SearchPage(tracks + playlists, null)
    }

    /** The account's own listening history, in BitChord's song model. */
    suspend fun history(limit: Int = 40): Result<List<Song>> = runCatching {
        SpotifyWebApi.recentlyPlayed(limit).items
            .mapNotNull { it.track.takeIf { track -> track.id.isNotBlank() } }
            .map { it.asSongStub() }
    }

    data class CatalogueDetail(
        val title: String,
        val subtitle: String,
        val thumbnailUrl: String?,
        val songs: List<Song>,
        val type: BrowseType,
        val sections: List<HomeShelf> = emptyList(),
        val description: String? = null,
        val monthlyListenerCount: String? = null,
        val library: LibraryState? = null,
        val subscription: SubscriptionState? = null,
    )

    suspend fun catalogueDetail(browseId: String, context: Context): Result<CatalogueDetail> = runCatching {
        when {
            browseId.startsWith(ALBUM_PREFIX) -> {
                val id = albumIdOf(browseId)
                val album = SpotifyWebApi.album(id)
                val tracks = SpotifyWebApi.albumTracks(id, limit = 50).items
                CatalogueDetail(
                    title = album.name,
                    subtitle = album.artists.joinToString(", ") { it.name },
                    thumbnailUrl = album.images.largestUrl(),
                    songs = tracks.filter { it.id.isNotBlank() }.map { it.asSong(context, album) },
                    type = BrowseType.ALBUM,
                    description = album.releaseDate,
                    library = LibraryState(
                        playlistId = ALBUM_PREFIX + id,
                        saved = SpotifyWebApi.savedAlbumsContains(listOf(id)).firstOrNull() == true,
                    ),
                )
            }
            browseId.startsWith(ARTIST_PREFIX) -> {
                val id = artistIdOf(browseId)
                val artist = SpotifyWebApi.artist(id)
                val top = SpotifyWebApi.artistTopTracks(id)
                val albums = SpotifyWebApi.artistAlbums(id, limit = 50).items
                val sections = mutableListOf<HomeShelf>()
                if (albums.isNotEmpty()) {
                    sections += HomeShelf(
                        context.getString(R.string.albums),
                        albums.map { it.asShelfItem() },
                        subtitle = "Spotify",
                    )
                }
                val related = SpotifyWebApi.relatedArtists(id)
                if (related.isNotEmpty()) {
                    sections += HomeShelf(
                        "Fans also like",
                        related.map { it.asShelfItem() },
                        subtitle = "Spotify",
                    )
                }
                CatalogueDetail(
                    title = artist.name,
                    subtitle = "Artist",
                    thumbnailUrl = artist.images.largestUrl(),
                    songs = top.filter { it.id.isNotBlank() }.map { it.asSong(context) },
                    type = BrowseType.ARTIST,
                    sections = sections,
                    monthlyListenerCount = artist.popularity.takeIf { it > 0 }?.let { "$it popularity" },
                    subscription = SubscriptionState(
                        channelId = ARTIST_PREFIX + id,
                        subscribed = SpotifyWebApi.followedArtistsContains(listOf(id)).firstOrNull() == true,
                    ),
                )
            }
            else -> error("Not a Spotify album or artist id")
        }
    }

    private fun SearchResult.identityKey(): String = when (this) {
        is SearchResult.TopTrack -> "v:${song.videoId}"
        is SearchResult.Track -> "v:${song.videoId}"
        is SearchResult.Browse -> "b:${item.browseId}"
    }

    private fun SpotifyTrackFull.spotifySongId(): String = SPOTIFY_TRACK_PREFIX + id

    /**
     * A Spotify track in BitChord's song model, for callers that build queues
     * outside this adapter (Top Picks, radio stations).
     */
    fun songOf(track: SpotifyTrackFull): Song = track.asSongStub()

    private fun SpotifyTrackFull.asSongStub(): Song = Song(
        videoId = spotifySongId(),
        title = name,
        artist = artists.joinToString(", ") { it.name },
        thumbnailUrl = album?.images.largestUrl(),
        durationText = durationText(),
        albumId = album?.id?.takeIf { it.isNotBlank() }?.let { ALBUM_PREFIX + it },
        albumName = album?.name,
        artistId = artists.firstOrNull()?.id?.takeIf { it.isNotBlank() }?.let { ARTIST_PREFIX + it },
        artists = artists.map { ArtistRef(name = it.name, browseId = it.id.takeIf { id -> id.isNotBlank() }?.let { id -> ARTIST_PREFIX + id }) },
    )

    private fun SpotifyTrackFull.asSong(context: Context, fallbackAlbum: SpotifyAlbum? = null): Song {
        val art = album?.images.largestUrl() ?: fallbackAlbum?.images.largestUrl()
        return Song(
            videoId = spotifySongId(),
            title = name,
            artist = artists.joinToString(", ") { it.name.ifBlank { context.getString(R.string.unknown_artist) } },
            thumbnailUrl = art,
            durationText = durationText(),
            albumId = (album?.id ?: fallbackAlbum?.id)?.takeIf { it.isNotBlank() }?.let { ALBUM_PREFIX + it },
            albumName = album?.name ?: fallbackAlbum?.name,
            artistId = artists.firstOrNull()?.id?.takeIf { it.isNotBlank() }?.let { ARTIST_PREFIX + it },
            artists = artists.map { ArtistRef(name = it.name, browseId = it.id.takeIf { id -> id.isNotBlank() }?.let { id -> ARTIST_PREFIX + id }) },
        )
    }

    suspend fun moodAndGenres(): Result<List<MoodGenreSection>> = runCatching {
        val categories = SpotifyWebApi.allCategories()
        if (categories.isEmpty()) return@runCatching emptyList()
        listOf(
            MoodGenreSection(
                title = "Browse",
                items = categories.map { cat ->
                    MoodGenre(
                        title = cat.name,
                        browseId = SPOTIFY_CATEGORY_PREFIX + cat.id,
                        params = null,
                        thumbnailUrl = cat.icons.largestUrl(),
                    )
                },
            )
        )
    }

    suspend fun categoryShelves(categoryId: String): Result<List<HomeShelf>> = runCatching {
        val page = SpotifyWebApi.categoryPlaylists(categoryId, 50)
        val items = page.items.map { it.asShelfItem() }
        if (items.isEmpty()) emptyList()
        else listOf(HomeShelf("Playlists", items, subtitle = "Spotify"))
    }

    private fun SpotifyTrackFull.durationText(): String? = durationMs.takeIf { it > 0 }?.let { ms ->
        "%d:%02d".format(ms / 60_000, ms / 1_000 % 60)
    }

    private fun SpotifyTrackFull.asShelfItem(): ShelfItem = ShelfItem(
        title = name,
        subtitle = artists.joinToString(", ") { it.name },
        thumbnailUrl = album?.images.largestUrl(),
        videoId = spotifySongId(),
        browseId = album?.id?.takeIf { it.isNotBlank() }?.let { ALBUM_PREFIX + it },
    )

    private fun SpotifyAlbum.asShelfItem(): ShelfItem = ShelfItem(
        title = name,
        subtitle = artists.joinToString(", ") { it.name },
        thumbnailUrl = images.largestUrl(),
        videoId = null,
        browseId = ALBUM_PREFIX + id,
    )

    private fun SpotifyArtist.asShelfItem(): ShelfItem = ShelfItem(
        title = name,
        subtitle = "Artist",
        thumbnailUrl = images.largestUrl(),
        videoId = null,
        browseId = ARTIST_PREFIX + id,
    )

    private fun SpotifyPlaylistFull.asShelfItem(): ShelfItem = ShelfItem(
        title = name,
        subtitle = ownerDisplayName.orEmpty(),
        thumbnailUrl = images.largestUrl(),
        videoId = null,
        browseId = SPOTIFY_PAGE_PREFIX + id,
    )

    private fun List<SpotifyImage>?.largestUrl(): String? =
        this?.maxByOrNull { (it.width ?: 0) * (it.height ?: 0) }?.url?.takeIf { it.isNotBlank() }
}
