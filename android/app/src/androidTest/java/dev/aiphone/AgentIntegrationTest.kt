package dev.aiphone

import android.Manifest.permission.CAMERA
import android.Manifest.permission.RECORD_AUDIO
import android.app.NotificationManager
import android.app.ActivityManager
import android.content.Intent
import android.media.AudioManager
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

    @Test fun audioOnlyThenRestartAndStop() {
        repeat(2) {
            AgentManagerService.start(context, Mode(video = false, offline = true))
            val current = awaitState(Phase.ACTIVE)
            assertFalse(current.mode.video)
            AgentManagerService.start(context, Mode(video = true, offline = true))
            SystemClock.sleep(200)
            assertEquals(current, AgentManagerService.session)
            AgentManagerService.stop(context)
            assertEquals(0, awaitState(Phase.IDLE).error)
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
