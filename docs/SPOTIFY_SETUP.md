# Spotify setup for this fork

This fork uses **official Spotify OAuth (Authorization Code + PKCE)**. Each user
signs in with their own Spotify developer application Client ID inside the app.
No client secret is used or stored.

## 1. Create a Spotify developer app

1. Open the [Spotify Developer Dashboard](https://developer.spotify.com/dashboard)
   and create an app.
2. Choose **Web API** when asked which APIs you plan to use.
3. Copy the **Client ID**. Never copy or commit the Client Secret — public
   Android clients use PKCE and do not need one.
4. In **Edit Settings**, add this redirect URI **exactly**:

   ```
   com.music.bitchord.spotify://callback
   ```

   This is the app's fixed callback URI (also shown in the in-app Spotify login
   screen with a Copy button). It must match exactly: scheme, host, path, case.
5. Add your Android package names under **Android Package ID** if requested by
   the dashboard: `com.music.bitchord` (prod) and `com.dev.bitchord` (dev). If
   the dashboard asks for a signing fingerprint for App Remote, use the release
   key's SHA-1 `87:A1:18:71:F9:DD:34:A7:90:DB:DD:21:87:FA:D8:56:D0:AD:0A:83`.

> Spotify's current Development Mode rules may require a Premium account, limit
> test users per Client ID, and restrict endpoints. Check Spotify's current
> developer access/platform policy before distributing a build.

## 2. Connect in the app

1. Open BitChord and go to the Spotify login/setup screen.
2. Paste your **Client ID**.
3. Confirm the redirect URI shown matches the one registered in your dashboard.
4. Tap **Connect** and complete sign-in in the system browser.
5. BitChord receives the callback via `com.music.bitchord.spotify://callback`,
   exchanges the code with PKCE, and stores tokens encrypted on-device.

The Client ID is saved locally. Changing the Client ID clears the previous
Spotify session because tokens are issued for a specific client.

## 3. Optional build-time prefill / CI

For local builds or CI, you can still provide defaults through
`local.properties` or environment variables:

```properties
SPOTIFY_CLIENT_ID=your-client-id-here
SPOTIFY_REDIRECT_URI=com.music.bitchord.spotify://callback
```

GitHub Actions can supply:

| Secret | Value |
| --- | --- |
| `SPOTIFY_CLIENT_ID` | Optional default Client ID prefilled in the app. |
| `SPOTIFY_REDIRECT_URI` | Optional; defaults to `com.music.bitchord.spotify://callback`. |

These are **not required** for the user-key login flow, but can prefill the
Client ID field for convenience.

## 4. What login requests

The app uses **Authorization Code with PKCE**: a random code verifier is
generated on the device, its S256 challenge is sent to
`https://accounts.spotify.com/authorize`, and the returned code is exchanged at
`https://accounts.spotify.com/api/token` with no client secret. Scopes are
requested only for the features in use:

- `user-read-private`, `user-read-email` — account identity
- `user-library-read`, `user-library-modify` — Liked Songs and saved albums
- `user-read-recently-played`, `user-top-read` — Home, history and recommendations
- `user-read-playback-state`, `user-read-currently-playing` — player state
- `user-modify-playback-state`, `app-remote-control`, `streaming` — playback
  control through Spotify
- `playlist-read-private`, `playlist-read-collaborative`,
  `playlist-modify-private`, `playlist-modify-public` — library contents and
  playlist edits
- `user-follow-read`, `user-follow-modify`, `ugc-image-upload` — followed
  artists and playlist artwork

`streaming` is only granted to Premium accounts; without it the App Remote and
Connect routes still cover playback, but the Android SDK cannot be authorized
for local playback control.

Tokens are stored encrypted on the device and refreshed with the refresh token
using a single in-flight refresh request. Signing out clears them.

## 5. Playback reality check

The Web API does **not** return audio streams or playable URLs for Spotify
tracks. This fork gets catalogue metadata from the Web API and plays through
officially supported routes:

- **Spotify App Remote** (Android SDK) controls the official Spotify app
  installed on the same device, using the `app-remote-control` scope. The SDK
  AAR is vendored at `app/libs/spotify-app-remote-release-0.8.0.aar` because it
  is not published to Maven Central or Google Maven. It is the unmodified
  release from Spotify's official GitHub release, SHA-256
  `b5a6dd880eaf01f63a871cba9ef7af77c341f8a94ffc8fdf2e9021f9a9d4c198`.
- **Spotify Connect / Web API player** is the fallback when App Remote cannot
  connect. It controls whichever Spotify or Connect device the user has active.
  This requires a Premium account and the playback scopes above.

BitChord does not decode Spotify audio itself. `preview_url` is metadata only
and is never used for playback. If no supported device is available, the player
shows that state instead of pretending a track is playing locally.

Spotify Canvas also has no public API. `SpotifyCanvas` remains a no-op call
seam so other motion-art providers still work.
