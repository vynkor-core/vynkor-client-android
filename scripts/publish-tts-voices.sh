#!/usr/bin/env bash
# Publish the voices the app offers for reading aloud:
#   android/tts/<pack>-<hash>/voice.zip     never changed once published; also the engine, one per ABI
#   android/tts/samples/<voice>-<lang>-<hash>.ogg   what a voice sounds like, the same
#   android/tts/LICENSES.txt
#
# scripts/publish-tts-voices.sh fetch      download the model files to models/tts/files
# scripts/voice_samples.py models/tts/files models/tts/samples    record the samples
# scripts/publish-tts-voices.sh catalog    pack them and write app/src/main/assets/voices.json
# scripts/publish-tts-voices.sh publish    upload the packs; env as in publish-r2.sh
#
# The app knows the voices by the asset, so publish before a release that has a new one.
set -euo pipefail
cd "$(dirname "$0")/.."
files=models/tts/files
packs=models/tts/packs
samples=models/tts/samples
asset=app/src/main/assets/voices.json
supertonic=https://huggingface.co/csukuangfj2/sherpa-onnx-supertonic-3-tts-int8-2026-05-11/resolve/main
supertonic_license=https://huggingface.co/Supertone/supertonic-3/resolve/main/LICENSE
engine_version=1.13.5
engine_sha256=6419cd8bc983e0c4fab06067f0fe0313fdc0f7103818ac1e7a08d50787b7a82b
engine=https://github.com/k2-fsa/sherpa-onnx/releases/download/v$engine_version/sherpa-onnx-$engine_version.aar
piper=https://huggingface.co/csukuangfj/vits-piper-ru_RU-dmitri-medium/resolve/main

get() { # url, target
    [[ -s $2 ]] && return
    mkdir -p "$(dirname "$2")"
    curl -fL --retry 3 -o "$2.part" "$1" && mv "$2.part" "$2"
}

fetch() {
    local f abi aar=models/tts/sherpa-onnx-$engine_version.aar
    get "$engine" "$aar"
    echo "$engine_sha256  $aar" | sha256sum -c --quiet
    get "https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/v$engine_version/LICENSE" models/tts/LICENSE-sherpa-onnx
    get https://raw.githubusercontent.com/microsoft/onnxruntime/main/LICENSE models/tts/LICENSE-onnxruntime
    get https://raw.githubusercontent.com/espeak-ng/espeak-ng/master/COPYING models/tts/LICENSE-espeak-ng
    for abi in arm64-v8a x86_64; do
        mkdir -p "$files/engine-$abi"
        unzip -qjo "$aar" "jni/$abi/libonnxruntime.so" "jni/$abi/libsherpa-onnx-jni.so" -d "$files/engine-$abi"
        cp -f models/tts/LICENSE-* "$files/engine-$abi/"
    done
    for f in duration_predictor.int8.onnx text_encoder.int8.onnx vector_estimator.int8.onnx vocoder.int8.onnx \
        tts.json unicode_indexer.bin voice.bin; do
        get "$supertonic/$f" "$files/supertonic-3/$f"
    done
    get "$supertonic_license" "$files/supertonic-3/LICENSE"
    for f in MODEL_CARD tokens.txt; do get "$piper/$f" "$files/piper-dmitri/$f"; done
    get "$piper/ru_RU-dmitri-medium.onnx" "$files/piper-dmitri/model.onnx"
    # Russian, and English for the foreign words in it
    for f in phondata phonindex phontab phondata-manifest intonations ru_dict en_dict \
        lang/zle/ru lang/gmw/en lang/gmw/en-US; do
        get "$piper/espeak-ng-data/$f" "$files/piper-dmitri/espeak-ng-data/$f"
    done
}

publish() {
    : "${R2_ACCOUNT_ID:?}" "${R2_ACCESS_KEY_ID:?}" "${R2_SECRET_ACCESS_KEY:?}"
    export RCLONE_CONFIG_R2_TYPE=s3 RCLONE_CONFIG_R2_PROVIDER=Cloudflare
    export RCLONE_CONFIG_R2_ACCESS_KEY_ID="$R2_ACCESS_KEY_ID" RCLONE_CONFIG_R2_SECRET_ACCESS_KEY="$R2_SECRET_ACCESS_KEY"
    export RCLONE_CONFIG_R2_ENDPOINT="https://$R2_ACCOUNT_ID.r2.cloudflarestorage.com" RCLONE_CONFIG_R2_NO_CHECK_BUCKET=true
    local to="r2:${R2_BUCKET:-vynkor-plugins}/android/tts"
    python3 -I scripts/voice_catalog.py uploads "$packs" "$samples" | while IFS=$'\t' read -r file path; do
        grep -qF "/$path\"" "$asset" || { echo "$asset does not name $path; run: $0 catalog" >&2; exit 1; }
        case $path in *.ogg) type=audio/ogg ;; *) type=application/zip ;; esac
        rclone copyto "$file" "$to/$path" --immutable --size-only \
            --s3-upload-cutoff 5M --s3-chunk-size 5M --s3-upload-concurrency 8 \
            --header-upload "Content-Type: $type" \
            --header-upload "Cache-Control: public, max-age=31536000, immutable" < /dev/null
    done
    rclone copyto scripts/voice_licenses.txt "$to/LICENSES.txt" --header-upload "Content-Type: text/plain; charset=utf-8"
    echo "published ${PUBLIC_BASE_URL:-https://dl.vynkor.win}/android/tts/"
}

case ${1:-} in
    fetch) fetch ;;
    catalog) python3 -I scripts/voice_catalog.py build "$files" "$packs" "$samples" > "$asset.tmp" && mv "$asset.tmp" "$asset" ;;
    publish) publish ;;
    *) sed -n '2,14p' "$0"; exit 2 ;;
esac
