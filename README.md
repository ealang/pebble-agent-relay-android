# Agent Relay for Pebble

Android companion app for sending voice messages to a single AI agent via Telegram.

The same app supports both [Index](https://repebble.com/index) and Pebble:
- **Index**: Choose **Transcription** to forward Pebble text, or **Recording** to
  send M4A audio to OpenAI for transcription. With **Both**, supplied text takes
  priority. Use the default multipart format, not JSON.
- **Pebble**: With the matching webhook-based [watchapp](https://github.com/ealang/pebble-agent-relay-watchapp),
  copy the local webhook URL and bearer header into the watchapp settings. The
  streaming watchapp uses the companion's live OpenAI transcription and displays
  text as you speak.

This branch no longer accepts the older PebbleKit delivery protocol. Use a matching
watchapp and companion build. The live preview needs internet access; the
watch must stay connected to the phone through submission.

While recording, Android buffers the original watch audio in private temporary
storage. Select queues the completed transcript. If the live connection fails
or no final result arrives within 10 seconds of Select, Android queues the
whole recording instead, **not** the partial preview. The file model transcribes
it when connectivity permits. Cancel discards the recording. Unsubmitted audio
is not recovered after a process restart. Long watch recordings stay in one queue
item. Android uploads them in parts of at most 24 MB of PCM and combines the
transcripts in order before delivery. A failed part retries or parks the whole
recording, never just the unprocessed tail.

**Sent** means the phone accepted the message, not that Telegram delivered it.
A watchapp without the offline indicator may show a frozen or blank preview
while audio continues to reach the phone.

Download the [latest release](https://github.com/ealang/pebble-agent-relay-android/releases).

## Using it

The app walks you through connecting to Telegram and choosing the chat to
deliver to. The *Server* tab switches on the private `127.0.0.1`
endpoint that both the watchapp and the Index voice action use, and shows its
port and token. The *Transcription* tab holds the optional OpenAI key and
separate live and file model settings. Text-only messages need no OpenAI key.

The webhook acknowledges receipt once the message is stored on the phone.
Recording-only messages stay in the same queue as text. The worker saves
the transcript before removing the audio and handing text to Telegram.
If transcription succeeds without usable text, the worker logs “skipped — no
speech” and discards the recording without counting it as sent or failed.
Temporary errors hold the queue in order. Failed recordings (for example,
a missing key) stay on the phone until retried or discarded in **Debug log**.
Once saved, a transcript is reused on delivery retries.

Long messages are split at Telegram's 4,096-character limit, preferably
between sentences or words. Only the final part carries the signature.
The worker waits for confirmation before sending each subsequent part.
It keeps the original chat and signature across retries and restarts, and
counts the whole message once after the last part is confirmed.

## Local recording dataset (dev branch only)

Recording dumps are available in both debug and release builds of `dev`.

In **Transcription → Recording dumps**, choose a local folder, then enable
**Save recordings**. It starts off, and choosing a new folder turns it off.
The folder contains readable audio and UTF-8 transcripts; use a private,
non-synced location. Delete the exported files yourself when finished.

Each directory starts with Unix milliseconds and contains `transcript.txt`
(before any Telegram signature) and one original recording:

- `<time>_pebble_openai-live/recording.wav`: the watch's unmodified 16 kHz
  mono PCM16LE samples wrapped in WAV, before resampling.
- `<time>_pebble_openai-file/recording.wav`: the same format when a watch
  recording needed deferred file transcription.
- `<time>_index_openai-file/recording.m4a`: Index **Recording** with the
  file transcription result.
- `<time>_index_pebble/recording.m4a`: Index **Both** with the supplied text.
  Neither Index option re-encodes the M4A.

Only paired results are exported. Text-only messages and cancelled recordings
do not create samples. Exports are best-effort, separate from delivery;
check **Debug log** for failures. This does not provide offline recovery.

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
