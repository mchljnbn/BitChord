package com.music.bitchord.data.model

/**
 * Spotify rows are kept in BitChord's [Song.videoId] namespace so the same
 * queue UI can carry them. A real track uses [SPOTIFY_TRACK_PREFIX]; the two
 * legacy prefixes are retained only so an old saved queue does not crash.
 */
const val SPOTIFY_TRACK_PREFIX = "spotify:track:"
const val SPOTIFY_ALBUM_PREFIX = "spotify:album:"
const val SPOTIFY_ARTIST_PREFIX = "spotify:artist:"
const val SPOTIFY_PENDING_PREFIX = "sp:"
const val SPOTIFY_MISSING_PREFIX = "sp-miss:"

/** Still looking for the YouTube Music version of this Spotify track. */
val Song.isMatchPending: Boolean get() = videoId.startsWith(SPOTIFY_PENDING_PREFIX)

/** Looked, and there is no YouTube Music version to play. */
val Song.isMatchMissing: Boolean get() = videoId.startsWith(SPOTIFY_MISSING_PREFIX)

val Song.isUnresolvedSpotify: Boolean get() = isMatchPending || isMatchMissing
