# AI Phone on Android

The prototype runs on ARM64 Android 12 and newer. Its first target is the
OnePlus Ace Pro PGP110 on ColorOS 12.1. The debug build starts in **Offline
device test** mode. No account, root, bootloader change or ROM installation is
required for that test.

## Build and install

Use a standard JDK 17, Rust with Cargo, CMake, Ninja, and the Android SDK.
Keep Canary at `../github/lite-agent` relative to the AI Phone repository.
The Gradle wrapper runs [build-native.sh](build-native.sh) on macOS or Linux.
Set `ANDROID_HOME` to an SDK installation, or put its absolute path in
`android/local.properties` as `sdk.dir=/path/to/sdk`. The required SDK
packages are listed below.

```sh
# From the repository root, with sdkmanager and adb on PATH
sdkmanager "platform-tools" "platforms;android-34" "build-tools;34.0.0" "ndk;27.2.12479018"
rustup target add aarch64-linux-android
cd android
./gradlew :app:assembleDebug
adb -d install -r app/build/outputs/apk/debug/app-debug.apk
```

On the development Mac, the SDK was provisioned under
`target/android-sdk` and referenced by the ignored `android/local.properties`.
A full `cargo clean` will remove that SDK along with other build artifacts.
The installed standard JDK can be selected with
`export JAVA_HOME=$(/usr/libexec/java_home -v 17.0.4)`.
The Mac's GraalVM 17 distribution failed the Android Gradle plugin's
`jlink` transform. Use the standard JDK for this build.

## First session

1. Open **AI Phone**. The sliders button opens **Model settings**. Leave
   **Offline device test** enabled for local testing.
2. Tap **Start voice** and allow microphone access. For video, tap the camera
   button before or during a session and allow camera access. Hold the phone
   upright. Use the arrows to switch lenses or tap the camera again for voice only.
   Allow notifications on Android 13+ for easy access to Stop.
3. Wait for one vibration and the active session tone. The offline peer checks
   microphone packets and, when enabled, an H.264 keyframe. It injects a test
   transcript and delegation, checks the backend result, and exercises playback
   completion and interruption with silent PCM. It never uploads captured media.
4. Switch apps or turn off the display. The ongoing notification stays active.
   Stop from the app, the notification, or a connected headset's play/pause key
   when Android routes that key to the session. Two pulses indicate a normal stop.
   Three pulses indicate a failure.
5. To use the system assistant gesture, select **Choose default assistant** in settings and
   opt in through Android. Start once in the app after changing offline mode.
   Assistant invocations always start voice only. The assistant does not request
   screen contents or screenshots. It does not listen for a wake word.

The system chooses the gesture. On the Android 12 AOSP emulator with long-press
power assigned to the assistant, a long press toggled the session while awake.
When asleep the emulator's first long press woke the phone. Wake it and then
long-press again, or use the headset control. AOSP's
[PhoneWindowManager](https://android.googlesource.com/platform/frameworks/base/+/android-12.0.0_r1/services/core/java/com/android/server/policy/PhoneWindowManager.java)
checks `config_supportLongPressPowerWhenNonInteractive` before forwarding a
long press that began with the display asleep. ColorOS may reserve the key
for its own assistant. No application code changes that global setting.

## Live providers

Open **Model settings**. Enter the MOSS API key, backend API key, and the name
of a compatible Chat Completions model. Check the backend HTTPS URL and
reasoning effort before saving. For the debug build switch off **Offline
device test**, then start explicitly. Both providers can incur charges.
The release build omits the offline peers and requires a live configuration.

MOSS receives 16 kHz microphone PCM and optional rear or front camera H.264. The backend
can receive transcripts before delegation for speculative inference. The
backend registry only has the existing intermediate result reporter. This
prototype has no Android app-control, navigation, or messaging tools.

The Android build never loads `examples/.env`. Settings use an Android Keystore
AES-GCM key and an app-private file excluded from backups. **Forget credentials**
removes both. Credentials and media stay out of Binder messages, notifications
and application logs. Each conversation uses an in-memory SQLite journal.
Use debug builds for development only.

## Ownership and failure handling

```text
System assistant gesture / Activity / notification / headset
    AgentManagerService (main process, app UID)
        IAgentRuntime.start / stop  -> Binder ->  :agent
        IAgentManager.ready / ended <- Binder <-  :agent

:agent
    AgentRuntimeService
        NativeSession via JNI
            AudioRecord + AEC / AudioTrack / Camera2 + MediaCodec
            ai_phone::run
                FrontendAgentHost <-- InProcAgentHostChannel --> BackendAgentHost
```

[AgentManagerService](app/src/main/java/dev/aiphone/AgentManagerService.kt)
is a private [foreground service](https://developer.android.com/develop/background-work/services/fgs/launch).
It owns the session ID, notification, wake lock and runtime binding.
Both Binder services are private to the application, and Binder entry points
check the caller UID. The Android assistant entry points are guarded by
`BIND_VOICE_INTERACTION`. A framework service inside `system_server` or
additional [privileged permissions](https://source.android.com/docs/core/permissions/perms-allowlist)
would require platform integration. Becoming the default assistant does not
grant access to another application's private data.

The manager follows `IDLE → STARTING → ACTIVE → STOPPING → IDLE`.
It rejects duplicate starts and stale callbacks. It allows 35 seconds to start
and six seconds for a stop acknowledgement. Display changes do not transition
the session. The wake lock has a 90-second timeout and renews every minute.
The runtime stops on manager death, media failure, microphone silencing,
loss of audio focus, or a ten-second capture stall. Unexpected disconnects
return the manager to idle. Android does not automatically restart capture.

[Native code](native/src/lib.rs) uses bounded capture queues and stamps video
with the microphone sample count. [Playback](native/src/playback.rs) uses
the 48 kHz AudioTrack playback head for completion and partial-play feedback.
MOSS events still pass through the same ordered Canary observer as on macOS.

## Verification

```sh
# Repository root
cargo test --locked --workspace --all-targets
cargo clippy --locked --workspace --all-targets -- -D warnings
cargo fmt --all --check
cd android
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug :app:assembleDebugAndroidTest
```

Use a disposable ARM64 emulator with simulated front and rear cameras and a microphone
for the instrumentation tests. Select its serial explicitly. The tests grant
device permissions on the emulator, put its display to sleep, and deliberately
terminate the test app's agent process in the Binder-death case.

```sh
adb -s "$EMULATOR_SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$EMULATOR_SERIAL" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$EMULATOR_SERIAL" shell am instrument -w dev.aiphone.test/androidx.test.runner.AndroidJUnitRunner
```

On the Android 12 ARM64 emulator, all six instrumentation tests passed.
A separate 100-second display-off run kept the camera session and partial
wake lock active through renewal. After waking the display, long-pressing
power stopped the session and released both resources.

The PGP110 still needs a device test for assistant routing, screen-off camera
and microphone access, speaker echo cancellation, interruption, power use,
and authenticated sessions. The offline test verifies packet flow and session
control. It cannot assess speech quality or visual accuracy.
