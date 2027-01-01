# Vynkor Orb

The Android app of [Vynkor](https://vynkor.win), an assistant that runs on your
own computer. The app lets you talk to it from anywhere and lends it the
phone's abilities: location, notifications, microphone, camera, calendar and
more, each one only after you allow it.

[Website](https://vynkor.win) ·
[What's new](https://vynkor.win/changelog) ·
[FAQ](https://vynkor.win/faq) ·
[Privacy](https://vynkor.win/privacy) ·
[Report a problem](https://github.com/vynkor-core/vynkor-client-android/issues)

**Download:** [vynkor-orb.apk](https://dl.vynkor.win/android/latest/vynkor-orb.apk)
(arm64, nearly every phone since 2017) or the
[universal APK](https://dl.vynkor.win/android/latest/vynkor-orb-universal.apk);
[checksums](https://dl.vynkor.win/android/latest/SHA256SUMS). Android 8.0
(API 26) or newer. Not on Google Play: allow your browser to install apps when
Android asks. Since 0.1.1 the app updates itself.

The application id is `win.vynkor.app`. Kotlin code keeps the
`dev.vynkor.agent` namespace: the UniFFI bindings and R8 rules are tied to it.
Builds made before 22 December 2026 were `dev.vynkor.agent`; Android treats
them as another app, so pair again and move chats with Settings → Data.

## How it fits together

The phone is a remote device of the Vynkor kernel on the computer: its
capabilities register there as `{device_id}.{cap}` and are called over an
encrypted WebSocket, directly in the local network or through
`relay.vynkor.win`. Design notes live in the kernel repo:
`docs/ANDROID_DEVICE_AGENT.md` and `docs/ANDROID_DEVICE_AGENT_RUST_CORE.md`;
build notes are in [docs/D14_IMPLEMENTATION_NOTES.md](docs/D14_IMPLEMENTATION_NOTES.md).

## Layout

```
rust/   the protocol engine (vynkor-agent-core): framing, frame-MAC, WS client,
        registration, per-capability routing. Pure protocol — no Android APIs.
app/    the Kotlin/Gradle Android app: foreground service, capability providers
        (BatteryManager, LocationManager, ClipboardManager, ContactsContract,
        AudioRecord/AudioTrack), NotificationListenerService, onboarding UI.
```

Rust = protocol, Kotlin = device I/O, UniFFI is the boundary. The core reuses
`vynkor-wire` 0.0.8 (wire protocol 1.10) verbatim — no reimplemented crypto.

## Build

Prereqs: Rust + Android targets, NDK, cargo-ndk, Android SDK (see
`docs/D14_IMPLEMENTATION_NOTES.md` §Tooling).

```bash
# Rust core: host-side unit tests
cd rust && cargo test && cargo clippy --all-targets -- -D warnings

# Android APK (builds the .so via cargo-ndk + generates UniFFI bindings)
export ANDROID_HOME=$HOME/Android/Sdk   # unset ANDROID_SDK_ROOT if it differs
./gradlew :app:assembleDebug
# → app/build/outputs/apk/debug/

# Kotlin unit tests
./gradlew :app:testDebugUnitTest

# Release APK: minified, one per ABI plus a universal one
export VYNKOR_RELEASE_STORE=/path/to/release.keystore VYNKOR_RELEASE_STORE_PASS=…
export VYNKOR_RELEASE_KEY_ALIAS=… VYNKOR_RELEASE_KEY_PASS=…
./gradlew :app:assembleRelease
# → app/build/outputs/apk/release/
```

## Release

`source ~/keys/vynkor/signing.env` (the maintainer's key, never in git), raise
`versionCode` and `versionName`, run `:app:assembleRelease`, then
`scripts/publish-r2.sh` with the `R2_*` variables
([where they are kept](docs/PUBLISHING.md)). It refuses APKs signed with
another key and versions already published. Losing the key means installed apps
can never be updated: keep a copy off the machine.

Without the variables the build falls back to the debug key; such a build and a
published one cannot update each other.

Installed apps update themselves: twice a day while in use they read
`android/latest.json`, download the APK for their processor on an unmetered
network, check its SHA-256, version and certificate, and install it when the
user taps Install. **Settings → About** has the manual check and the switch.
A higher `versionCode` is what makes a release an update.

The speech models (about 40 MB per group of languages) are not in the APK. The
app downloads the one for the chosen language on the first dictation. It learns
what exists from `android/stt/v10/models.json`, so a new language needs no app
update; `scripts/publish-stt-model.sh` makes that list and uploads the models
([steps](docs/PUBLISHING.md)).

To try updates on an emulator, build two debug APKs with
`-PupdateUrl=http://10.0.2.2:PORT/latest.json`, the newer one with
`-PtestVersionCode=N`, and serve the newer one with a manifest.

Lessons from the first releases:

- Download the published APKs back, compare them with `SHA256SUMS`, and install
  the new version over the previous published one.
- An upload is about 470 MB. If it stops halfway, run the script again: it
  finishes a partial upload of the same files.
- In scripts with `pipefail`, `grep -q` on a long output exits early and the
  whole pipe reads as a failure. It made the script refuse a good APK.
- "Package appears to be invalid" can mean a damaged download: on Android 13 a
  few changed bytes give this message, a wrong CPU gives "isn't compatible".
  Compare the checksum first, then try the universal APK.
- Moving a phone from a debug build to a release one deletes its data. Export
  the chats first (**Settings → Data**); a restore replaces what is there.

Run the release build on a phone before shipping it: R8 has broken what debug
builds never showed (the JNA bridge needs the rules in `app/proguard-rules.pro`).

## Run against a host

1. Host kernel with `jwt_secret` (≥32 bytes), `bind: 0.0.0.0` and the WS port
   open in the host firewall (UFW gotcha — see implementation notes). TLS
   (`tls_cert_path`/`tls_key_path`) is recommended: the pairing link carries
   the served cert and the app pins exactly that cert, so the host's LAN IP may
   change (DHCP) without breaking TLS.
2. Pair — issues a per-device credential and prints a QR + `vynkor://pair` link:
   ```bash
   vyn device --config <host-config> connect --device my-phone \
     --permissions "PERMISSION_IPC_SEND,PERMISSION_EVENT_PUBLISH,PERMISSION_AUDIO_STREAM" \
     --ipc-targets kernel --ttl-seconds 2592000
   ```
   Scan the QR in the app (Settings → Computers → Scan QR) or open the link on the
   phone — over USB: `adb shell am start -a android.intent.action.VIEW -d '<link>'`.
   Re-pairing the same host+device updates the existing profile in place.
3. Android 17: allow **Nearby devices** (local network) when asked — without
   it the LAN connection is silently dropped; the app then says so instead of
   a bare timeout.
4. Verify: `adb logcat -s vynkor` shows `registered on host plugin_id=my-phone`;
   `vyn devices` lists `my-phone online` with its capabilities.

## Chat: agent or model

The subtitle under the chat title is where messages go; tap the toolbar to
switch:

* **Agent** (default) — the host `agent` plugin (`goal_start`): it plans,
  calls tools through the kernel and answers. Tools marked
  `requires_confirmation` pause the goal; the app asks you and resumes it
  (`goal_resume`). The goal is the last user message; earlier turns and
  project files go in as `context`.
* **Model** — a bare `ai.chat_completion` with the chosen model.
  Models listed by the host are sent by id; the host resolves the key.

Either way, and with Vynkor AI too, every message tells the assistant what this
phone can do (`PhoneTools`): flashlight, calls, SMS, contacts, calendar, apps,
sound, brightness and the rest, limited to what you allowed under
**Settings → Capabilities**. The model may call these; what is not allowed is
named, so it can say where to allow it. An SMS or a call still waits for your
tap on the phone. The agent needs the `agent` plugin 0.1.10 or newer for this.

Under an answer are the plugins it came from (`PluginsUsed`); a tap shows what
each one did. Only the names of the calls are kept, not their arguments.

## Voice

Dictation and reading aloud work on the phone by default: an offline speech
model ([tinyasr](speech/README.md), more than 70 languages, one at a time) and
Android's own voice. **Settings → Voice** picks the language and can hand either
job to a provider with your own key:

Settings, Voice offers five voices that run on the phone as well: four of
[Supertonic 3](https://huggingface.co/Supertone/supertonic-3) (31 languages, one
download of 124 MB) and a Russian one of [Piper](https://huggingface.co/rhasspy/piper-voices)
(64 MB). They need a 64-bit phone; what they cannot read, Android's voice reads.

| provider | recognition | reading aloud |
|---|---|---|
| DeepSeek | yes | yes, no Russian (the phone reads it instead) |
| OpenAI | `gpt-transcribe` | no: its speech models shut down on 2027-01-06 |
| Groq | `whisper-large-v3-turbo` | English only (the phone reads Russian) |
| ElevenLabs | `scribe_v3` | `eleven_multilingual_v2`, needs a voice ID |
| Own server | any OpenAI-compatible `/audio/transcriptions` | `/audio/speech` |

Requests go straight from the phone to the provider. The key is encrypted with
an Android Keystore key and is left out of backups and diagnostics. If
recognition at the provider fails, the on-device model reads the same
recording, so nothing said is lost.

## Capabilities

| cap | direction | provider |
|---|---|---|
| `{id}.battery` | host→device request + push | `BatteryManager` |
| `{id}.geo` | request + device→host push | `FusedLocationProvider`/`LocationManager` |
| `{id}.notifications` | device→host event | `NotificationListenerService` |
| `{id}.clipboard` | both | `ClipboardManager` |
| `{id}.contacts` | host→device request | `ContactsContract` |
| `{id}.mic` | device→host stream | `AudioRecord` → host STT (PCM v1) |
| `{id}.speaker` | host→device stream | `AudioTrack` (PCM v1) |
| `{id}.chat` | device→host requests | AI chat via the host's `ai` plugin |
| `{id}.device` | host→device request | model/locale/screen facts |
| `{id}.wifi` | host→device request | state + scan results |
| `{id}.bluetooth` | host→device request | state + paired devices |
| `{id}.dnd` | host→device get/set | zen mode (policy access) |
| `{id}.ringer` | host→device get/set | normal/silent/vibrate |
| `{id}.brightness` | host→device get/set | Settings.System (WRITE_SETTINGS) |
| `{id}.flashlight` | host→device on/off/toggle | CameraManager torch |
| `{id}.launcher` | host→device list/open | PackageManager |
| `{id}.sms` | host→device inbox search; `send` needs an on-phone tap | Telephony.Sms (READ_SMS), SmsManager (SEND_SMS) |
| `{id}.calls` | host→device call log; `dial` needs an on-phone tap | CallLog (READ_CALL_LOG), TelecomManager (CALL_PHONE) |
| `{id}.calendar` | host→device read/add | CalendarContract |

Request/response schemas, limits and permission mapping for every capability:
[docs/HOST_CAPABILITIES_PROTOCOL.md](docs/HOST_CAPABILITIES_PROTOCOL.md).
Kernel-side work required for the next product milestones (CLI-free pairing,
per-device keys, chat streaming, assistant sessions):
[docs/CLIENT_DRIVEN_KERNEL_TASKS.md](docs/CLIENT_DRIVEN_KERNEL_TASKS.md).
Approval-gated SMS/calls, chat lifecycle fixes and what is next:
[docs/D14_UX_AND_PHONE_ACTIONS.md](docs/D14_UX_AND_PHONE_ACTIONS.md).
Sensitive grants (SMS/calls/calendar/nearby-devices/brightness/DND) are never
requested at service start — they are opt-in per capability from
**Settings → Capabilities**, and each provider re-checks its grant on every call.

## Chats & projects

Chats can be grouped into **projects** from the chat history: create one with
`+` next to Projects, tap a project to open its chats, long-press it for
**Project files…** / rename / delete (deleting keeps the chats and moves them
out of the project). Long-press a chat, or use ⋮ in an open one, to pin,
rename, duplicate, move, export or delete it.

**Project files** are per-project context folders: files added there are
copied into app-private storage and their text contents (bounded) are injected
into every AI request made from that project's chats. **Attachments** work the
same way for single messages: photo/video via the system picker, camera
capture, any file via the document picker; images render as thumbnails in the
bubble and everything is described to the AI in an injected system block.
Backups (Settings → Data) carry chat/attachment *metadata* only — file bytes
stay on the device.

## Home

* **The orb** holds a voice conversation on Home itself: it listens until you
  pause, sends the question, shows the answer as it arrives and reads it
  aloud. Tap it to stop any of these. The conversation is an ordinary chat and
  can be continued in Chats.
* **Suggestions** come from what the computer can do. The app asks the kernel
  for its plugins (`list_plugins`, needs the `plugins.view` grant) and offers a
  question about mail only when a plugin can read mail. They follow the time of
  day.
* **Today** lists the rest of the day from the phone's calendar, if you allow
  it. The list is only drawn on the screen, not sent anywhere.

## Without a computer

Signing in to a Vynkor account adds **Vynkor AI** next to the computers. It
answers straight from vynkor.win (`/v1/chat/completions`, streamed) and spends
the account's credits. Voice, chats, projects and backups work as usual, but it
reaches only this phone: the computer, its files and plugins need a connection.
What the assistant reads on the phone for an answer (an SMS, a contact) goes to
Vynkor AI with the question.
Choosing it stops the connection to the computer; choosing the computer brings
it back. A cloud server of your own is made and paired at `vynkor.win/server`;
the account screen shows its state and links there.

**Settings → Vynkor Account** shows the plan, credits, spending for 14 days,
the latest requests, top-ups and signed-in devices. Payment opens in the
browser.

## Quick access

* **Home-screen widgets** in the app's accent colour, light and dark: Status
  (computer, connection, power button), Voice (the Home orb, down to 1×1),
  Ask (type, photo or voice) and Panel (status plus chat, voice, camera).
  Actions wait for the app lock.
* Quick Settings tile “Vynkor Orb” — one-tap start/stop of the agent.
* Long-press launcher icon → *New chat* shortcut.
* Share-to-app: text shared from other apps lands in the composer.

## App lock

Off by default. Enabled in **Settings → Security**, it then requires
fingerprint (device PIN as fallback) on cold start before the agent UI is
reachable — it holds host credentials and device data.
Returning after ≥ 5 minutes in background re-locks the app. Devices with no
enrolled authenticator pass through; cancelling the prompt closes the app.
While locked, content is hidden from screenshots/recents (`FLAG_SECURE`).

## Diagnostics

The **Service** screen (long-press the version in Settings → About) shows a
live report — app/device facts, active
host (URL, device id; secrets appear only as "set (N chars)", never their
values), agent connection state, permission grants and the last in-app
events — with **Share the report** to attach it to a bug report. The event
ring buffer is process-local: nothing persists or leaves the phone unless
you share it.

TLS: when a pairing payload carries `cert_pem` for a `wss://` host, the
connection trusts *only* that certificate (rustls root pinning in the Rust
core) — self-signed hosts work without disabling verification.

## Live status & telemetry

The foreground notification mirrors the connection state
(Connecting… / Connected to `<host>` / Reconnecting…). Its detail level is
configurable on the same **Service** screen: *Detailed* (status line
+ New chat/Disconnect actions), *Minimal* (title only), or *Hidden*
(silent IMPORTANCE_MIN channel — collapsed to the bottom section, the least
intrusive a foreground-service notice can legally be). Settings, Home and
an open chat say why the computer does not answer and offer **Retry**;
Settings can also stop trying. Battery level and charging
transitions are pushed to the host as `battery_status` events (debounced:
snapshot on connect, Δlevel ≥ 5 %, charging flip) — no polling needed.

## License

Our code is licensed under either of [Apache-2.0](LICENSE-APACHE) or
[MIT](LICENSE-MIT), at your option, except `speech/`. That is the speech
recognition library, [GPL-3.0-or-later](speech/LICENSE), and it is part of every
APK: **a built app is distributed under GPL-3.0**, and its sources are this
repository at the release's tag. The downloaded speech models are GPL-3.0 as
well. The voices run on a library downloaded with
the first of them, [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)
(Apache-2.0, with eSpeak NG, GPL-3.0, inside); their own terms are in
[voice_licenses.txt](scripts/voice_licenses.txt), and Supertonic's restrict some uses. The bundled fonts, Onest and Unbounded, are under the
[SIL Open Font License](licenses).
