#!/usr/bin/env bash
# Publish the signed release APKs to Cloudflare R2, where the site's download links point:
#   android/v<version>/<files>             every release, kept
#   android/latest/vynkor-orb.apk          arm64-v8a, nearly every phone since 2017
#   android/latest/vynkor-orb-universal.apk
#   android/latest/SHA256SUMS
#   android/latest.json                    {"version", "files": {name: url}}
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
cat > "$latest/latest.json" <<JSON
{"version": "$version", "files": {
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
