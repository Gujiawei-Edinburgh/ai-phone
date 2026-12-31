#!/usr/bin/env bash
# Run from the Android 12 AOSP root on the Linux build host.
set -e
here=$(cd "$(dirname "$0")" && pwd)
bash "$here/integrate.sh"
source build/envsetup.sh || exit 1
lunch sdk_phone64_arm64-userdebug || exit 1
# The Android 12 sdk_repo goal also packages unrelated Python 2 SDK sources.
m -j12 sdk || exit 1
set -o pipefail

# Use the same staged image directory as the SDK, including matching vendor
# and boot files. Refuse to pick between multiple builds.
sdk="${OUT_DIR:-out}/host/linux-x86/sdk/sdk_phone64_arm64"
images=("$sdk"/android-sdk_*_linux-x86/system-images/*/arm64-v8a)
if [[ ${#images[@]} != 1 || ! -d ${images[0]} ]]; then
    echo "Expected one ARM64 SDK image under $sdk" >&2
    exit 1
fi
cd "${images[0]}/.."
for f in system.img vendor.img ramdisk.img kernel-ranchu userdata.img source.properties; do
    test -s "arm64-v8a/$f" || { echo "Missing $f" >&2; exit 1; }
done
dest="$HOME/ai-phone-power.zip"
tmp=$(mktemp -d "$HOME/.power.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
zip -qr1 "$tmp/image.zip" arm64-v8a
unzip -tq "$tmp/image.zip"
mv "$tmp/image.zip" "$dest"
sha256sum "$dest"
