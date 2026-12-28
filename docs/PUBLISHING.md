# Publishing to dl.vynkor.win

APKs and speech models are files in the Cloudflare R2 bucket `vynkor-plugins`,
which `https://dl.vynkor.win` serves to everybody. Plugins and the desktop app
use the same bucket under other paths.

## Keys

| Variable | What it is |
|---|---|
| `R2_ACCOUNT_ID` | Cloudflare account, part of the endpoint address |
| `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY` | R2 API token with write access to the bucket |
| `R2_BUCKET` | `vynkor-plugins` |
| `PUBLIC_BASE_URL` | `https://dl.vynkor.win` |

- **On the maintainer's machine** they are in `.env` of the neighbouring
  `vynkor-plugins` checkout (`../vynkor-plugins/.env`, mode 600, in that
  repository's `.gitignore`). This is the copy to use here.
- **In GitHub** `vynkor-desktop` has them as repository secrets; `vynkor-plugins`
  puts them in its environment `release` with `scripts/setup-ci-signing.sh`.
  GitHub never shows a secret again, so they cannot be read back from there.
- **This repository has none**: its CI does not publish, a person does.

This repository is public. Never commit the values or paste them into an issue,
a log or a chat. If one leaks, or `.env` is lost, make a new token in the
Cloudflare dashboard (R2, Manage API tokens), replace it in `.env` and in the
GitHub secrets above, and revoke the old one.

Load them for one command only, in a subshell:

```sh
(set -a; . ../vynkor-plugins/.env; set +a; scripts/publish-stt-model.sh publish)
```

## Speech models

```
android/stt/
  v10/models.json              the list the app reads; 10 is the engine version
  <pack>-<hash>/model.tzf      one per group of languages
  vad-<hash>/silero_vad.onnx   tells speech from silence, one for all languages
  LICENSE, SOURCE.txt          the models are GPL-3.0
  zipformer-ru-int8/           the model of app 0.1.4 and older; keep it
```

`<hash>` is the start of the file's SHA-256. A published file never changes: a new
model gets a new folder. The list has the size and SHA-256 of every file and the
app checks both.

1. `scripts/publish-stt-model.sh fetch` downloads the models of the revision pinned
   in the script to `models/stt/tinyasr` (1.5 GB, not in git).
2. Languages are chosen in `scripts/speech_packs.json`. After a change there, or of
   the revision: `scripts/publish-stt-model.sh catalog`, and commit
   `app/src/main/assets/speech_models.json`.
3. `scripts/publish-stt-model.sh publish` uploads the models, then the list. Safe to
   repeat: files that are already there are skipped.

A new engine that needs other files: raise `ENGINE` in `SpeechCatalog.kt` and in
`scripts/speech_catalog.py`. It gets its own list, and installed apps keep theirs.

## Voices for reading aloud

```
android/tts/
  <pack>-<hash>/voice.zip      supertonic-3: four voices, piper-dmitri: one,
                               engine-<abi>: the library that runs them
  samples/<voice>-<lang>-<hash>.ogg   played in the choice of a voice, not in the APK
  LICENSES.txt                 the app links to it as "Terms of use"
```

1. `scripts/publish-tts-voices.sh fetch` downloads the model files to `models/tts/files`.
2. `scripts/voice_samples.py models/tts/files models/tts/samples` records what the voices sound like.
3. `scripts/publish-tts-voices.sh catalog` packs them and writes `app/src/main/assets/voices.json`;
   commit it. The app knows the voices only from there, there is no list on the server.
4. `scripts/publish-tts-voices.sh publish` uploads packs and samples. Do it before the release that needs them.

Which voices exist and what they are called: `PhoneVoice` in `PhoneVoices.kt`.

## App releases

Publish the models first, then the app that needs them. Build the signed APKs
(README, "Release"), then run `scripts/publish-r2.sh` with the same variables.
