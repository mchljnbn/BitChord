# Spotify playback: `remoteCommand` fails with `engine not started`

## Current state
- Branch: `spotify-only`, commit `1400421` (CI green).
- Playback player is **SoloistEngine** (official Soloist binary) for audio/Wrapped reporting.
- To avoid Spotify Web API `PUT /v1/me/player/play` 429 rate limits, `SoloistEngine.playList()` was changed to send Connect play via `NativeBridge.remoteCommand(...)` (Square-style control path).

## Problem
On device, play attempts fail repeatedly:

```
W Soloist : play did not reach Soloist (try 6): engine not started
W Soloist : play did not reach Soloist (try 7): engine not started
...
W Soloist : play did not reach Soloist (try 8): engine not started
```

Rust source confirms `remoteCommand`/engine calls require started engine:

```
native/src/engine.rs:287:    let engine = guard.as_ref().ok_or("engine not started")?;
native/src/engine.rs:298:    let engine = guard.as_ref().ok_or("engine not started")?;
...
```

## Why engine is not started
We intentionally did **not** start `NativePlayerEngine`/librespot playback. Previous attempt restored librespot as full player/presence and caused unwanted behavior; user requested:
- **Librespot/native core only for control/pairing where needed, not for audio playback**.
- Soloist must remain the audio player for official reporting/Wrapped.

`NativePlayerEngine` and `NativeAudioOutput` were not restored in this commit; only `NativeBridge.kt` + `native/` Rust core + cargo build wiring were restored.

## Relevant files
- `app/src/main/java/com/music/bitchord/playback/SoloistEngine.kt` - `playList()` now uses `dev.lelonio.square.nativecore.NativeBridge.remoteCommand(device, body.toString())`.
- `app/src/main/java/dev/lelonio/square/nativecore/NativeBridge.kt` - JNI bridge; `remoteCommand` is external native.
- `native/src/engine.rs` - returns `"engine not started"` when engine guard is empty.
- `native/src/ffi.rs` / `native/src/lib.rs` - JNI exports for remoteCommand (check actual symbol/name).
- `/root/Square-reference/app/src/main/java/dev/lelonio/square/playback/soloist/SoloistEngine.kt` - Square uses `NativeBridge.remoteCommand` for play/setQueue; Square also runs native core as main player.
- `/root/Square-reference/app/src/main/java/dev/lelonio/square/nativecore/NativeBridge.kt` - reference.

## What needs to be solved
Find a way to send Soloist/Connect play command without Web API 429s, while keeping Soloist as audio player:

1. **If remoteCommand can work without full librespot playback:** determine minimal native engine init/start required for `remoteCommand` only, without registering/activating librespot as playback device or stealing audio. Inspect Rust engine remoteCommand path.
2. **If not possible:** alternative control path that reaches Soloist without 429 - e.g. Soloist local websocket command (check protocol), or local Soloist HTTP/control endpoint, or other Connect mechanism.
3. **Avoid:** using Web API `PUT /v1/me/player/play` as primary path (429 storm observed), using librespot for audio output, breaking BitChord UI/player contracts.

## Constraints
- Do not run builds locally; CI is source of truth.
- Keep BitChord UI unchanged.
- Keep `CanvasArtworkPlayer`/motion-art providers intact.
- No `preview_url` playback.
- Soloist is official player path; preserve Wrapped/reporting behavior.

## Repro
1. Install `1400421` dev debug APK.
2. Launch BitChord, connect Soloist (already logged in/paired).
3. Tap a Spotify track.
4. Logcat shows repeated `play did not reach Soloist ... engine not started`.
