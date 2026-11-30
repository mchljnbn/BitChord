package com.music.bitchord.data.canvas

/**
 * Spotify Canvas lookup.
 *
 * BitChord's animated artwork pipeline is unchanged: [CanvasRepository] still
 * resolves motion art and [CanvasArtworkPlayer] still plays it. What has gone
 * is the old Spotify source. Spotify exposes no public Canvas API — the
 * previous implementation used the web player's private GraphQL endpoint and
 * a token harvested from an `sp_dc` cookie, which was a second login unrelated
 * to the account this fork uses.
 *
 * Keeping the object lets the rest of the artwork pipeline stay exactly as it
 * was; these methods simply report "no clip" so Apple Music, Tidal and the
 * community index can answer instead. Nothing here makes a network request.
 */
object SpotifyCanvas {

    suspend fun search(title: String, artist: String, album: String?): CanvasArtwork? = null

    suspend fun searchAlbum(album: String, artist: String): CanvasArtwork? = null
}
