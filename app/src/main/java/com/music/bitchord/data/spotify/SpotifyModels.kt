package com.music.bitchord.data.spotify

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Public models returned by [SpotifyWebApi].
 *
 * Everything here comes from the official Spotify Web API at
 * `https://api.spotify.com/v1/...`. No private Spotify endpoint, shared client
 * credential or client secret is involved. The wire-only DTOs at the bottom of
 * this file exist only to flatten nested Web API responses into these models.
 */

/** A Spotify artwork URL, with the dimensions Spotify reports for it. */
@Serializable
data class SpotifyImage(
    val url: String = "",
    val height: Int? = null,
    val width: Int? = null,
)

/** An artist as returned by the Web API. Nested artists often omit [images] and [popularity]. */
@Serializable
data class SpotifyArtist(
    val id: String = "",
    val name: String = "",
    val images: List<SpotifyImage> = emptyList(),
    val popularity: Int = 0,
)

/** An album as returned by the Web API. Nested albums often omit [artists] and [images]. */
@Serializable
data class SpotifyAlbum(
    val id: String = "",
    val name: String = "",
    val artists: List<SpotifyArtist> = emptyList(),
    val images: List<SpotifyImage> = emptyList(),
    /** ISO date, sometimes only a year. */
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("total_tracks") val totalTracks: Int = 0,
)

/** A full track object. */
@Serializable
data class SpotifyTrackFull(
    /** Empty for local tracks, which have no catalogue id. */
    val id: String = "",
    val name: String = "",
    val artists: List<SpotifyArtist> = emptyList(),
    /** Null on simplified track objects (album-track listings, some search rows). */
    val album: SpotifyAlbum? = null,
    @SerialName("duration_ms") val durationMs: Long = 0,
    val uri: String = "",
    val explicit: Boolean = false,
    val popularity: Int = 0,
    /**
     * Spotify's short promotional preview clip, when one exists.
     *
     * This is NOT a stream of the playable track and must never be used for
     * playback. Playback belongs to the Web API player endpoints or a licensed
     * native client; [previewUrl] is metadata only, not an audio source.
     */
    @SerialName("preview_url") val previewUrl: String? = null,
    @SerialName("track_number") val trackNumber: Int = 0,
)

/** The minimal user object Spotify puts in playlist owners and playlist-item authors. */
@Serializable
data class SpotifyUserBrief(
    val id: String = "",
    @SerialName("display_name") val displayName: String? = null,
)

/** A playlist, flattened from the Web API's nested owner/tracks objects. */
data class SpotifyPlaylistFull(
    val id: String = "",
    val name: String = "",
    val description: String? = null,
    val ownerDisplayName: String? = null,
    val images: List<SpotifyImage> = emptyList(),
    val snapshotId: String? = null,
    val tracksTotal: Int = 0,
    val public: Boolean? = null,
)

/** The signed-in account's profile, as returned by `GET /v1/me`. */
@Serializable
data class SpotifyUserProfile(
    val id: String = "",
    @SerialName("display_name") val displayName: String? = null,
    val email: String? = null,
    val country: String? = null,
    val product: String? = null,
    val images: List<SpotifyImage> = emptyList(),
) {
    val avatarUrl: String? get() = images.firstOrNull()?.url?.takeIf { it.isNotBlank() }
}

/** A device Spotify can see. [id] is null when the device cannot be addressed. */
@Serializable
data class SpotifyDevice(
    val id: String? = null,
    val name: String = "",
    val type: String = "",
    @SerialName("is_active") val isActive: Boolean = false,
    @SerialName("is_restricted") val isRestricted: Boolean = false,
    @SerialName("volume_percent") val volumePercent: Int? = null,
)

/** The account's current playback state, or null when nothing is playing. */
data class SpotifyPlaybackState(
    val isPlaying: Boolean = false,
    val device: SpotifyDevice? = null,
    val currentlyPlaying: SpotifyTrackFull? = null,
    val progressMs: Long = 0,
    val durationMs: Long = 0,
    val shuffleState: Boolean = false,
    val repeatState: String = "off",
    val contextUri: String? = null,
)

/**
 * One entry of `/v1/playlists/{id}/items` (the endpoint renamed from `/tracks`).
 *
 * Since that migration the track lives in `item`; the old `track` field is a
 * boolean and is deliberately not read here.
 */
data class SpotifyPlaylistItem(
    /** ISO-8601, absent on very old playlist entries. */
    val addedAt: String? = null,
    val addedBy: SpotifyUserBrief? = null,
    /** Null for episodes and for tracks removed from the catalogue. */
    val track: SpotifyTrackFull? = null,
    val isLocal: Boolean = false,
    val isPlayable: Boolean? = null,
) {
    val addedByDisplayName: String? get() = addedBy?.displayName
}

/** One entry of the account's play history. */
data class SpotifyPlayHistory(
    val track: SpotifyTrackFull,
    val playedAt: String? = null,
    val contextUri: String? = null,
)

/** The account's queue: what is playing plus what comes next. */
data class SpotifyQueue(
    val currentlyPlaying: SpotifyTrackFull? = null,
    val queue: List<SpotifyTrackFull> = emptyList(),
)

/** An offset-paged Spotify collection. [next] is Spotify's URL; this client pages by offset. */
@Serializable
data class Paged<T>(
    val items: List<T> = emptyList(),
    val total: Int = 0,
    val offset: Int = 0,
    val limit: Int = 0,
    val next: String? = null,
)

/** Search results. Only the requested `type`s are present; the others stay null. */
data class SpotifySearchResult(
    val tracks: Paged<SpotifyTrackFull>? = null,
    val albums: Paged<SpotifyAlbum>? = null,
    val artists: Paged<SpotifyArtist>? = null,
    val playlists: Paged<SpotifyPlaylistFull>? = null,
)

// ---------------------------------------------------------------------------
// Wire-only DTOs. Internal to this package; never exposed to callers.
// ---------------------------------------------------------------------------

@Serializable
internal data class PlaylistWire(
    val id: String = "",
    val name: String = "",
    val description: String? = null,
    val images: List<SpotifyImage> = emptyList(),
    @SerialName("snapshot_id") val snapshotId: String? = null,
    val owner: SpotifyUserBrief? = null,
    val tracks: PlaylistTracksRefWire? = null,
    val public: Boolean? = null,
)

@Serializable
internal data class PlaylistTracksRefWire(val total: Int = 0)

internal fun PlaylistWire.toFull() = SpotifyPlaylistFull(
    id = id,
    name = name,
    description = description,
    ownerDisplayName = owner?.displayName,
    images = images,
    snapshotId = snapshotId,
    tracksTotal = tracks?.total ?: 0,
    public = public,
)

@Serializable
internal data class PlaylistItemWire(
    @SerialName("added_at") val addedAt: String? = null,
    @SerialName("added_by") val addedBy: SpotifyUserBrief? = null,
    @SerialName("item") val item: SpotifyTrackFull? = null,
    @SerialName("is_local") val isLocal: Boolean = false,
    @SerialName("is_playable") val isPlayable: Boolean? = null,
)

internal fun PlaylistItemWire.toItem() = SpotifyPlaylistItem(
    addedAt = addedAt,
    addedBy = addedBy,
    track = item,
    isLocal = isLocal,
    isPlayable = isPlayable,
)

@Serializable
internal data class PlayContextWire(val uri: String? = null)

@Serializable
internal data class PlaybackWire(
    val device: SpotifyDevice? = null,
    @SerialName("is_playing") val isPlaying: Boolean = false,
    @SerialName("shuffle_state") val shuffleState: Boolean = false,
    @SerialName("repeat_state") val repeatState: String = "off",
    val context: PlayContextWire? = null,
    @SerialName("progress_ms") val progressMs: Long = 0,
    val item: SpotifyTrackFull? = null,
)

internal fun PlaybackWire.toState() = SpotifyPlaybackState(
    isPlaying = isPlaying,
    device = device,
    currentlyPlaying = item,
    progressMs = progressMs,
    durationMs = item?.durationMs ?: 0,
    shuffleState = shuffleState,
    repeatState = repeatState,
    contextUri = context?.uri,
)

@Serializable
internal data class QueueWire(
    @SerialName("currently_playing") val currentlyPlaying: SpotifyTrackFull? = null,
    val queue: List<SpotifyTrackFull> = emptyList(),
)

internal fun QueueWire.toQueue() = SpotifyQueue(currentlyPlaying, queue)

@Serializable
internal data class SavedTrackWire(val track: SpotifyTrackFull)

@Serializable
internal data class PlayHistoryWire(
    val track: SpotifyTrackFull,
    @SerialName("played_at") val playedAt: String? = null,
    val context: PlayContextWire? = null,
)

internal fun PlayHistoryWire.toHistory() = SpotifyPlayHistory(track, playedAt, context?.uri)

@Serializable
internal data class NewReleasesWire(val albums: Paged<SpotifyAlbum>? = null)

@Serializable
internal data class TopTracksWire(val tracks: List<SpotifyTrackFull> = emptyList())

@Serializable
internal data class RelatedArtistsWire(val artists: List<SpotifyArtist> = emptyList())

@Serializable
internal data class DevicesWire(val devices: List<SpotifyDevice> = emptyList())

@Serializable
internal data class SearchWire(
    val tracks: Paged<SpotifyTrackFull>? = null,
    val albums: Paged<SpotifyAlbum>? = null,
    val artists: Paged<SpotifyArtist>? = null,
    // Spotify leaves a null entry where a playlist is no longer visible to the
    // account (removed, made private, or blocked after the search index was
    // written). Decoding those rows as non-null failed the whole search, even
    // though every track, album and artist beside them was usable.
    val playlists: Paged<PlaylistWire?>? = null,
)

// Request bodies. Nulls are omitted by the shared Json configuration so that
// "leave unchanged" really means an absent field rather than an explicit null.

@Serializable
internal data class PlaylistDetailsWire(
    val name: String? = null,
    val description: String? = null,
    @SerialName("public") val isPublic: Boolean? = null,
)

@Serializable
internal data class AddItemsWire(
    val uris: List<String>,
    val position: Int? = null,
)

@Serializable
internal data class UriWire(val uri: String)

@Serializable
internal data class RemoveItemsWire(
    /** Renamed from `tracks` to `items` in the 2026 playlist endpoint migration. */
    @SerialName("items") val items: List<UriWire>,
    @SerialName("snapshot_id") val snapshotId: String? = null,
)

@Serializable
internal data class ReorderWire(
    @SerialName("range_start") val rangeStart: Int,
    @SerialName("insert_before") val insertBefore: Int,
    @SerialName("snapshot_id") val snapshotId: String? = null,
)

@Serializable
internal data class TransferWire(
    @SerialName("device_ids") val deviceIds: List<String>,
    val play: Boolean = true,
)

@Serializable
internal data class PlayWire(
    @SerialName("context_uri") val contextUri: String? = null,
    val uris: List<String>? = null,
    val offset: PlayOffsetWire? = null,
    @SerialName("position_ms") val positionMs: Long? = null,
)

@Serializable
internal data class PlayOffsetWire(
    val uri: String? = null,
    val position: Int? = null,
)

@Serializable
internal data class FollowPlaylistWire(val public: Boolean = false)

@Serializable
data class SpotifyCategory(
    val id: String = "",
    val name: String = "",
    val icons: List<SpotifyImage> = emptyList(),
)

@Serializable
internal data class CategoriesPageWire(
    val items: List<SpotifyCategory> = emptyList(),
    val total: Int = 0,
    val limit: Int = 0,
    val offset: Int = 0,
    val next: String? = null,
)

@Serializable
internal data class CategoriesWire(val categories: CategoriesPageWire? = null)

@Serializable
internal data class CategoryPlaylistsWire(val playlists: Paged<PlaylistWire>? = null)

@Serializable
internal data class FeaturedPlaylistsWire(val playlists: Paged<PlaylistWire>? = null)
