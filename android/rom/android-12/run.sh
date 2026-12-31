#!/usr/bin/env bash
# Use independent data and image directories so the vanilla AVD stays intact.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
export ANDROID_HOME="${ANDROID_HOME:-$root/target/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_USER_HOME="$root/target/android-user"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
name=AIPhonePower
avd="$ANDROID_AVD_HOME/$name.avd"
images="$ANDROID_USER_HOME/power-image"
if [[ $# == 1 ]]; then
    stage=$(mktemp -d)
    trap 'rm -rf "$stage"' EXIT
    unzip -q "$1" -d "$stage"
    grep -qx 'AndroidVersion.ApiLevel=31' "$stage/arm64-v8a/source.properties"
    for f in system.img vendor.img kernel-ranchu userdata.img ramdisk.img; do
        test -s "$stage/arm64-v8a/$f" || { echo "Missing $f" >&2; exit 1; }
    done
    mkdir -p "$ANDROID_USER_HOME"
    if [[ -e "$images" ]]; then
        echo "Image already installed. Run without the ZIP to boot it." >&2
        exit 1
    fi
    mv "$stage/arm64-v8a" "$images"
    rmdir "$stage"
    trap - EXIT
elif [[ $# != 0 || ! -f "$images/system.img" ]]; then
    echo "Usage: $0 path/to/ai-phone-power.zip (omit ZIP after first run)" >&2
    exit 2
fi
mkdir -p "$avd"
if [[ ! -e "$avd/config.ini" ]]; then
    cat > "$avd/config.ini" <<CONFIG
AvdId = $name
avd.ini.displayname = AI Phone Power
abi.type = arm64-v8a
hw.cpu.arch = arm64
hw.cpu.ncore = 4
hw.ramSize = 2048
hw.lcd.width = 720
hw.lcd.height = 1280
hw.lcd.density = 320
hw.keyboard = yes
hw.gpu.enabled = yes
hw.gpu.mode = swiftshader_indirect
disk.dataPartition.size = 6442450944
image.sysdir.1 = $images/
tag.id = default
tag.display = Default
CONFIG
    printf 'avd.ini.encoding=UTF-8\npath=%s\ntarget=android-31\n' "$avd" > "$ANDROID_AVD_HOME/$name.ini"
fi
exec "$ANDROID_HOME/emulator/emulator" -avd "$name" -no-snapshot
