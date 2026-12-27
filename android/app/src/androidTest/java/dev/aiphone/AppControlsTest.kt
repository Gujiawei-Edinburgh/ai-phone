package dev.aiphone

import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppControlsTest {
    @Test fun onlyLaunchApprovedAppsWithoutScreenAccess() {
        Assume.assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE == "goldfish")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val pkg = instrumentation.context.packageName
        val prefs = preferences(app)
        fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
        fun shell(command: String) =
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .use { it.readBytes().decodeToString().trim() }
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        val screen = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var reply: JSONObject? = null
        lateinit var bridge: WakePerception
        main { bridge = WakePerception(app, false) { _, json -> reply = JSONObject(json) } }
        var seq = 0L
        fun call(method: String): JSONObject {
            val args = JSONObject().put("delegation_id", "d").put("app_id", pkg)
            reply = null
            main { bridge.request(++seq, JSONObject().put("method", method).put("args", args).toString()) }
            return checkNotNull(reply) { "No reply for $method" }
        }
        try {
            prefs.edit().putBoolean(SHARE, true).remove(LAUNCH_APPS).commit()
            for (name in listOf("GetUiTree", "Click", "Scroll", "SetText", "Back")) {
                assertEquals("unknown_method", call(name).optString("error"))
            }
            assertEquals("permission_denied", call("OpenApp").optString("error"))
            prefs.edit().putBoolean(SHARE, false).putStringSet(LAUNCH_APPS, setOf(pkg)).commit()
            assertEquals("sharing_disabled", call("GetCurrentLocation").optString("error"))
            val launch = call("OpenApp")
            assertTrue(launch.toString(), launch.optBoolean("requested"))
            assertEquals(1, launch.length())
            SystemClock.sleep(900)
            assertTrue(shell("dumpsys activity activities | grep mResumedActivity").contains(pkg))
            prefs.edit().remove(LAUNCH_APPS).commit()
            assertEquals("permission_denied", call("OpenApp").optString("error"))
        } finally {
            main { bridge.close(); screen.finish() }
            prefs.edit().remove(SHARE).remove(LAUNCH_APPS).commit()
        }
    }
}
