#!/usr/bin/env python3
"""Hardening for the spotify-only branch after the logcat crash (ac78af0 and later).

Run from the repo root:  python3 fix_spotify_recovery.py
Every replacement must match exactly once; a file is only written if all of its
replacements match.
"""
import pathlib, sys

BASE = pathlib.Path("app/src/main/java/com/music/bitchord/playback")

FIXES = {
    "AudioCache.kt": [
        # isSpotifyUri itself threw on any opaque non-Spotify URI.
        (
            "        isSpotifyId(uri.toString()) || isSpotifyId(uri.getQueryParameter(\"v\").orEmpty())",
            "        isSpotifyId(uri.toString()) ||\n"
            "            (uri.isHierarchical && isSpotifyId(uri.getQueryParameter(\"v\").orEmpty()))",
        ),
        (
            "                uri.getQueryParameter(\"v\")?.let(analysisHeads::remove)",
            "                uri.takeIf { it.isHierarchical }?.getQueryParameter(\"v\")?.let(analysisHeads::remove)",
        ),
        (
            "        val videoId = uri.getQueryParameter(\"v\") ?: return false\n"
            "        if (alignmentHeadComplete(videoId)) return true",
            "        val videoId = uri.takeIf { it.isHierarchical }?.getQueryParameter(\"v\") ?: return false\n"
            "        if (alignmentHeadComplete(videoId)) return true",
        ),
        (
            "        val videoId = uri.getQueryParameter(\"v\") ?: return\n"
            "        // One round per track per session, and it is sized correctly up front",
            "        val videoId = uri.takeIf { it.isHierarchical }?.getQueryParameter(\"v\") ?: return\n"
            "        // One round per track per session, and it is sized correctly up front",
        ),
        (
            "        val videoId = uri.getQueryParameter(\"v\")\n"
            "            ?: return listOfNotNull(renditionFor(keyFactory.buildCacheKey(DataSpec(uri))))",
            "        val videoId = uri.takeIf { it.isHierarchical }?.getQueryParameter(\"v\")\n"
            "            ?: return listOfNotNull(renditionFor(keyFactory.buildCacheKey(DataSpec(uri))))",
        ),
    ],
    "PlaybackService.kt": [
        # Spotify errors came into recoverFrom, which only knows YouTube streams
        # (cache discard, StreamChoice, YouTube fallback, re-prepare loops).
        (
            "        // A local file that is not there is the one failure retrying cannot\n",
            "        // Spotify rows are played by the librespot engine, not Media3: there is\n"
            "        // no stream to re-resolve, no cache entry to discard and no YouTube\n"
            "        // fallback. Log what actually failed and retry once.\n"
            "        if (isSpotifyId(mediaId)) {\n"
            "            TrackLog.w(\n"
            "                \"BitChord\",\n"
            "                \"Spotify playback error for $mediaId: ${error.message} (cause: ${error.cause})\",\n"
            "                error,\n"
            "                about = mediaId,\n"
            "            )\n"
            "            if (attempts <= 1) {\n"
            "                scope.launch(TrackLog.about(mediaId)) {\n"
            "                    delay(RECOVERY_DELAY_MS)\n"
            "                    if (player.currentMediaItem?.mediaId == mediaId) {\n"
            "                        player.prepare()\n"
            "                        player.play()\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            return\n"
            "        }\n"
            "        // A local file that is not there is the one failure retrying cannot\n",
        ),
    ],
    # Make the silent failure paths visible in logcat.
    "NativePlayerEngine.kt": [
        (
            "        val ctx = appContext ?: return@withLock false\n"
            "        val token = SpotifySession.accessToken() ?: return@withLock false\n",
            "        val ctx = appContext ?: run {\n"
            "            android.util.Log.e(\"NativePlayerEngine\", \"ensureStarted before init()\")\n"
            "            return@withLock false\n"
            "        }\n"
            "        val token = SpotifySession.accessToken() ?: run {\n"
            "            android.util.Log.e(\"NativePlayerEngine\", \"no Spotify access token (signed out or refresh failed)\")\n"
            "            return@withLock false\n"
            "        }\n",
        ),
    ],
    "SpotifyPlayer.kt": [
        (
            "                \"unavailable\" -> {\n"
            "                    playerError = PlaybackException(\"Track unavailable\", null, PlaybackException.ERROR_CODE_REMOTE_ERROR)\n"
            "                    playbackState = Player.STATE_IDLE\n"
            "                    playWhenReady = false\n"
            "                }\n"
            "            }\n",
            "                \"unavailable\" -> {\n"
            "                    android.util.Log.w(\"SpotifyPlayer\", \"native engine reports track unavailable: $uri\")\n"
            "                    playerError = PlaybackException(\"Track unavailable\", null, PlaybackException.ERROR_CODE_REMOTE_ERROR)\n"
            "                    playbackState = Player.STATE_IDLE\n"
            "                    playWhenReady = false\n"
            "                }\n"
            "                else -> android.util.Log.d(\"SpotifyPlayer\", \"unhandled native event '$type' uri=$uri pos=$positionMs\")\n"
            "            }\n",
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
            print(f"{rel}: expected 1 match, found {n} for:\n{old[:110]}"); ok = False; break
        text = text.replace(old, new)
    else:
        path.write_text(text, encoding="utf-8")
        print(f"fixed {rel}")
sys.exit(0 if ok else 1)
