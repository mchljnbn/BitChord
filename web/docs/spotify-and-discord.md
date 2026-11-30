# Discord (integration 2)

This web tree keeps historical design context only. The Android fork uses official OAuth/PKCE with Spotify's Web API and App Remote; it does not implement a web Spotify client.

`extension/lib/discord.ts`, behind the build flag `DISCORD_PRESENCE`.

- **The flag.** On for the site's zips. A Web Store build (`BITCHORD_STORE_BUILD=1`) leaves it out unless `DISCORD_PRESENCE=1`. Without it there's no `scripting` permission, no discord.com optional permission, no connect page, and no `discord` capability.
- **Connecting.**
  - "Connect Discord" (the app's Extension page or the popup) opens `discord.html`.
  - Its button asks for `https://discord.com/*`.
  - It then reads the token from a discord.com tab, opening one if needed, with `DiscordLoginScreen`'s iframe trick in the page's own world. It polls for up to two minutes, which covers signing in from scratch.
  - Discord is asked who the token belongs to (`users/@me`), and the token is kept in `storage.local`. The page never sees it.
- **The gateway** is a port of Kizzy's `DiscordWebSocket`:
  - connect, pump, and back off from 1 s doubling to 60 s;
  - a heartbeat watchdog;
  - resume with replay of the last presence;
  - no resend of a presence the session already has;
  - close code 4004 ends retries.
- **Identity.** It identifies as Discord's **web** client (`browser: Chrome`/`Firefox`), not Android or desktop, since the socket carries the browser's own User-Agent.
- **Keeping the worker awake.** While the socket is up, an extension API call every 20 s keeps the MV3 worker from sleeping (Chrome 116+ also counts socket traffic).
- **The card** is `DiscordRPC.updateSong`:
  - details are the title (with a `[1.25x]` rate tag), state is the artist;
  - timestamps have the rate divided out;
  - the two buttons support `{song_name}`, `{artist_name}` and `{album_name}`;
  - artwork goes through Discord's external-assets mirror, keeping the raw URL if that fails;
  - `application_id` is set whenever there are buttons.
- **When it publishes** (`app/src/playback/discordPresence.ts`, the moments `PlaybackService` uses):
  - a track change, a resume, a seek, or an options change publishes;
  - a pause clears the card;
  - buffering and the gap between tracks are ignored.
- **When it stops.** When the last BitChord page has been gone for 30 s, the card is cleared and the socket closed. A cleared card with nothing new for 5 minutes closes the socket too.
- **Options** are kept in the app (Extension page → Discord): activity type, name, status, lead with the song, and the two buttons with their text. A one-line warning says the token use is against Discord's terms.

## Verified

- **Discord gateway, against a local stand-in gateway:**
  - identify;
  - the activity payload;
  - no duplicate push;
  - heartbeats acknowledged;
  - RECONNECT resumes and replays;
  - a dropped socket heals and replays;
  - clear and close.

## Not done or not verified

- **Discord against the real gateway:** connecting needs the user's own click and account.
