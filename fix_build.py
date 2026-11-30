#!/usr/bin/env python3
"""Fixes the Kotlin compile errors in CI run 46409710206 (:app:compileProdReleaseKotlin).

Run from the repository root:  python3 fix_build.py
Each replacement must match exactly once, otherwise the script stops without
writing that file.
"""
import pathlib, sys

BASE = pathlib.Path("app/src/main/java/com/music/bitchord")

FIXES = {
    # Return type mismatch (Paged expected, List returned) -> separate paged helpers.
    "data/spotify/SpotifyWebApi.kt": [
        (
            "    suspend fun playlists(offset: Int = 0, limit: Int = 50): List<SpotifyPlaylistFull> {\n"
            "        val page = decode<Paged<PlaylistWire>>(",
            "    suspend fun playlists(offset: Int = 0, limit: Int = 50): List<SpotifyPlaylistFull> =\n"
            "        playlistsPage(offset, limit).items\n"
            "\n"
            "    private suspend fun playlistsPage(offset: Int, limit: Int): Paged<SpotifyPlaylistFull> {\n"
            "        val page = decode<Paged<PlaylistWire>>(",
        ),
        (
            "        return page.items.map { it.toFull() }\n",
            "        return Paged(\n"
            "            items = page.items.map { it.toFull() },\n"
            "            total = page.total,\n"
            "            offset = page.offset,\n"
            "            limit = page.limit,\n"
            "            next = page.next,\n"
            "        )\n",
        ),
        (
            "collectPages(50, { offset, limit -> playlists(offset, limit) }, onPage)",
            "collectPages(50, { offset, limit -> playlistsPage(offset, limit) }, onPage)",
        ),
        (
            "    suspend fun savedTracks(offset: Int = 0, limit: Int = 50): List<SpotifyTrackFull> {\n"
            "        val page = decode<Paged<SavedTrackWire>>(",
            "    suspend fun savedTracks(offset: Int = 0, limit: Int = 50): List<SpotifyTrackFull> =\n"
            "        savedTracksPage(offset, limit).items\n"
            "\n"
            "    private suspend fun savedTracksPage(offset: Int, limit: Int): Paged<SpotifyTrackFull> {\n"
            "        val page = decode<Paged<SavedTrackWire>>(",
        ),
        (
            "        return page.items.map { it.track }\n",
            "        return Paged(\n"
            "            items = page.items.map { it.track },\n"
            "            total = page.total,\n"
            "            offset = page.offset,\n"
            "            limit = page.limit,\n"
            "            next = page.next,\n"
            "        )\n",
        ),
        (
            "collectPages(50, { offset, limit -> savedTracks(offset, limit) }, onPage)",
            "collectPages(50, { offset, limit -> savedTracksPage(offset, limit) }, onPage)",
        ),
    ],
    # album?.images.largestUrl() on a nullable receiver.
    "data/spotify/SpotifyUiAdapter.kt": [
        (
            "    private fun List<SpotifyImage>.largestUrl(): String? =\n"
            "        maxByOrNull {",
            "    private fun List<SpotifyImage>?.largestUrl(): String? =\n"
            "        this?.maxByOrNull {",
        ),
    ],
    # SpotifySession.account is already an Account; spotifySignedIn used before its declaration.
    "MainActivity.kt": [
        (
            "    LaunchedEffect(spotifySignedIn, activeJamInviteCode) {",
            "    val spotifyState by SpotifySession.state.collectAsStateWithLifecycle()\n"
            "    val spotifySignedIn = spotifyState is SpotifySession.State.SignedIn\n"
            "    LaunchedEffect(spotifySignedIn, activeJamInviteCode) {",
        ),
        (
            "    val spotifyState by SpotifySession.state.collectAsStateWithLifecycle()\n"
            "    val spotifyProfile by SpotifySession.account.collectAsStateWithLifecycle()\n"
            "    val spotifyAccount = remember(spotifyProfile) {\n"
            "        spotifyProfile?.let { profile ->\n"
            "            Account(\n"
            "                name = profile.displayName ?: profile.email.orEmpty(),\n"
            "                email = profile.email.orEmpty(),\n"
            "                thumbnailUrl = profile.avatarUrl,\n"
            "            )\n"
            "        }\n"
            "    }\n"
            "    val spotifySignedIn = spotifyState is SpotifySession.State.SignedIn\n",
            "    val spotifyAccount by SpotifySession.account.collectAsStateWithLifecycle()\n",
        ),
    ],
    "ui/screens/SpotifyLibraryScreen.kt": [
        (
            "text = profile.displayName ?: profile.email.orEmpty(),",
            "text = profile.name.ifBlank { profile.email },",
        ),
    ],
    # ShelfItem + List -> listOf(...) + List; String has no isUnresolvedSpotify (it is a Song extension).
    "playback/PlaybackService.kt": [
        (
            "                liked + SpotifyUiAdapter.userPlaylists()",
            "                listOf(liked) + SpotifyUiAdapter.userPlaylists()",
        ),
        (
            "            if (vid.isUnresolvedSpotify ||\n",
            "            if (vid.startsWith(SPOTIFY_PENDING_PREFIX) ||\n"
            "                vid.startsWith(SPOTIFY_MISSING_PREFIX) ||\n",
        ),
        (
            "        if (id.isUnresolvedSpotify ||\n",
            "        if (id.startsWith(SPOTIFY_PENDING_PREFIX) ||\n"
            "            id.startsWith(SPOTIFY_MISSING_PREFIX) ||\n",
        ),
    ],
    # catalogueDetail already returns Result<>; runCatching nested it.
    "ui/MainViewModel.kt": [
        (
            "            val detail = runCatching { SpotifyUiAdapter.catalogueDetail(browseId, context) }\n"
            "                .getOrElse {",
            "            val detail = SpotifyUiAdapter.catalogueDetail(browseId, context)\n"
            "                .getOrElse {",
        ),
    ],
}

ok = True
for rel, edits in FIXES.items():
    path = BASE / rel
    if not path.exists():
        print(f"MISSING {path}"); ok = False; continue
    text = path.read_text(encoding="utf-8")
    for old, new in edits:
        n = text.count(old)
        if n != 1:
            print(f"{rel}: expected 1 match, found {n} for:\n{old[:120]}"); ok = False; break
        text = text.replace(old, new)
    else:
        path.write_text(text, encoding="utf-8")
        print(f"fixed {rel}")
sys.exit(0 if ok else 1)
