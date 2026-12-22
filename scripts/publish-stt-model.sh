#!/usr/bin/env bash
# Upload the on-device speech model the app downloads on first dictation:
#   android/stt/zipformer-ru-int8/{encoder,decoder,joiner}.onnx, tokens.txt
# The app accepts only the files whose size and SHA-256 are written in SpeechModel.kt, so
# another model needs another directory name there and here: installed apps keep the old one.
# Env: as in publish-r2.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${R2_ACCOUNT_ID:?}" "${R2_ACCESS_KEY_ID:?}" "${R2_SECRET_ACCESS_KEY:?}"
name=zipformer-ru-int8
dir=models/stt/$name
code=app/src/main/kotlin/dev/vynkor/agent/agent/SpeechModel.kt
export RCLONE_CONFIG_R2_TYPE=s3 RCLONE_CONFIG_R2_PROVIDER=Cloudflare
export RCLONE_CONFIG_R2_ACCESS_KEY_ID="$R2_ACCESS_KEY_ID" RCLONE_CONFIG_R2_SECRET_ACCESS_KEY="$R2_SECRET_ACCESS_KEY"
export RCLONE_CONFIG_R2_ENDPOINT="https://$R2_ACCOUNT_ID.r2.cloudflarestorage.com" RCLONE_CONFIG_R2_NO_CHECK_BUCKET=true

files=(encoder.onnx decoder.onnx joiner.onnx tokens.txt)
for f in "${files[@]}"; do
    grep -q "$(sha256sum "$dir/$f" | cut -d' ' -f1)" "$code" || { echo "$dir/$f is not the file SpeechModel.kt expects" >&2; exit 1; }
done
for f in "${files[@]}"; do
    rclone copyto "$dir/$f" "r2:${R2_BUCKET:-vynkor-plugins}/android/stt/$name/$f" \
        --header-upload "Content-Type: application/octet-stream" \
        --header-upload "Cache-Control: public, max-age=31536000, immutable"
done
echo "published ${PUBLIC_BASE_URL:-https://dl.vynkor.win}/android/stt/$name/"
