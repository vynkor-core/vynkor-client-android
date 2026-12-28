#!/usr/bin/env bash
# Publish the speech models the app offers for dictation:
#   android/stt/<id>/model.tzf            one per group of languages, never changed once published
#   android/stt/vad-<hash>/silero_vad.onnx
#   android/stt/v<engine>/models.json     the list the app reads (SpeechCatalog.kt). A new engine gets a new
#                                         list; the old one stays for the apps that have the old engine
#   android/stt/LICENSE, SOURCE.txt       the models are GPL-3.0: whoever gets them must get these
#
# scripts/publish-stt-model.sh fetch      download the models of the pinned revision to models/stt
# scripts/publish-stt-model.sh catalog    write app/src/main/assets/speech_models.json from them
# scripts/publish-stt-model.sh publish    upload both; env as in publish-r2.sh
#
# Commit the changed asset too: a new install offers its languages before the first answer.
set -euo pipefail
cd "$(dirname "$0")/.."
revision=${TINYASR_REVISION:-7a22af6ecb5b28aab96afb92be6b528b079a4d7d}
from=https://huggingface.co/TelegramMessenger/TinyASR
dir=models/stt/tinyasr
asset=app/src/main/assets/speech_models.json

fetch() {
    mkdir -p "$dir"
    for pack in $(python3 -I scripts/speech_catalog.py packs) silero_vad.onnx; do
        [[ $pack == *.onnx ]] && file=$pack || file=$pack.tzf
        [[ -s $dir/$file ]] && continue
        curl -fL --retry 3 -o "$dir/$file.gz" "$from/resolve/$revision/models/$file.gz"
        gunzip -f "$dir/$file.gz"
    done
}

publish() {
    : "${R2_ACCOUNT_ID:?}" "${R2_ACCESS_KEY_ID:?}" "${R2_SECRET_ACCESS_KEY:?}"
    export RCLONE_CONFIG_R2_TYPE=s3 RCLONE_CONFIG_R2_PROVIDER=Cloudflare
    export RCLONE_CONFIG_R2_ACCESS_KEY_ID="$R2_ACCESS_KEY_ID" RCLONE_CONFIG_R2_SECRET_ACCESS_KEY="$R2_SECRET_ACCESS_KEY"
    export RCLONE_CONFIG_R2_ENDPOINT="https://$R2_ACCOUNT_ID.r2.cloudflarestorage.com" RCLONE_CONFIG_R2_NO_CHECK_BUCKET=true
    local engine; engine=$(python3 -I scripts/speech_catalog.py engine)
    local to="r2:${R2_BUCKET:-vynkor-plugins}/android/stt" fresh
    fresh=$(mktemp)
    trap 'rm -f "$fresh"' RETURN
    python3 -I scripts/speech_catalog.py catalog "$dir" > "$fresh"
    cmp -s "$fresh" "$asset" || { echo "$asset is not made from $dir; run: $0 catalog" >&2; exit 1; }
    python3 -I scripts/speech_catalog.py uploads "$dir" | while read -r file path; do
        rclone copyto "$file" "$to/$path" --immutable \
            --s3-upload-cutoff 5M --s3-chunk-size 5M --s3-upload-concurrency 8 \
            --header-upload "Content-Type: application/octet-stream" \
            --header-upload "Cache-Control: public, max-age=31536000, immutable" < /dev/null
    done
    rclone copyto speech/LICENSE "$to/LICENSE" --header-upload "Content-Type: text/plain"
    printf 'Speech models: %s (GPL-3.0-or-later), unpacked, otherwise unchanged.\nSources and float32 checkpoints are there; the engine: https://github.com/dkaraush/tinyasr\nVoice detection: https://github.com/snakers4/silero-vad (MIT)\n' "$from" |
        rclone rcat "$to/SOURCE.txt" --header-upload "Content-Type: text/plain"
    # the list last: it never names a file that is not there yet
    rclone copyto "$asset" "$to/v$engine/models.json" --header-upload "Content-Type: application/json" --header-upload "Cache-Control: no-cache"
    echo "published ${PUBLIC_BASE_URL:-https://dl.vynkor.win}/android/stt/v$engine/models.json"
}

case ${1:-} in
    fetch) fetch ;;
    catalog) mkdir -p "$(dirname "$asset")"; python3 -I scripts/speech_catalog.py catalog "$dir" > "$asset.tmp" && mv "$asset.tmp" "$asset" ;;
    publish) publish ;;
    *) sed -n '2,15p' "$0"; exit 2 ;;
esac
