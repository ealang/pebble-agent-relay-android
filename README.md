# Agent Relay for Pebble

Android companion app for sending voice messages to a single AI agent via Telegram.

The same app supports both [Index](https://repebble.com/index) and Pebble:
- **Index**: Choose **Transcription** to forward Pebble text, or **Recording** to
  send M4A audio to OpenAI for transcription. With **Both**, supplied text takes
  priority. Use the default multipart format, not JSON.
- **Pebble**: [watchapp](https://apps.repebble.com/69bcd8669ec641129e098dd3). It talks to
  the same local server: paste the server's token into the watchapp's settings. On watches
  that can stream their microphone the app transcribes the audio itself, with your own
  OpenAI API key, and the watch shows the text as you speak.

Messages are buffered in case the phone is offline.

Download the [latest release](https://github.com/ealang/pebble-agent-relay-android/releases).

## Using it

The app walks you through connecting to Telegram and choosing the chat to
deliver to. The *Webhook* tab switches on the private `127.0.0.1`
endpoint that both the watchapp and the Index voice action use, and shows its
port and token. The *Transcription* tab holds the optional OpenAI key and
separate live and file model settings. Text-only messages need no OpenAI key.

The webhook acknowledges receipt once the message is stored on the phone.
Recording-only messages stay in the same queue as text. The worker saves
the transcript before removing the audio and handing text to Telegram.
Temporary errors hold the queue in order. Failed recordings (for example,
a missing key) stay on the phone until retried or discarded in **Debug log**.
Once saved, a transcript is reused on delivery retries.

## Building

Standard Android Gradle project; Android Studio opens it as is.

- `compileSdk 37`, `minSdk 26`. A first build downloads any missing SDK
  platform and build-tools itself (not in `--offline` mode).
- **TDLib** is built from source at a pinned commit by
  `scripts/build-tdlib.sh` into the gitignored `app/src/main/jniLibs/`.
  No prebuilt binaries are committed or downloaded. It takes a while; the
  script's header lists the knobs (ABIs, NDK, commit).
- **Telegram API credentials** are baked in at build time from
  `local.properties` (gitignored) or the environment:

  ```properties
  TELEGRAM_API_ID=12345
  TELEGRAM_API_HASH=0123456789abcdef0123456789abcdef
  ```

  Get your own pair at <https://my.telegram.org> → *API development
  tools*. They identify the application, not an account, and every install
  of a given build shares them. Without them the build still succeeds and
  the app tells you it has no credentials.

Debug build (signed with your debug key, installable straight away):

```bash
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
```

Optional `local.properties` knobs for development: `DEV_ABIS=arm64-v8a`
packs only that ABI into debug builds (saves ~70 MB per install);
`DEBUG_KEYSTORE=/path/to/debug.keystore` pins the debug signing key so a
rebuilt machine still installs over the phone's copy.

Release build (unsigned, split per ABI, plus the Play bundle):

```bash
./gradlew assembleRelease bundleRelease
```
