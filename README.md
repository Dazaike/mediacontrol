<p align="center">
  <img src="docs/icon.svg" width="96" height="96" alt="MediaControl app icon" />
</p>

# MediaControl

Your phone is in your pocket. You would like to skip a song. Apparently this is a challenge
for modern civilisation, so we built a Wear OS remote for it.

The watch plays nothing. It controls whatever the phone is playing. That is the entire job,
and it does not need an account, a subscription, or an AI.

## What it does

`zero-fluff`

- **Now Playing:** album art, transport controls, and a progress bar. Hold, then drag to seek.
  Turn the bezel for volume.
- **Swipe up** for the queue (first 50 tracks, tap one to jump to it). **Swipe down** for lyrics.
- **Swipe right** for the player's own buttons: favourite, shuffle, and whatever else it
  admits to having.
- **Swipe left** for volume, queue, apps, settings, and earbud modes.
- **Players:** a list you build yourself from the media apps on your phone. We stopped
  guessing which ones you like. You have questionable taste.
- **Lyrics:** word-synced or line-synced where a provider has them, plain text where it
  does not.
- **Soundcore earbuds:** noise canceling, transparency, and normal, sent straight over
  Bluetooth. Tuned for Space One and P31i. Other models get a legacy command and our
  best wishes.
- **Tile and complication,** for people who consider opening an app too much cardio.
- **Stay open** and **Auto-start music.** Both off until you ask. Consent is a feature.

## Install

`idiot-proof`

You need a Wear OS watch (Android 11 / API 30 or newer) paired to a phone (Android 8 or
newer). Grab both APKs from the
[latest release](https://github.com/Dazaike/mediacontrol/releases/latest). Yes, both. A
remote with nothing on the other end is a bracelet.

```sh
adb -s <phone-serial> install -r mediacontrol-phone-<version>.apk
adb -s <watch-serial> install -r mediacontrol-watch-<version>.apk
adb -s <watch-serial> shell cmd package compile -m speed -f com.mediacontrol.remote
```

The third line compiles the watch app ahead of time. Skip it and then tell us it lags.

Then, on the phone, open **Media Remote Companion**:

1. **Enable notification access.** This is how Android lets it see your playback. Without
   it, the watch has nothing to show you and will say so.
2. **Grant Bluetooth access.** Required for earbud controls.

Now open the watch app. Done.

`signature mismatch`: these APKs are debug-signed. Android will not update across signing
keys, so switching between your own build and ours means uninstalling first. That is
Android being correct. Annoying, but correct.

## When it breaks

`check yourself first`

- **"Nothing playing on phone" while music is playing:** notification access is off. We
  told you.
- **Watch looks stale:** close the watch app, open it again. That asks the phone for a
  fresh copy.
- **Phone and watch behaving strangely together:** they are on different versions. Update
  both.
- **It lags:** you installed a debug build. Stop that.

## Building

Bring JDK 17 and the Android SDK (compile SDK 35).

```sh
./gradlew :app:assembleRelease :phone:assembleRelease :core:assembleDebug test
```

```sh
adb -s <phone-serial> install -r phone/build/outputs/apk/release/phone-release.apk
adb -s <watch-serial> install -r app/build/outputs/apk/release/app-release.apk
adb -s <watch-serial> shell cmd package compile -m speed -f com.mediacontrol.remote
```

Before you touch the watch UI, read [`docs/watch-performance.md`](docs/watch-performance.md).
Every rule in it was paid for in dropped frames. You are not the exception.

## Modules

| Module | minSdk | Job |
|---|---|---|
| `app` | 30 | The watch. Kotlin and Compose for Wear OS Material 3. Never plays media. |
| `phone` | 26 | The companion. Watches `MediaSession`s, relays state, obeys commands. |
| `core` | 26 | What both of them share: session discovery, wire protocol, lyrics, earbud frames. |

## Architecture

`for the three of you who read this part`

- **Transport:** the Wearable Data Layer (`DataClient` / `MessageClient`) and nothing else.
  The wire format lives in `core`'s relay protocol.
- **Subscription:** the phone relays after the watch asks, and stops when the watch app and
  its media controls are both gone. Uninvited background chatter is for other apps.
- **One source of truth:** the phone. The watch never reads its own local media sessions.
- **Lyrics:** the phone, the only module with `INTERNET`, scrapes LRC.red, BetterLyrics,
  LyricsPlus, LRCLIB, KuGou or Genius, converts the result to one model, and ships it to
  the watch as a gzip Asset on `/lyrics`. Live position follows on `/lyrics-sync` about
  every 1.5 s while the lyrics are open. `Auto` prefers word-synced, then line-synced, then
  Genius plain text. Pick a provider yourself and it gets no fallback. You chose this.
- **Player controls:** the session's `PlaybackState` custom actions are mirrored on
  `/media-actions`. A tap sends `action|<id>` back.
- **Stay open:** ambient mode keeps the player up, dimmed, after your wrist drops, then
  steps aside when the time you chose runs out.

Release history, including every mistake we have since corrected, is in
[`CHANGELOG.md`](CHANGELOG.md).
