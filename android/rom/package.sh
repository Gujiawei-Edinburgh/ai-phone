#!/usr/bin/env bash
# Package a previously built release APK for an external Android source tree.
set -euo pipefail
cd "$(dirname "$0")"

apk=../app/build/outputs/apk/release/app-release-unsigned.apk
if [[ ! -f "$apk" ]]; then
    echo "Run ./gradlew :app:assembleRelease from android/ first." >&2
    exit 1
fi
unzip -tq "$apk" lib/arm64-v8a/libai_phone_android.so

out="$PWD/../app/build/distributions"
mkdir -p "$out"
stage=$(mktemp -d "$out/rom.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
cp "$apk" "$stage/AIPhone.apk"
cp Android.bp ai-phone.mk "$stage/"
(
    cd "$stage"
    zip -q -X -0 bundle.zip AIPhone.apk Android.bp ai-phone.mk
)
mv "$stage/bundle.zip" "$out/ai-phone-arm64.zip"
echo "Created android/app/build/distributions/ai-phone-arm64.zip"
