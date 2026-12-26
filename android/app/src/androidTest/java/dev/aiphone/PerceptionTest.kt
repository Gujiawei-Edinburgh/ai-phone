package dev.aiphone

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Synthetic data on a disposable Android 12 emulator only. */
@RunWith(AndroidJUnit4::class)
class PerceptionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val ui = instrumentation.uiAutomation
    private val prefs = preferences(app)
    private lateinit var screen: MainActivity
    private lateinit var manager: PerceptionManager

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).use { it.readBytes().decodeToString().trim() }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    @Before fun setup() {
        Assume.assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE == "goldfish")
        shell("input keyevent KEYCODE_WAKEUP")
        screen = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as MainActivity
        main { manager = PerceptionManager.get(app) }
    }

    @After fun cleanup() {
        if (!::screen.isInitialized) return
        prefs.edit().remove(SHARE).remove(PerceptionManager.UI_TREE).remove(PerceptionManager.LOCATION)
            .remove(PerceptionManager.NOTIFICATION_APPS).commit()
        main { screen.finish() }
    }

    @Test fun localControlsAreOptIn() {
        val controls = instrumentation.startActivitySync(Intent(app, PerceptionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            main {
                val views = ArrayList<android.view.View>()
                controls.window.decorView.findViewsWithText(views, app.getString(R.string.ui_access),
                    android.view.View.FIND_VIEWS_WITH_TEXT)
                val toggle = views.single() as android.widget.Switch
                assertFalse(toggle.isChecked)
                toggle.performClick()
                assertTrue(prefs.getBoolean(PerceptionManager.UI_TREE, false))
                toggle.performClick()
                assertFalse(prefs.getBoolean(PerceptionManager.UI_TREE, true))
                assertEquals(Phase.IDLE, AgentManagerService.session.phase)
            }
        } finally {
            main { controls.finish() }
        }
    }

    @Test fun disabledSourcesDoNotRead() {
        main {
            var results = 0
            manager.currentLocation { assertEquals(Reading.Missing(Unavailable.DISABLED), it); results++ }
            manager.uiTree { assertEquals(Reading.Missing(Unavailable.DISABLED), it); results++ }
            assertEquals(2, results)
            val sub = manager.subscribe(Interest(setOf(NoticeType.POSTED))) { fail("not allowed") }
            manager.notification(NoticeType.POSTED, "unapproved") { error("must not read") }
            sub.close()
        }
    }

    @Test fun notificationDeliveryHonorsBothFilters() {
        val component = "dev.aiphone/.PhoneNotifications"
        val queue = LinkedBlockingQueue<Notice>()
        lateinit var sub: Subscription
        val source = "com.android.shell"
        main {
            prefs.edit().putStringSet(PerceptionManager.NOTIFICATION_APPS, setOf(source)).apply()
            sub = manager.subscribe(Interest(setOf(NoticeType.POSTED), setOf(source))) { queue.offer(it) }
        }
        try {
            shell("cmd notification allow_listener $component")
            SystemClock.sleep(1200)
            shell("cmd notification post -t Synthetic perception hello")
            val message = checkNotNull(queue.poll(5, TimeUnit.SECONDS)) { "No synthetic post" }
            assertEquals("hello", message.text)
            assertEquals("Synthetic", message.title)
            shell("cmd notification post -t Synthetic perception 'OTP 112233'")
            assertNull(queue.poll(500, TimeUnit.MILLISECONDS))
            main { sub.replace(Interest(setOf(NoticeType.REMOVED))) }
            shell("cmd notification post -t Synthetic perception update")
            assertNull(queue.poll(500, TimeUnit.MILLISECONDS))
            main {
                sub.replace(Interest(setOf(NoticeType.POSTED)))
                prefs.edit().remove(PerceptionManager.NOTIFICATION_APPS).apply()
            }
            shell("cmd notification post -t Synthetic perception blocked")
            assertNull(queue.poll(500, TimeUnit.MILLISECONDS))
        } finally {
            main { sub.close() }
            shell("cmd notification disallow_listener $component")
        }
    }

    private fun command(method: String, args: JSONObject = JSONObject()) =
        JSONObject().put("method", method).put("args", args).toString()

    @Test fun watchToolsAreOptInScopedAndDoNotDuplicateOverlappingWatches() {
        val component = "dev.aiphone/.PhoneNotifications"
        val source = "com.android.shell"
        val queue = LinkedBlockingQueue<JSONObject>()
        val watch = command("RegisterInterest", JSONObject(
            """{"interest":"notification.posted:com.android.shell","registration_id":"reg1"}"""))
        lateinit var bridge: WakePerception
        fun next() = checkNotNull(queue.poll(3, TimeUnit.SECONDS))
        try {
            shell("cmd notification allow_listener $component")
            SystemClock.sleep(900)
            main {
                bridge = WakePerception(app, false) { _, payload -> queue.offer(JSONObject(payload)) }
                bridge.request(1, watch)
                prefs.edit().putBoolean(SHARE, true).apply()
                bridge.request(2, watch)
                prefs.edit().putStringSet(PerceptionManager.NOTIFICATION_APPS, setOf(source)).apply()
                bridge.request(3, watch)
                bridge.request(4, watch.replace("reg1", "reg2"))
            }
            assertEquals("sharing_disabled", next().getString("error"))
            assertEquals("permission_denied", next().getString("error"))
            val first = next().getString("registration_id")
            val second = next().getString("registration_id")
            shell("cmd notification post -t Synthetic online hello")
            val post = next()
            assertEquals("hello", post.getString("text"))
            assertEquals(2, post.getJSONArray("registration_ids").length())
            assertEquals("reg1", first)
            main { bridge.request(3, "") }
            shell("cmd notification post -t Synthetic online updated")
            val update = next()
            assertEquals(1, update.getJSONArray("registration_ids").length())
            assertEquals(second, update.getJSONArray("registration_ids").getString(0))
            assertEquals(post.getString("notice_id"), update.getString("notice_id"))
            assertEquals(2, update.getInt("revision"))
            main { bridge.close() }
            shell("cmd notification post -t Synthetic online ignored")
            assertNull(queue.poll(600, TimeUnit.MILLISECONDS))
        } finally {
            main { bridge.close() }
            shell("cmd notification disallow_listener $component")
        }
    }

    @Test fun oneLocationAndCancellation() {
        ui.grantRuntimePermission(app.packageName, ACCESS_COARSE_LOCATION)
        ui.grantRuntimePermission(app.packageName, ACCESS_FINE_LOCATION)
        prefs.edit().putBoolean(PerceptionManager.LOCATION, true).apply()
        val queue = LinkedBlockingQueue<Reading<Position>>()
        shell("cmd appops set com.android.shell android:mock_location allow")
        try {
            shell("cmd location providers add-test-provider fused")
            shell("cmd location providers set-test-provider-enabled fused true")
            main {
                manager.currentLocation { queue.offer(it) }.close()
                manager.currentLocation { queue.offer(it) }
            }
            shell("cmd location providers set-test-provider-location fused --location 12.34,56.78")
            val result = queue.poll(17, TimeUnit.SECONDS)
            assertTrue("Location failed: " + (result as? Reading.Missing)?.reason, result is Reading.Value)
            val fix = (result as Reading.Value).data
            assertEquals(12.34, fix.latitude, 0.001)
            assertEquals(56.78, fix.longitude, 0.001)
            assertNull(queue.poll(300, TimeUnit.MILLISECONDS))
            val results = LinkedBlockingQueue<JSONObject>()
            main {
                prefs.edit().putBoolean(SHARE, true).apply()
                WakePerception(app, false) { _, value -> results.offer(JSONObject(value)) }
                    .request(1, command("GetCurrentLocation"))
            }
            shell("cmd location providers set-test-provider-location fused --location 12.34,56.78")
            assertEquals(12.34, results.poll(16, TimeUnit.SECONDS)!!.getDouble("latitude"), 0.001)
        } finally {
            shell("cmd location providers remove-test-provider fused")
            shell("cmd appops set com.android.shell android:mock_location default")
        }
    }

    @Test fun assistantProvidesFreshStructureWithoutStartingVoice() {
        val original = shell("settings get secure voice_interaction_service")
        val queue = LinkedBlockingQueue<Reading<UiTree>>()
        try {
            shell("settings put secure voice_interaction_service dev.aiphone/.PhoneAssistant")
            SystemClock.sleep(1200)
            prefs.edit().putBoolean(PerceptionManager.UI_TREE, true).apply()
            main {
                manager.uiTree { queue.offer(it) }
                manager.uiTree { assertEquals(Reading.Missing(Unavailable.BUSY), it) }
            }
            val result = queue.poll(7, TimeUnit.SECONDS)
            assertTrue("Assist failed: " + (result as? Reading.Missing)?.reason, result is Reading.Value)
            val tree = (result as Reading.Value).data
            assertEquals(app.packageName, tree.packageName)
            fun hasStart(node: UiNode): Boolean =
                node.text == app.getString(R.string.start) || node.children.any(::hasStart)
            assertTrue(tree.roots.any(::hasStart))
            val results = LinkedBlockingQueue<JSONObject>()
            lateinit var bridge: WakePerception
            main {
                prefs.edit().putBoolean(SHARE, true).apply()
                bridge = WakePerception(app, false) { _, value -> results.offer(JSONObject(value)) }
                bridge.request(1, command("GetUiTree", JSONObject().put("expected_package", "other.app")))
            }
            assertEquals("wrong_app", results.poll(7, TimeUnit.SECONDS)!!.getString("error"))
            main { bridge.request(2, command("GetUiTree", JSONObject().put("expected_package", app.packageName))) }
            val snapshot = results.poll(7, TimeUnit.SECONDS)!!
            assertEquals(app.packageName, snapshot.getString("package"))
            assertTrue(snapshot.getJSONArray("roots").length() > 0)
            main { bridge.close() }
            assertEquals(Phase.IDLE, AgentManagerService.session.phase)
            assertTrue(shell("dumpsys voiceinteraction").contains("mDisabledShowContext=3"))
        } finally {
            val resolver = app.contentResolver
            ui.adoptShellPermissionIdentity(android.Manifest.permission.WRITE_SECURE_SETTINGS)
            try {
                android.provider.Settings.Secure.putString(resolver, "voice_interaction_service",
                    original.takeUnless { it == "null" })
            } finally {
                ui.dropShellPermissionIdentity()
            }
        }
    }
}
