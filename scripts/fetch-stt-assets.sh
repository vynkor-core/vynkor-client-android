#!/usr/bin/env bash
# Fetch the on-device STT library the build needs but the repo does not track
# (gitignored — binaries stay out of git history):
#
#   app/libs/sherpa-onnx-1.13.5.aar   (~47 MB, sherpa-onnx Kotlin API + JNI libs)
#
# The speech model is not part of the build: the app downloads it on first
# dictation (SpeechModel.kt), scripts/publish-stt-model.sh uploads it.
set -euo pipefail
cd "$(dirname "$0")/.."

AAR_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.5/sherpa-onnx-1.13.5.aar"
AAR_DEST="app/libs/sherpa-onnx-1.13.5.aar"

if [ ! -f "$AAR_DEST" ]; then
  mkdir -p app/libs
  echo "Downloading sherpa-onnx AAR…"
  curl -L --retry 3 -o "$AAR_DEST" "$AAR_URL"
fi

echo "STT library ready."
