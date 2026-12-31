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

## Test double-press power in Android 12

The [framework test](rom/android-12/README.md) runs in `system_server` on the
reference emulator. It requires no APK or model credentials. It logs a request
without starting capture.

## Include AI Phone in an Android product

The [ROM integration](rom/) packages the release APK and its embedded ARM64
Rust runtime for an external Android source tree. The initial target is
Android 12 `sdk_phone64_arm64-userdebug`. Keep the vanilla build separate
until it has booted successfully.

On the app build host, use the same prerequisites as above plus zip and unzip.
Run both commands after changing the app or agent. The packaging script uses
the existing unsigned release APK and does not rebuild it.

```sh
cd android
./gradlew :app:assembleRelease && ./rom/package.sh
```

Copy `app/build/distributions/ai-phone-arm64.zip` to the ROM build host.
From the root of the external checkout, extract it into a dedicated directory.

```sh
mkdir -p vendor/ai-phone
unzip ~/ai-phone-arm64.zip -d vendor/ai-phone
```

Include the following line in the selected product makefile. For the reference
emulator this is `device/generic/goldfish/64bitonly/product/sdk_phone64_arm64.mk`.

```make
$(call inherit-product, vendor/ai-phone/ai-phone.mk)
```

Check the module first, then rebuild the product image.

```sh
source build/envsetup.sh
lunch sdk_phone64_arm64-userdebug
m -j12 AIPhone
m -j12
```

After booting the rebuilt image on a clean emulator, run
`adb -e shell pm path dev.aiphone`. Expect a path under `/product/app/AIPhone/`.
Launch AI Phone and check that it still requests microphone access. The release
build requires provider configuration for live sessions. Keep credentials out
of the image.

Soong signs the APK with the product's default app certificate. Use appropriate
release signing keys for distributed images. This installs a regular product
app with its own UID and existing permission prompts. It does not grant privileged
permissions, register a framework service, or change the power gesture.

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
5. After changing offline mode, start voice once in the app to confirm the
   configuration and grant microphone access. Then try the shortcuts below.

## Voice shortcuts

* **Quick Settings** — expand the control panel, edit tiles and add **AI Phone**
  (waveform icon). Tap once to open the conversation and begin voice. Tap again
  to stop. Android may ask you to unlock before starting.
* **System assistant** — in model settings, select **Choose default assistant**
  and opt in through Android. On devices that route the assistant gesture to
  the default assistant, invoke it while unlocked. A second invocation stops
  the session. A screen-off press may only wake the display.

After setup, both shortcuts open a compact voice bar over the current app.
Opening the regular launcher icon still shows the full screen without starting
capture. Neither shortcut requests screenshots or foreground app content.

* **Compact** — tap the orb or up arrow to expand. The window leaves the rest
  of the screen touchable and needs no draw-over-other-apps permission.
* **Expanded** — start or stop video and switch cameras here. Tap the down
  arrow to collapse. If video is on, the bar indicates that capture continues.
* **Background** — tap minus to hide the bar. Switching apps or navigating to
  a new activity can also move the bar behind the current app. The conversation
  and any enabled camera continue, including with the display off. Tap the
  session notification to reopen controls without starting another session.

Use the red end button, notification stop action, headset control or shortcut
to end the session. Ending a shortcut session dismisses the window.

On the Android 12 AOSP emulator, long-press power assigned to the assistant
opened AI Phone from Settings, then returned to Settings on the next long press.
On the PGP110 running ColorOS 12.1 build PGP110_11_A.18, selecting AI Phone as
the default assistant and setting the Android long-press behavior to assistant
did not route physical presses to the app. The vendor power-key handler selects
the Breeno speech service. Use the Quick Settings tile on this build. The app
does not modify power-key settings or require OEM unlocking.

## Local perception

Open **Model settings → Perception and privacy** (模型设置 → 感知与隐私).
All sources start disabled or with an empty allowlist. Diagnostics stay local. The live backend can request permitted data when
**Share with live agents** is enabled. Requested data can
reach the configured model, and results may be spoken aloud.

* **Location** — allow a request, grant approximate or precise access and tap
  **Check current location**. The check shows accuracy without displaying
  coordinates. Android's location service must be on. There is no background
  location permission or polling.
* **Notifications** — Android's notification listener grant is broad. Select
  individual source apps separately. While the panel is open a diagnostic
  subscription counts new posts and updates. Only unlocked, same-user, allowed
  sources qualify. AI Phone, secret notifications and group summaries are
  excluded. The common code and password filter is heuristic and can both miss
  sensitive content and suppress ordinary numbers. The live backend retains admitted events in its in-memory conversation.

[PerceptionManager](app/src/main/java/dev/aiphone/PerceptionManager.kt) lives
in the Android app process. Call it on the main looper. `currentLocation` returns a cancellation handle and deliver one value or a reason
for unavailability unless cancelled.
`subscribe(Interest(...))` returns a handle whose `replace` changes the event
types and optional package subset immediately. `close` removes it. Posted events
include updates, identified by notification key. Removals contain metadata only.
No interests survive process death. The user allowlist always applies before
reading notification text. Subscribers must keep callbacks short.

## Launching apps

In **模型设置 → 感知与隐私 → 选择可打开的应用**, select the apps you want AI Phone to open. During a live session with the phone unlocked, try “打开美团”. Existing app selections carry over with launch-only permission.

For safety, you take over inside the app. AI Phone cannot inspect app screens, click, enter text or scroll. The assistant disables screen context and screenshots. The app declares no accessibility service. Android may restrict launches from the background, and accepting the launch request does not confirm which screen is visible.

Opening an app does not require sharing perception data. Subscribed notification previews and requested location data have separate opt-in controls. The emulator test opens a blank activity in a separate test APK and checks that retired commands are rejected.

## Live providers

Open **Model settings**. Enter the MOSS API key, backend API key, and the name
of a compatible Chat Completions model. Check the backend HTTPS URL and
reasoning effort before saving. For the debug build switch off **Offline
device test**, then start explicitly. Both providers can incur charges.
The release build omits the offline peers and requires a live configuration.

MOSS receives 16 kHz microphone PCM and optional rear or front camera H.264. The backend
can receive transcripts before delegation for speculative inference. The
backend owns the [phone tools](../docs/backend-tools.md). Map apps can be opened, but routing is left to the user.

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
device permissions on the emulator, exercise mock location, briefly configure
the assistant and notification listener, put its display to sleep, and deliberately
terminate the test app's agent process in the Binder-death case.

```sh
adb -s "$EMULATOR_SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$EMULATOR_SERIAL" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$EMULATOR_SERIAL" shell am instrument -w dev.aiphone.test/androidx.test.runner.AndroidJUnitRunner
```

On the Android 12 ARM64 emulator, all 14 instrumentation tests passed.
A separate 100-second display-off run kept the camera session and partial
wake lock active through renewal. After waking the display, long-pressing
power stopped the session and released both resources.

The PGP110 still needs a device test for tile invocation, screen-off camera
and microphone access, speaker echo cancellation, interruption, power use,
and authenticated sessions. The offline test verifies packet flow and session
control. It cannot assess speech quality or visual accuracy.
