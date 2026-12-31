#!/usr/bin/env bash
# Only the isolated AIPhonePower emulator accepts changes to gesture routing.
set -euo pipefail
avd=Aosp12Vanilla
route=
case ${1:-} in
    --agent) avd=AIPhonePower; route=1; shift ;;
    --camera) avd=AIPhonePower; route=0; shift ;;
esac
case "${1:-}" in
    ""|--double-press|--manual) ;;
    *) echo "Usage: $0 [--agent|--camera] [--double-press|--manual]" >&2; exit 2 ;;
esac
[[ $# -le 1 ]] || exit 2

root=$(cd "$(dirname "$0")/../.." && pwd)
adb="${ANDROID_HOME:-$root/target/android-sdk}/platform-tools/adb"
if [[ ! -x "$adb" ]]; then adb=$(command -v adb); fi
devices=$("$adb" devices)
serial=
for candidate in $(awk '/^emulator-[0-9]+[[:space:]]+device$/ {print $1}' <<<"$devices"); do
    name=$("$adb" -s "$candidate" emu avd name | tr -d '\r' | sed -n '1p') || continue
    if [[ "$name" == "$avd" ]]; then
        serial=$candidate
        break
    fi
done
if [[ -z "$serial" ]]; then
    echo "$avd is not online. Check adb devices." >&2
    exit 1
fi

shell() { "$adb" -s "$serial" shell "$@" | tr -d '\r'; }
echo "$avd ($serial)"
shell getprop ro.system.build.fingerprint
if [[ $(shell getprop sys.boot_completed) != 1 ]]; then
    echo "Wait for Android to finish booting." >&2
    exit 1
fi
if [[ -n "$route" ]]; then
    shell settings --user current put secure ai_phone_double_press_power "$route"
    [[ $(shell settings --user current get secure ai_phone_double_press_power) == "$route" ]] ||
        { echo "Could not set agent gesture routing." >&2; exit 1; }
fi
shell dumpsys window policy | awk '/m(Double|Triple|Long)PressOnPowerBehavior=/'
resource=android:bool/config_cameraDoubleTapPowerGestureEnabled
if enabled=$(shell cmd overlay lookup android "$resource" 2>/dev/null); then
    echo "$resource=$enabled"
fi
for key in ai_phone_double_press_power camera_double_tap_power_gesture_disabled emergency_gesture_enabled voice_interaction_service; do
    value=$(shell settings --user current get secure "$key")
    echo "$key=$value"
done

show_state() {
    shell dumpsys power | awk '/mWakefulness=/'
    shell dumpsys activity activities | awk '/mResumedActivity:|topResumedActivity=/'
    shell dumpsys window displays | awk '/mCurrentFocus=/'
}
show_state
if [[ -n ${1:-} ]]; then
    since=$(shell date +%s)
    if [[ $1 == --manual ]]; then
        read -r -p "Double-press Power once in the emulator, then press Enter here. "
    else
        shell input keyevent KEYCODE_POWER KEYCODE_POWER
    fi
    sleep 2
    echo "After gesture"
    show_state
    echo "Gesture and display events"
    events=$(shell logcat -d -v epoch -T "${since}.000" GestureLauncherService:I AgentManagerService:I \
        PowerManagerService:I ActivityTaskManager:I ScreenshotController:I \
        TakeScreenshotService:I '*:S' |
        awk '/AgentManagerService|GestureLauncherService|Going to sleep|Waking up|ScreenshotController|TakeScreenshotService/ {print; next}
             /ActivityTaskManager.*START/ && match($0, /cmp=[^ }]+/) {print substr($0, RSTART, RLENGTH)}')
    echo "$events"
    if [[ "$route" == 1 ]]; then
        count=$(awk '/AgentManagerService: Agent invocation requested/ {n++} END {print n+0}' <<<"$events")
        if [[ $count != 1 || "$events" == *"launching camera"* ]]; then
            echo "Expected one agent request and no camera launch." >&2
            exit 1
        fi
        echo "PASS: one agent request, no camera launch."
    fi
fi
