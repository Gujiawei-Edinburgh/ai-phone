# Android 12 power gesture test

Target AOSP `android-12.0.0_r32`, `sdk_phone64_arm64-userdebug`. This is
independent of the optional APK preinstall. The stock image remains unchanged
on the Mac. Run the following commands from the AI Phone repository root.

## Build on Linux

Use the public IP of the current build host. Check that no shutdown watcher
is active and that the previous build has finished.

```sh
builder=ecs-user@YOUR_CURRENT_ECS_IP
key=~/.ssh/android-dev.pem
scp -i "$key" -r android/rom/android-12 "$builder:~/ai-phone-power"
ssh -t -i "$key" "$builder" 'cd /data/aosp && bash ~/ai-phone-power/build.sh'
```

The first copy assumes `~/ai-phone-power` does not already exist. For
subsequent builds, copy the contents into that directory. Keep SSH open
or run the build command inside tmux on Linux. The build applies the patch
to `frameworks/base` and includes the service through the existing Java
source glob. It runs `m sdk` and zips the staged ARM64 image directly, skipping
the Android 12 `sdk_repo` Python 2 source packaging task.

## Boot on Apple Silicon

```sh
scp -i "$key" "$builder:~/ai-phone-power.zip" target/ai-phone-power.zip
shasum -a 256 target/ai-phone-power.zip
./android/rom/android-12/run.sh target/ai-phone-power.zip
```

Compare the checksum with the build output before booting. For subsequent
boots run `./android/rom/android-12/run.sh` without arguments. The launcher
uses a separate `AIPhonePower` AVD and refuses to overwrite an installed image.

## Test from a second Mac terminal

Complete Android setup and unlock the emulator. Leave the built-in double-tap
camera gesture enabled. Run each command separately and follow its prompt.

```sh
./android/rom/check-power.sh --agent --manual
./android/rom/check-power.sh --camera --manual
```

Double-press the toolbar power button within 300 ms. Allow a few seconds
between attempts. The first command expects exactly one
`AgentManagerService: Agent invocation requested` and no camera launch log.
The display may sleep because this probe does not wake it or launch UI.
Unlock again before the second test. Expect the original
`GestureLauncherService` camera log on the second run. The camera app itself
may be absent. Use `--double-press` instead of `--manual` for injected key events.

The switch is per user and persists across boots. Only value 1 opts in.
To restore the unset default, use the emulator serial printed by the script
with `adb -s SERIAL shell settings --user current delete secure ai_phone_double_press_power`.
With no routing flag, the script still inspects `Aosp12Vanilla`.

## Scope and rollback

The local service registers only on debuggable builds with gesture support.
It shares Android's camera double-tap eligibility and setup checks. Camera
lift and emergency handling retain their original paths. A five-tap sequence
can also log a request on tap two. Revisit this before enabling capture.
No Binder endpoint, Settings UI, or permission changes are included.

To undo the source changes, from the AOSP root run
`bash ~/ai-phone-power/integrate.sh revert` and rebuild. The script refuses
to remove an edited service. Keep the original integration files for rollback.
