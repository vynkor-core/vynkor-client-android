#!/usr/bin/env bash
# The library that runs the voices: sherpa-onnx, too big for git. Goes to app/libs.
set -euo pipefail
cd "$(dirname "$0")/.."
version=1.13.5
sha256=6419cd8bc983e0c4fab06067f0fe0313fdc0f7103818ac1e7a08d50787b7a82b
file=app/libs/sherpa-onnx-$version.aar
if ! echo "$sha256  $file" | sha256sum -c --status 2>/dev/null; then
    mkdir -p app/libs
    curl -fL --retry 3 -o "$file.part" "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$version/sherpa-onnx-$version.aar"
    echo "$sha256  $file.part" | sha256sum -c --quiet
    mv "$file.part" "$file"
fi
echo "$file is ready"
