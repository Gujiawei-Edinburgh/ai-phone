package dev.aiphone

import android.Manifest.permission.CAMERA
import android.Manifest.permission.RECORD_AUDIO
import android.app.NotificationManager
import android.app.ActivityManager
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Run on a disposable ARM64 emulator only. Never uses the live configuration. */
@RunWith(AndroidJUnit4::class)
class AgentIntegrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ui = instrumentation.uiAutomation
    private val power = context.getSystemService(PowerManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private lateinit var activity: MainActivity

    @Before fun prepare() {
        Assume.assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE == "goldfish")
        for (permission in listOf(RECORD_AUDIO, CAMERA)) {
            ui.grantRuntimePermission(context.packageName, permission)
        }
        activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as MainActivity
        instrumentation.waitForIdleSync()
    }

    private fun awaitState(phase: Phase, timeout: Long = 15_000): Session {
        val end = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < end) {
            val state = AgentManagerService.session
            if (state.phase == phase) return state
            if (state.error != 0 && phase != Phase.STARTING) fail(context.getString(state.error))
            SystemClock.sleep(50)
        }
        throw AssertionError("Expected $phase, got ${AgentManagerService.session}")
    }

    @After fun cleanup() {
        if (!::activity.isInitialized) return
        if (!power.isInteractive) shell("input keyevent KEYCODE_WAKEUP")
        if (AgentManagerService.session.phase != Phase.IDLE) {
            AgentManagerService.stop(context)
            awaitState(Phase.IDLE)
        }
        activity.finish()
    }

    private fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).use { it.readBytes() }
    }

    private fun tap(label: Int, screen: android.app.Activity = activity) {
        instrumentation.runOnMainSync {
            val controls = ArrayList<android.view.View>()
            screen.window.decorView.findViewsWithText(controls, context.getString(label),
                android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
            assertTrue(controls.single { it.isShown }.performClick())
        }
    }

    @Test fun compactExpandedAndBackgroundKeepOneSession() {
        AgentManagerService.start(context, Mode(video = false, offline = true))
        val session = awaitState(Phase.ACTIVE)
        fun reopen(): android.app.Activity {
            val monitor = instrumentation.addMonitor(InvocationActivity::class.java.name, null, false)
            notifications.activeNotifications.single { it.id == 1 }.notification.contentIntent.send()
            return checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 5000))
        }
        val compact = reopen()
        tap(R.string.expand, compact)
        tap(R.string.compact, compact)
        tap(R.string.background_voice, compact)
        assertTrue(compact.isFinishing || compact.isDestroyed)
        assertEquals(session, AgentManagerService.session)

        val restored = reopen()
        assertEquals(session, AgentManagerService.session)
        tap(R.string.stop, restored)
        assertEquals(0, awaitState(Phase.IDLE).error)
    }

    @Test fun privateInvocationStartsVoiceAndDismissesOnStop() {
        val prefs = preferences(context)
        val old = prefs.all
        try {
            prefs.edit().putBoolean("offline", true).putBoolean("configured", true).apply()
            val intent = Intent(context, InvocationActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            assertFalse(context.packageManager.getActivityInfo(intent.component!!, 0).exported)
            val invoked = instrumentation.startActivitySync(intent)
            val session = awaitState(Phase.ACTIVE)
            assertEquals(Mode(video = false, offline = true), session.mode)
            val reopen = notifications.activeNotifications.single { it.id == 1 }.notification.contentIntent
            AgentManagerService.stop(context)
            awaitState(Phase.IDLE)
            instrumentation.waitForIdleSync()
            reopen.send()
            SystemClock.sleep(800)
            assertEquals(Phase.IDLE, AgentManagerService.session.phase)
            assertTrue(invoked.isFinishing || invoked.isDestroyed)
        } finally {
            val edit = prefs.edit()
            for (key in listOf("offline", "configured")) {
                if (old.containsKey(key)) edit.putBoolean(key, old[key] as Boolean) else edit.remove(key)
            }
            edit.apply()
        }
    }

    @Test fun audioOnlyThenRestartAndStop() {
        repeat(2) {
            AgentManagerService.start(context, Mode(video = false, offline = true))
            val current = awaitState(Phase.ACTIVE)
            assertFalse(current.mode.video)
            AgentManagerService.start(context, Mode(video = true, offline = true))
            SystemClock.sleep(200)
            assertEquals(current, AgentManagerService.session)
            assertEquals(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                context.getSystemService(AudioManager::class.java).communicationDevice?.type)
            AgentManagerService.stop(context)
            assertEquals(0, awaitState(Phase.IDLE).error)
        }
    }

    @Test fun switchCamerasWithoutRestartingVoice() {
        AgentManagerService.start(context, Mode(video = false, offline = true))
        val id = awaitState(Phase.ACTIVE).id
        val cameras = context.getSystemService(CameraManager::class.java)
        val busy = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val callback = object : CameraManager.AvailabilityCallback() {
            override fun onCameraUnavailable(cameraId: String) { busy.add(cameraId) }
            override fun onCameraAvailable(cameraId: String) { busy.remove(cameraId) }
        }
        fun awaitFrames(front: Boolean) {
            val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val lens = cameras.cameraIdList.first {
                cameras.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == facing
            }
            var previous = 0L
            val deadline = SystemClock.elapsedRealtime() + 8000
            while (SystemClock.elapsedRealtime() < deadline) {
                val state = AgentManagerService.session
                assertEquals(id, state.id)
                assertEquals(front, state.front)
                assertTrue(state.mode.video)
                var timestamp = 0L
                instrumentation.runOnMainSync {
                    val view = activity.window.decorView.findViewWithTag<android.view.TextureView>("preview")
                    timestamp = view?.surfaceTexture?.timestamp ?: 0L
                }
                if (lens in busy && previous > 0 && timestamp > previous) return
                previous = if (lens in busy) timestamp else 0L
                SystemClock.sleep(120)
            }
            fail("No moving preview for front=$front")
        }
        cameras.registerAvailabilityCallback(context.mainExecutor, callback)
        try {
            tap(R.string.video)
            awaitFrames(false)
            tap(R.string.flip_front)
            awaitFrames(true)
            tap(R.string.flip_back)
            awaitFrames(false)
            tap(R.string.video_off)
            SystemClock.sleep(600)
            assertFalse(AgentManagerService.session.mode.video)
            assertEquals(id, awaitState(Phase.ACTIVE).id)
            assertTrue(busy.isEmpty())
        } finally {
            cameras.unregisterAvailabilityCallback(callback)
        }
    }

    @Test fun cameraAndAudioSurviveDisplaySleepThenNotificationStopsSession() {
        AgentManagerService.start(context, Mode(video = true, offline = true))
        val current = awaitState(Phase.ACTIVE)
        // Wait beyond the media watchdog. Frozen camera or mic must end the session.
        shell("input keyevent KEYCODE_SLEEP")
        SystemClock.sleep(13_000)
        assertFalse(power.isInteractive)
        assertEquals(current, AgentManagerService.session)
        notifications.activeNotifications.single { it.id == 1 }.notification.actions.single()
            .actionIntent.send()
        assertEquals(0, awaitState(Phase.IDLE).error)
        SystemClock.sleep(300)
        assertTrue(notifications.activeNotifications.none { it.id == 1 })
    }

    @Test fun headsetButtonCanStopWithScreenOff() {
        AgentManagerService.start(context, Mode(video = false, offline = true))
        awaitState(Phase.ACTIVE)
        shell("input keyevent KEYCODE_SLEEP")
        SystemClock.sleep(1200)
        assertFalse(power.isInteractive)
        val audio = context.getSystemService(AudioManager::class.java)
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            audio.dispatchMediaKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_HEADSETHOOK))
        }
        assertEquals(0, awaitState(Phase.IDLE, 5000).error)
        assertFalse(power.isInteractive)
    }

    @Test fun stopDuringStartupAndIgnorePreviousNotification() {
        AgentManagerService.start(context, Mode(video = true, offline = true))
        awaitState(Phase.STARTING)
        AgentManagerService.stop(context)
        assertEquals(0, awaitState(Phase.IDLE).error)
        AgentManagerService.start(context, Mode(video = false, offline = true))
        awaitState(Phase.ACTIVE)
        val previous = notifications.activeNotifications.single { it.id == 1 }
            .notification.actions.single().actionIntent
        previous.send()
        awaitState(Phase.IDLE)
        AgentManagerService.start(context, Mode(video = false, offline = true))
        val current = awaitState(Phase.ACTIVE)
        previous.send()
        SystemClock.sleep(500)
        assertEquals(current, AgentManagerService.session)
    }

    @Test fun runtimeDeathTearsDownTheManagerWithoutAutomaticCaptureRestart() {
        AgentManagerService.start(context, Mode(video = false, offline = true))
        awaitState(Phase.ACTIVE)
        val runtime = context.getSystemService(ActivityManager::class.java).runningAppProcesses
            .single { it.processName == context.packageName + ":agent" }
        assertEquals(android.os.Process.myUid(), runtime.uid)
        assertNotEquals(android.os.Process.myPid(), runtime.pid)
        android.os.Process.killProcess(runtime.pid)
        assertEquals(R.string.error_service, awaitState(Phase.IDLE).error)
        SystemClock.sleep(500)
        assertTrue(notifications.activeNotifications.none { it.id == 1 })
        AgentManagerService.start(context, Mode(video = false, offline = true))
        awaitState(Phase.STARTING)
        awaitState(Phase.ACTIVE)
    }

    @Test fun keystoreRoundTripAndRemoval() {
        Assume.assumeFalse(Settings.exists(context))
        val sample = "local-test-" + SystemClock.elapsedRealtimeNanos()
        try {
            Settings.save(context, sample)
            assertEquals(sample, Settings.read(context))
            val encrypted = java.io.File(context.noBackupFilesDir, "providers").readBytes()
            assertFalse(encrypted.decodeToString().contains(sample))
        } finally {
            Settings.forget(context)
        }
        assertFalse(Settings.exists(context))
    }
}
