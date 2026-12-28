# Speech recognition library

`libvynkor_speech.so`: [tinyasr](https://github.com/dkaraush/tinyasr) for the app's dictation.

- `tinyasr/` is an unchanged copy of the library's sources (`src`, `include`, `Cargo.toml`, `LICENSE`)
  at commit `39021c5372df3d311c9968583c60331e03ab097b`. The release on crates.io (0.1.0) is older.
- `src/lib.rs` exports its C interface and adds a session with a clock.
- The models come from [TelegramMessenger/TinyASR](https://huggingface.co/TelegramMessenger/TinyASR);
  the app downloads the one for the chosen language (`scripts/publish-stt-model.sh`).

License: **GPL-3.0-or-later**, unlike the rest of this repository. An APK contains this library, so
a built APK is distributed under GPL-3.0, with its sources open. Voice detection is
[Silero VAD](https://github.com/snakers4/silero-vad) (MIT).
