# Spotify Playback Debug Prompt (for AI agent)

## Repo / branch
- Repo: https://github.com/mchljnbn/BitChord
- Branch: `spotify-only` (push fixes to this same branch)
- Local checkout: `/root/BitChord-spotify`
- Read-only Square reference: `/root/Square-reference` (Square by lelonio/dev.lelonio.square)
  - `/root/Square-reference/app/src/main/java/dev/lelonio/square/playback/LibrespotPlayer.kt`
  - `/root/Square-reference/app/src/main/java/dev/lelonio/square/playback/PlaybackService.kt` (engine start/connect)
  - `/root/Square-reference/app/src/main/java/dev/lelonio/square/nativecore/NativeBridge.kt`
  - `/root/Square-reference/app/src/main/java/dev/lelonio/square/auth/*`
  - `/root/Square-reference/native/src/*` and `native/vendor/librespot-*`
- Constraint: **No local Gradle/Android builds. CI is source of truth.** Push to `spotify-only`, monitor GitHub Actions, delete transient libusb 618 failures. Do not hardcode secrets; no `preview_url`; keep BitChord UI unchanged; keep CanvasArtworkPlayer/motion art intact.

## Current status
After `4250f00` (ChatGPT fix for StableSessionPlayer/SpotifyPlayer prepare/play routing), the old crash and ExoPlayer-resolver bypass are gone. **Spotify routing now reaches the native librespot engine**, but playback still does not produce audio.

## Latest device logcat evidence
Captured on device `192.168.1.9:39571` (Infinix X6885), package `com.dev.bitchord`, after clearing logcat and tapping a Spotify track.

Key observations:
- `StableSessionPlayer` routes the Spotify item correctly: `setMediaItems count=1 index=0 id=spotify:track:45wMBGri1PORPjM9PwFfrS`.
- `SpotifyPlayer` loads and submits native queue: `Loading ... (queue=1, play=true)` / `Native queue submitted`.
- librespot connects and loads track metadata/audio: `output open again on spotify:track:45wMBGri1PORPjM9PwFfrS`, then `Loading <Blank Space (Taylor's Version)> ... streaming as OGG_VORBIS_320`.
- Playback fails with **audio key refusal**: `librespot_core::audio_key: error audio key 0 1`, `audio key refused, holding off for 30s`, `no key for <SpotifyId("36ir4kxEgKVhEq2YFMNcXA")>, not playing it undecrypted: Service unavailable { audio key error }`.
- Requested ID was `45wMBGri1PORPjM9PwFfrS`; key failure reported for `36ir4kxEgKVhEq2YFMNcXA` (possible alternative/linked track ID resolved by librespot).
- There are duplicate loads/submissions (~3x) for the same tap - likely minor but worth checking.
- No `AndroidRuntime`/FATAL crash. No ExoPlayer "Spotify tracks are played by Spotify..." resolver error in this capture.

```text
12-01 18:23:25.253 18503 18503 I StableSessionPlayer: setMediaItems count=1 index=0 id=spotify:track:45wMBGri1PORPjM9PwFfrS
12-01 18:23:25.253 18503 18503 I SpotifyPlayer: Loading spotify:track:45wMBGri1PORPjM9PwFfrS (queue=1, play=true)
12-01 18:23:25.293 18503 18503 I SpotifyPlayer: Native queue submitted for spotify:track:45wMBGri1PORPjM9PwFfrS
12-01 18:23:25.300 18503 24367 W squarecore: librespot_connect::spirc: SpircCommand::Activate will be ignored while already active
12-01 18:23:25.341 18503 18503 I StableSessionPlayer: setMediaItems count=1 index=0 id=spotify:track:45wMBGri1PORPjM9PwFfrS
12-01 18:23:25.342 18503 18503 I SpotifyPlayer: Loading spotify:track:45wMBGri1PORPjM9PwFfrS (queue=1, play=true)
12-01 18:23:25.343 18503 18503 I SpotifyPlayer: Loading spotify:track:45wMBGri1PORPjM9PwFfrS (queue=1, play=true)
12-01 18:23:25.372 18503 18503 I SpotifyPlayer: Native queue submitted for spotify:track:45wMBGri1PORPjM9PwFfrS
12-01 18:23:25.372 18503 18503 I SpotifyPlayer: Native queue submitted for spotify:track:45wMBGri1PORPjM9PwFfrS
12-01 18:23:25.523 18503 24366 W squarecore: librespot_connect::state::context: couldn't load context info because: context is not available. type: Default
12-01 18:23:25.524 18503 24367 I squarecore: squarecore::engine: output open again on spotify:track:45wMBGri1PORPjM9PwFfrS
12-01 18:23:25.581 18503 24367 W squarecore: librespot_connect::spirc: SpircCommand::Activate will be ignored while already active
12-01 18:23:25.621 18503 26413 I squarecore: librespot_playback::player: Loading <Blank Space (Taylor's Version)> with Spotify URI <spotify:track:45wMBGri1PORPjM9PwFfrS>
12-01 18:23:25.621 18503 26413 I squarecore: librespot_playback::player: <Blank Space (Taylor's Version)> streaming as OGG_VORBIS_320
12-01 18:23:25.763 18503 24366 W squarecore: librespot_connect::state::context: couldn't load context info because: context is not available. type: Default
12-01 18:23:25.862 18503 24367 W squarecore: librespot_connect::spirc: SpircCommand::Activate will be ignored while already active
12-01 18:23:25.878 18503 26416 I squarecore: librespot_playback::player: Loading <Blank Space (Taylor's Version)> with Spotify URI <spotify:track:45wMBGri1PORPjM9PwFfrS>
12-01 18:23:25.879 18503 26416 I squarecore: librespot_playback::player: <Blank Space (Taylor's Version)> streaming as OGG_VORBIS_320
12-01 18:23:26.069 18503 24367 W squarecore: librespot_connect::state::context: couldn't load context info because: context is not available. type: Default
12-01 18:23:26.161 18503 26425 I squarecore: librespot_playback::player: Loading <Blank Space (Taylor's Version)> with Spotify URI <spotify:track:45wMBGri1PORPjM9PwFfrS>
12-01 18:23:26.161 18503 26425 I squarecore: librespot_playback::player: <Blank Space (Taylor's Version)> streaming as OGG_VORBIS_320
12-01 18:23:26.533 18503 24366 E squarecore: librespot_connect::spirc: Client specified an invalid argument { Response status code: 400 Bad Request }
12-01 18:23:31.908 18503 24366 E squarecore: librespot_core::audio_key: error audio key 0 1
12-01 18:23:31.913 18503 25270 W squarecore: librespot_core::audio_key: audio key refused, holding off for 30s
12-01 18:23:31.918 18503 25270 W squarecore: librespot_playback::player: no key for <SpotifyId("36ir4kxEgKVhEq2YFMNcXA")>, not playing it undecrypted: Service unavailable { audio key error }
12-01 18:23:31.988 18503 24366 E squarecore: librespot_core::audio_key: error audio key 0 1
12-01 18:23:31.989 18503 26416 W squarecore: librespot_core::audio_key: audio key refused, holding off for 30s
12-01 18:23:32.035 18503 24366 E squarecore: librespot_core::audio_key: error audio key 0 1
12-01 18:23:32.037 18503 25292 W squarecore: librespot_core::audio_key: audio key refused, holding off for 30s
12-01 18:23:32.039 18503 25292 W squarecore: librespot_playback::player: no key for <SpotifyId("36ir4kxEgKVhEq2YFMNcXA")>, not playing it undecrypted: Service unavailable { audio key error }
12-01 18:23:32.101 18503 24367 E squarecore: librespot_core::audio_key: error audio key 0 1
12-01 18:23:32.101 18503 24367 E squarecore: librespot_core::audio_key: error audio key 0 1
12-01 18:23:32.101 18503 24367 E squarecore: librespot_core::audio_key: error audio key 0 1
12-01 18:23:32.103 18503 26425 W squarecore: librespot_core::audio_key: audio key refused, holding off for 30s
12-01 18:23:32.103 18503 25326 W squarecore: librespot_core::audio_key: audio key refused, holding off for 30s
12-01 18:23:32.103 18503 25326 W squarecore: librespot_playback::player: no key for <SpotifyId("36ir4kxEgKVhEq2YFMNcXA")>, not playing it undecrypted: Service unavailable { audio key error }
12-01 18:23:32.105 18503 26413 W squarecore: librespot_core::audio_key: audio key refused, holding off for 30s
```

## Investigation findings (no code edits made)

### 1) BitChord native start path
- `app/src/main/java/com/music/bitchord/playback/SpotifyPlayer.kt` calls `NativePlayerEngine.ensureStarted()` before loading queue.
- `app/src/main/java/com/music/bitchord/playback/NativePlayerEngine.kt`:
  - Requires `SpotifySession.accessToken()`; returns false if token is null.
  - Calls `NativeBridge.start(clientId=SpotifySession.CLIENT_ID, deviceName, deviceId, accessToken=token, credentialsDir=filesDir/librespot, cacheDir=cacheDir/librespot, language, bitrateKbps=320, crossfadeMs=0, listener=this)`.
  - Has no fallback to stored librespot credentials when access token is unavailable.
- `app/src/main/java/com/music/bitchord/auth/SpotifySession.kt` uses keymaster client ID `65b708073fc0480ea92a077233ca87bd`, loopback OAuth via `SpotifyOAuth`, stores encrypted tokens, refreshes with mutex.
- `app/src/main/java/com/music/bitchord/auth/SpotifyOAuth.kt` uses same keymaster client ID and includes `streaming` scope.

### 2) Square reference differences
- `Square-reference/.../PlaybackService.kt` `connectEngine()`:
  - Checks `EngineCredentials.exist(context)` (stored reusable librespot credential in `filesDir/librespot/reusable/credentials.json`).
  - Gets `tokens.validAccessToken()`; if it fails but kept credentials exist, logs warning and passes empty `accessToken` to `NativeBridge.start` (lets librespot reuse stored credential).
  - Starts engine on IO dispatcher, handles "already started" by shutdown+restart.
  - Sets download root, skip fade, etc.
- `Square-reference/.../auth/EngineCredentials.kt` exists; BitChord has no equivalent.
- `native/src/engine.rs` in both repos accepts empty access token: `Credentials::with_access_token(accessToken)` only when non-empty, else `None`; comment says kept credential is preferred/reused. This means Square's empty-token fallback is intentional.

### 3) Audio key refusal meaning
- `native/vendor/librespot-core/src/audio_key.rs` logs `error audio key {:x} {:x}` and sends `AudioKeyError::AesKey`; retry/backoff logic reports "audio key refused, holding off for 30s". Code bytes seen: `0 1`.
- This is an audio key decryption/access denial from Spotify/librespot session, not a UI routing crash. Possible causes to investigate:
  - Account is not Spotify Premium / lacks playback entitlement for librespot.
  - Token/session is not valid for playback key requests (wrong token type, expired/bad login5 exchange, stale stored credentials).
  - Client ID/token mismatch (should be OK: keymaster ID used consistently).
  - Track availability/market/alternative track issue (key failed for `36ir4kxEgKVhEq2YFMNcXA` while requested `45wMBGri1PORPjM9PwFfrS`).
  - Native engine/session state issue (duplicate loads, spirc/context errors, 400 bad request seen earlier in log).

## What GPT should do
1. **Confirm entitlement/auth first**: add clear debug logging around SpotifySession token validity, account product/premium if available, NativePlayerEngine start result, `NativeBridge.isConnected`, and any native start errors. Make sure audio-key refusal is surfaced clearly to logs/UI diagnostics (without leaking secrets).
2. **Compare BitChord startup with Square carefully**:
   - Consider Square's `EngineCredentials.exist()` + empty-token fallback when reusable credentials exist.
   - Verify credentialsDir/cacheDir/deviceId behavior matches Square/librespot expectations.
   - Verify access token passed is the right token for login5/librespot playback (keymaster client ID match is present).
3. **Investigate duplicate load**: `setMediaItems`/`SpotifyPlayer.Loading` appears 3x for one tap; ensure this doesn't put librespot into bad state.
4. **Investigate the 400/spirc/context warnings**: `SpircCommand::Activate will be ignored while already active`, `context is not available`, and `Client specified an invalid argument { Response status code: 400 Bad Request }` may be related to loadQueue/context handling.
5. **Check native/vendor parity with Square**: native core/vendor were copied from Square; confirm no BitChord-side patch/regression in engine startup, audio key handling, or JNI bridge.
6. **If it's account/premium limitation**, report that clearly with evidence; do not fake playback. Do not use `preview_url`.
7. **After fix**: push to `spotify-only`, monitor CI, delete transient libusb 618 failures, report commit SHA/run URLs, and give install/test steps.

## Files to inspect
- `app/src/main/java/com/music/bitchord/playback/SpotifyPlayer.kt`
- `app/src/main/java/com/music/bitchord/playback/NativePlayerEngine.kt`
- `app/src/main/java/com/music/bitchord/playback/StableSessionPlayer.kt`
- `app/src/main/java/com/music/bitchord/playback/PlaybackService.kt`
- `app/src/main/java/dev/lelonio/square/nativecore/NativeBridge.kt`
- `app/src/main/java/com/music/bitchord/auth/SpotifySession.kt`
- `app/src/main/java/com/music/bitchord/auth/SpotifyOAuth.kt`
- `native/src/engine.rs`
- `native/vendor/librespot-core/src/audio_key.rs`
- `native/vendor/librespot-connect/*` / playback as needed
- Square refs: `PlaybackService.connectEngine()`, `EngineCredentials.kt`, `TokenStore.kt`, `LibrespotPlayer.kt`

## Validation
- No local build. CI green on `spotify-only`.
- Install latest dev debug APK on device.
- Tap Spotify track: should play audio through native librespot path; no ExoPlayer resolver errors; no audio key refusal.
- Capture logcat filtered by `SpotifyPlayer|NativePlayerEngine|NativeBridge|squarecore|librespot|StableSessionPlayer|PlaybackService`.
