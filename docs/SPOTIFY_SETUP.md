# Spotify setup for this fork

This fork talks to Spotify with **your own** Spotify Developer app. Nothing is
hardcoded in the repository: the build reads two values from `local.properties`
(or the matching environment variables), and GitHub Actions reads them from
repository secrets.

## 1. Create a Spotify developer app

1. Open the [Spotify Developer Dashboard](https://developer.spotify.com/dashboard)
   and create an app.
2. Choose **Web API** when asked which APIs you plan to use.
3. Copy the **Client ID**. Never copy or commit the Client Secret — public
   Android clients use PKCE and do not need one.
4. In **Edit Settings**, add the redirect URI you intend to use, **exactly** as
   written (case, scheme, host, path and any trailing slash matter):

   ```
   com.music.bitchord.spotify://callback
   ```

   Custom schemes are still accepted by Spotify. An HTTPS App Link is
   recommended by Spotify for new apps, but requires a domain you control and
   an `assetlinks.json` file. If you use one, set `SPOTIFY_REDIRECT_URI` to that
   HTTPS URL as well. The manifest callback filter uses the default custom
   scheme; if you register a different scheme/host, update
   `app/src/main/AndroidManifest.xml` to match it.
5. Add your Android package names under **Android Package ID**:
   `com.music.bitchord` (prod) and `com.dev.bitchord` (dev). Spotify uses these
   to validate requests. If the dashboard asks for a signing fingerprint for App
   Remote, use the release key's SHA-1
   `87:A1:18:71:F9:DD:34:A7:90:DB:DD:21:87:FA:D8:56:D0:AD:0A:83`.

> Spotify's current Development Mode rules (2026) require a Premium account,
> allow only a small number of test users per Client ID, and restrict which
> endpoints are available. A Client ID in Development Mode is suitable for
> personal testing, not for a public release. Check the
> [developer access update](https://developer.spotify.com/blog/2026-02-06-update-on-developer-access-and-platform-security)
> before distributing a build.

## 2. Local builds

Create `local.properties` in the repository root (it is gitignored):

```properties
SPOTIFY_CLIENT_ID=your-client-id-here
SPOTIFY_REDIRECT_URI=com.music.bitchord.spotify://callback
```

The redirect URI line is optional when using the default above.

## 3. GitHub Actions builds

Add two repository secrets under **Settings → Secrets and variables → Actions**:

| Secret | Value |
| --- | --- |
| `SPOTIFY_CLIENT_ID` | The Client ID from your dashboard app. |
| `SPOTIFY_REDIRECT_URI` | Optional; defaults to `com.music.bitchord.spotify://callback`. |

The Android, Check and TV workflows write these into `local.properties` before
Gradle runs.

The release workflow also signs the APK with the project release key. Its four
secrets are:

| Secret | Value |
| --- | --- |
| `KEYSTORE_BASE64` | Base64 of the generated `bitchord-release.jks`. |
| `KEYSTORE_PASSWORD` | Keystore password. |
| `KEY_ALIAS` | Release key alias (`bitchord` for the generated key). |
| `KEY_PASSWORD` | Private-key password. |

The generated certificate fingerprint is
`65:8F:EF:05:82:BF:5E:EB:96:0B:9A:5D:8A:1E:B5:43:F6:71:B3:C9:4B:D1:6C:6B:2F:E0:90:4B:E1:EA:18:76`.
Keep this key safe: replacing it changes the signing identity, so existing
installs cannot update in place. The keystore and `keystore.properties` remain
gitignored and are only injected into CI from these secrets.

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
and is never used for playback. Private Spotify endpoints, shared "keymaster"
client IDs, patched streaming libraries and the private GraphQL/Pathfinder API
are deliberately absent. If no supported device is available, the player shows
that state instead of pretending a track is playing locally.

Spotify Canvas also has no public API. The old `sp_dc` cookie path has been
removed; BitChord's own animated artwork player and the Apple/Tidal/community
motion-art providers remain unchanged.
