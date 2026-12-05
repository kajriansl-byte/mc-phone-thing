# MinePhone 0.1.0 (Fabric, Minecraft 1.21.11, client only)

## Status: read this first
* **The mod has not been compiled or run in Minecraft.** No jar is included.
  `PhoneCore.java` (phone and apps) compiles and is tested on plain JDK 21.
  `MinePhoneClient.java` (the Minecraft connection) was checked by hand against the 1.21.11 Yarn
  names, but never compiled. The first build may show errors.
* **Not tested:** Lunar Client, real microphone/speakers, music playback through speakers,
  the real AI API, the YouTube API.
* The server was tested locally with two phones: contacts, presence, direct and group messages,
  call ringing/accept/hang up, AI streaming (against a stand-in AI service).
  Voice audio itself and online chess were not tested end to end.

## Build the jar
**On your computer:** install a JDK (25 is a safe choice for current Gradle), unzip, then run in this folder
`./gradlew build` (Windows: `gradlew.bat build`). Use `build/libs/minephone-0.1.0.jar`
(not the `-sources` one). The first build downloads Minecraft and takes several minutes.

**Without installing anything:** put the folder's contents in a new GitHub repository (include the
hidden `.github` folder). Open Actions, wait for "build", and download `minephone-jar`.

If the build fails, copy the whole error back to me.

## Install in Lunar Client
1. In the Lunar launcher choose version 1.21.11 with the **Fabric** add-on.
2. Open the **Mods** panel for that version and drag `minephone-0.1.0.jar` into it.
   The Fabric add-on includes Fabric API.
3. Launch, join a world or server, press **P**.

Guide: https://lunarclient.com/news/how-to-add-your-own-mods-to-lunar-client
If P is taken by another Lunar mod, rebind "Open phone" in Controls. If it does not load in Lunar,
try plain Fabric Loader + Fabric API to see whether the problem is Lunar or the mod.
Some servers restrict mods (games or overlays), so check their rules.

## Using the phone
* Swipe up (drag with the mouse) or click the bottom of the lock screen to unlock.
* Bar at the bottom: home. Drag down from the top: notifications.
* Hold an icon to arrange: drag onto another to make a folder, to a side edge to change page.
  While arranging, open a folder and click an app to take it out.
* P or Escape closes. While typing in a box, P types a letter.
* Dash: arrows/WASD or swipe. Blocks: drag a piece onto the grid.
* Files: `config/minephone/music` (WAV, OGG, AIFF; name them `Artist - Title.ogg`; cover art
  `Artist - Title.png`) and `config/minephone/wallpapers` (PNG, JPG).
* Everything is saved in `config/minephone/state.json`. It holds your account secret: do not share it.
  Losing it means losing your username on that server.

## Server (needed for messages, calls, online chess, AI, in-phone YouTube search)
You supply: a host, and optionally the API keys. Everyone who talks to each other uses the same server.

    cd backend
    INVITE_CODE=pick-something node server.js      # Node 22+, no npm install

| Variable | Purpose |
|---|---|
| `PORT`, `HOST`, `DATA_FILE` | defaults 8787, 0.0.0.0, data.json |
| `INVITE_CODE` | strongly recommended: only people with the code can sign up |
| `ANTHROPIC_API_KEY` | AI app (paid account at console.anthropic.com) |
| `AI_MODEL`, `AI_DAILY_LIMIT` | default claude-haiku-5-5, 50 questions per user per day |
| `YOUTUBE_API_KEY` | search, popular, playlist import (Google Cloud, YouTube Data API v3, has a daily quota) |

For internet use it needs TLS: the mod only accepts `wss://` (or `ws://localhost`). Use a host that
provides HTTPS (the `Dockerfile` works on container hosts; keep `/data` on a persistent disk) or a
reverse proxy such as Caddy in front of port 8787. Never put API keys in the mod.

In the phone: Settings, enter `wss://your-host`, a username and the invite code, then Save and connect.
Both people add each other in Contacts before they can message, call or play.

## What differs from your request
* **Two Java files**, not one, so the phone could be tested without Minecraft.
* **Calls are not WebRTC.** 8 kHz voice is relayed through your server. Expect phone quality and some
  delay. No echo cancellation: use headphones. macOS may block the microphone for the launcher.
* **Privacy:** no end-to-end encryption. The server owner can read messages (and could record calls).
  Usernames are first come, first served and are not verified against Minecraft accounts.
* **Hand:** a blocky hand drawn on screen, not a 3D item in your character's hand.
* **Music:** no Spotify, Apple Music or MP3. YouTube playlist import shows titles and thumbnails, and
  each song opens in your browser, so it does not auto-advance. M3U links work only for direct
  HTTPS WAV/AIFF/AU files. Local files keep playing with the phone closed.
* **YouTube/TikTok:** video and audio play in your web browser, not inside the phone. TikTok browsing
  and search are also in the browser.
* **App Store:** apps are built into the mod; install/remove shows or hides them. Updates arrive with a
  new mod jar. Nothing is downloaded or executed.
* **Battery** is decorative; **signal bars** show the server connection.
* No unread badges; emoji may not display. Closing the phone pauses games against the computer.

## Tests
    GSON=/path/to/gson.jar sh tests/run.sh
