#!/usr/bin/env bash
# Publish the signed release APKs to Cloudflare R2, where the site's download links point:
#   android/v<version>/<files>             every release, kept
#   android/latest/vynkor-orb.apk          arm64-v8a, nearly every phone since 2017
#   android/latest/vynkor-orb-universal.apk
#   android/latest/SHA256SUMS
#   android/latest.json                    what the app reads to update itself (AppRelease.kt) and
#                                          {"files": {name: url}} for people and scripts
# scripts/publish-r2.sh, after :app:assembleRelease with the release key (README, "Release").
# Env: R2_ACCOUNT_ID, R2_ACCESS_KEY_ID, R2_SECRET_ACCESS_KEY, R2_BUCKET (vynkor-plugins),
#      PUBLIC_BASE_URL (https://dl.vynkor.win), APKSIGNER (else the newest in $ANDROID_HOME).
set -euo pipefail
cd "$(dirname "$0")/.."
: "${R2_ACCOUNT_ID:?}" "${R2_ACCESS_KEY_ID:?}" "${R2_SECRET_ACCESS_KEY:?}"
bucket=${R2_BUCKET:-vynkor-plugins}
url=${PUBLIC_BASE_URL:-https://dl.vynkor.win}
# certificate of the release key: an APK signed with anything else can never be updated
cert=04611c0f53dcbf7dd4191ffdac6efddd822e523c0047bd0da0f51e7bbe10fdba
code=$(sed -n 's/^ *versionCode = .*?: \([0-9]*\)$/\1/p' app/build.gradle.kts)
: "${code:?cannot read versionCode}"
version=$(sed -n 's/^ *versionName = "\(.*\)"/\1/p' app/build.gradle.kts)
apksigner=${APKSIGNER:-$(ls "${ANDROID_HOME:?}"/build-tools/*/apksigner | sort -V | tail -1)}
export RCLONE_CONFIG_R2_TYPE=s3 RCLONE_CONFIG_R2_PROVIDER=Cloudflare
export RCLONE_CONFIG_R2_ACCESS_KEY_ID="$R2_ACCESS_KEY_ID" RCLONE_CONFIG_R2_SECRET_ACCESS_KEY="$R2_SECRET_ACCESS_KEY"
export RCLONE_CONFIG_R2_ENDPOINT="https://$R2_ACCOUNT_ID.r2.cloudflarestorage.com" RCLONE_CONFIG_R2_NO_CHECK_BUCKET=true

all=$(mktemp -d) latest=$(mktemp -d)
trap 'rm -rf "$all" "$latest"' EXIT
for abi in arm64-v8a armeabi-v7a x86_64 universal; do
    apk=app/build/outputs/apk/release/app-$abi-release.apk
    "$apksigner" verify --print-certs "$apk" 2>/dev/null | grep -q "$cert" || { echo "$apk: not signed with the release key" >&2; exit 1; }
    # the model is a separate download; a copy left in assets/ would double the APK
    if [[ "$(unzip -l "$apk")" == *.onnx* ]]; then echo "$apk: contains the speech model" >&2; exit 1; fi
    # (no grep -q here: with pipefail its early exit reads as a failure)
    # what phones compare is the code inside the APK, not the one in the build file
    [[ "$("${apksigner%/*}/aapt2" dump badging "$apk")" == "package: name='win.vynkor.app' versionCode='$code' versionName='$version'"* ]] || { echo "$apk: not $version ($code)" >&2; exit 1; }
    cp "$apk" "$all/vynkor-orb-$version-$abi.apk"
done
(cd "$all" && sha256sum ./*.apk | sed 's, \./, ,' > SHA256SUMS)
# same files: a half-done run may be finished; other files: the version is taken
if sums=$(rclone cat "r2:$bucket/android/v$version/SHA256SUMS" 2>/dev/null) && [[ -n "$sums" && "$sums" != "$(cat "$all/SHA256SUMS")" ]]; then
    echo "v$version is already published with other files; raise versionName and versionCode" >&2
    exit 1
fi
cp "$all/vynkor-orb-$version-arm64-v8a.apk" "$latest/vynkor-orb.apk"
cp "$all/vynkor-orb-$version-universal.apk" "$latest/vynkor-orb-universal.apk"
(cd "$latest" && sha256sum vynkor-orb.apk vynkor-orb-universal.apk > SHA256SUMS)
# versioned links: "latest" may already be another file while a phone downloads
apks=$(cd "$all" && for abi in arm64-v8a armeabi-v7a x86_64 universal; do
    f=vynkor-orb-$version-$abi.apk
    printf '  "%s": {"url": "%s", "size": %s, "sha256": "%s"},\n' "$abi" "$url/android/v$version/$f" "$(stat -c %s "$f")" "$(sha256sum "$f" | cut -d" " -f1)"
done | sed '$ s/,$//')
cat > "$latest/latest.json" <<JSON
{"version": "$version", "versionCode": $code, "apks": {
$apks}, "files": {
  "apk": "$url/android/latest/vynkor-orb.apk",
  "universal": "$url/android/latest/vynkor-orb-universal.apk",
  "sha256sums": "$url/android/latest/SHA256SUMS"}}
JSON

# the versioned copy first, then latest: a half-done run never points latest at nothing
type="Content-Type: application/vnd.android.package-archive"
rclone copy "$all" "r2:$bucket/android/v$version/" --include "*.apk" --header-upload "$type"
rclone copy "$all" "r2:$bucket/android/v$version/" --include SHA256SUMS
rclone copy "$latest" "r2:$bucket/android/latest/" --include "*.apk" --header-upload "$type" --header-upload "Cache-Control: public, max-age=300"
rclone copy "$latest" "r2:$bucket/android/latest/" --include SHA256SUMS --header-upload "Cache-Control: public, max-age=300"
rclone copyto "$latest/latest.json" "r2:$bucket/android/latest.json" --header-upload "Cache-Control: no-cache" --header-upload "Content-Type: application/json"
echo "published $version: $url/android/latest/"
