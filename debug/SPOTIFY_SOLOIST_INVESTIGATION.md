# Spotify Playback Investigation (Latest Build)

## Summary
- **Installed APK is latest** (hash-verified): device `com.dev.bitchord` 1.10.1 (43) matches `spotify-only-nightly/app-dev-arm64-v8a-debug.apk` from `06288da`.
- On `06288da`, Spotify playback was switched to **SoloistEngine** (Spotify official Soloist binary + local websocket/ZeroConf control), not the old NativeBridge/librespot path.
- Repro on device: tapping a Spotify track does **not** play. Logcat shows `StableSessionPlayer.setMediaItems` and routing, but **no `SpotifyPlayer` load / no Soloist start/load logs**. No native playback path is reached.

## Environment
- Repo: https://github.com/mchljnbn/BitChord
- Branch: `spotify-only`
- Latest green CI HEAD at time of investigation: `06288da`
  - Android Release APK: https://github.com/mchljnbn/BitChord/actions/runs/46647263939
  - Check: https://github.com/mchljnbn/BitChord/actions/runs/46647263935
  - TV: https://github.com/mchljnbn/BitChord/actions/runs/46647263971
- Device: Infinix X6885, ADB `192.168.1.9:33077` (was 39571 earlier)
- Installed package: `com.dev.bitchord`
- Constraint: **Do not run local Gradle/Android builds. CI is source of truth.**

## Observed Evidence (06288da, on-device logcat)
After clearing logcat, launching dev app, and tapping Spotify tracks:

```text
StableSessionPlayer: setMediaItems count=1 index=0 id=spotify:track:36ir4kxEgKVhEq2YFMNcXA
StableSessionPlayer: route id=spotify:track:36ir4kxEgKVhEq2YFMNcXA spotify=true active=false index=null play=false
StableSessionPlayer: setMediaItems count=1 index=0 id=spotify:track:36ir4kxEgKVhEq2YFMNcXA
...
StableSessionPlayer: setMediaItems count=1 index=0 id=spotify:track:5XeFesFbtLpXzIVDNQP22n
StableSessionPlayer: setMediaItems count=1 index=0 id=spotify:track:5XeFesFbtLpXzIVDNQP22n
...
StableSessionPlayer: setMediaItems count=1 index=0 id=spotify:track:5XeFesFbtLpXzIVDNQP22n
```

Not present in filtered capture: `SpotifyPlayer`, `NativePlayerEngine`, `NativeBridge`, `squarecore`, `librespot`, `Soloist`, `loadCurrent`, `ensureStarted`, `AndroidRuntime`, `FATAL EXCEPTION`.

## Device-side Soloist State (checked via adb run-as)
`files/soloist/` contains:
- `key` (37 bytes, present)
- `soloist` binary (present, ~33MB)
- `ca.pem`, `lib/`, `data/`, `cache/`, `runtime.version`

No `soloist` process running; only `com.dev.bitchord` process visible.

## Code Investigation

### Flow (06288da)
- UI/controller goes through Media3 session -> `StableSessionPlayer`.
- `StableSessionPlayer.handleSetMediaItems` routes to Spotify delegate and sets items on `SpotifyPlayer`, but does not start playback by itself.
- `StableSessionPlayer.handleSetPlayWhenReady(true)` should route if needed then call `delegate.play()`.
- `SpotifyPlayer.handleSetMediaItems` only calls `loadCurrent()` if `playWhenReady` is already true; otherwise it sets BUFFERING and waits.
- `SpotifyPlayer.handleSetPlayWhenReady(true)` calls `loadCurrent()` when not queueLoaded.
- `SpotifyPlayer.loadCurrent()` calls `SoloistEngine.ensureStarted()` and then `SoloistEngine.playList(...)`.

### Key Observations
1. **No play/load logs**: with no `SpotifyPlayer`/`Soloist` logs, the most likely issue is that play command never reaches `SpotifyPlayer.loadCurrent()`. 
2. **Possible setup blocker**: SoloistEngine requires supported device, key, binary, process start, websocket, `deviceId`, and `_state.loggedIn`. If not logged in/paired, `ensureStarted()` waits ~20s then fails with "Open the Spotify app and select BitChord from its Devices list..." - but old code had little/no logging for early returns/timeouts.
3. **Architecture changed**: 4250f00 used NativeBridge/librespot; 06288da uses Soloist. Old audio-key diagnosis does not directly apply to Soloist path.

## Moves Taken
1. Verified installed APK hash == latest nightly dev debug asset (`bda66c4e758a9573a6228d5d1ec8763eb021aa1669799274378a886465be7fe7`).
2. Cleared logcat, launched dev app, reproduced issue, captured filtered logcat.
3. Checked device Soloist files/process state via `adb run-as com.dev.bitchord`.
4. Compared 4250f00/3636f44 local state to remote 06288da (worktree at `/tmp/opencode/bc-head`).
5. Added diagnostic logging (no behavior change) and pushed **`6c9ccc0`** to `spotify-only`:
   - `StableSessionPlayer`: log `handleSetPlayWhenReady`, `handlePrepare`
   - `SpotifyPlayer`: log `handleSetMediaItems`, `handleSetPlayWhenReady`, `loadCurrent`, `ensureStarted` result/error/state
   - `SoloistEngine`: log early returns and timeout in `ensureStarted()`
6. CI for 6c9ccc0:
   - Android Release APK: https://github.com/mchljnbn/BitChord/actions/runs/46652738271
   - Check: https://github.com/mchljnbn/BitChord/actions/runs/46652737948
   - TV: https://github.com/mchljnbn/BitChord/actions/runs/46652737637

## Suggested Solution / Next Debug Steps
1. **Install 6c9ccc0 dev debug APK** after CI green, reproduce tap, capture:
   ```bash
   adb logcat -v threadtime | grep -iE "StableSessionPlayer|SpotifyPlayer|Soloist|PlaybackService|AndroidRuntime|FATAL"
   ```
2. **If logs show play never reaches SpotifyPlayer** (`handleSetPlayWhenReady`/`loadCurrent` missing): trace Media3 session/controller command path from UI tap to StableSessionPlayer. Check if play command is dispatched, if available commands include PLAY_PAUSE, and whether any session/player wrapper consumes it.
3. **If `loadCurrent` is called but `ensureStarted` fails**: inspect logged reason.
   - Missing key/binary/support: surface actionable UI error.
   - Not logged in/paired: Soloist requires Spotify app pairing/Devices selection; confirm UX guides user and state is visible. Consider whether BitChord should show explicit blocking error instead of silent no-op.
   - Process exits/timeout: inspect Soloist process stdout, websocket, ZeroConf, key validity, CDN download, and device compatibility.
4. **If Soloist starts but queue/load fails**: log `playList` result, websocket command responses, track-changed/state events, and audio FIFO/PCM reader health.
5. **Keep BitChord UI/UX** intact; do not use `preview_url`; do not hardcode secrets; keep CanvasArtworkPlayer/motion-art providers intact.
6. **CI discipline**: push to `spotify-only`, monitor Actions, delete transient libusb 618 failures as appropriate.

## Files of Interest
- `app/src/main/java/com/music/bitchord/playback/StableSessionPlayer.kt`
- `app/src/main/java/com/music/bitchord/playback/SpotifyPlayer.kt`
- `app/src/main/java/com/music/bitchord/playback/SoloistEngine.kt`
- `app/src/main/java/com/music/bitchord/playback/SoloistRuntime.kt`
- `app/src/main/java/com/music/bitchord/playback/SoloistDownload.kt` (if present)
- `app/src/main/java/com/music/bitchord/playback/SoloistAudio.kt` / `SoloistZeroConf.kt` (if present)
- `app/src/main/java/com/music/bitchord/playback/PlaybackService.kt`
- `app/src/main/java/com/music/bitchord/playback/PlayerConnection.kt`
