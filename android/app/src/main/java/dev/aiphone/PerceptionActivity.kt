package dev.aiphone

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.*

/** Local controls. The diagnostic subscriber exists only while this screen is visible. */
class PerceptionActivity : Activity() {
    private val prefs by lazy { preferences(this) }
    private val manager by lazy { PerceptionManager.get(this) }
    private val Int.dp get() = (this * resources.displayMetrics.density).toInt()
    private lateinit var body: LinearLayout
    private lateinit var location: Switch
    private lateinit var result: TextView
    private lateinit var locate: Button
    private lateinit var access: TextView
    private lateinit var apps: Button
    private lateinit var count: TextView
    private var reading: AutoCloseable? = null
    private var diagnostics: Subscription? = null

    private fun text(id: Int, size: Int = 16) = TextView(this).apply {
        setText(id)
        textSize = size.toFloat()
        setPadding(0, 12.dp, 0, 8.dp)
        body.addView(this)
    }

    private fun button(id: Int, action: () -> Unit) = Button(this).apply {
        setText(id)
        isAllCaps = false
        minHeight = 52.dp
        setOnClickListener { action() }
        body.addView(this, LinearLayout.LayoutParams(-1, -2))
    }

    private fun toggle(id: Int) = Switch(this).apply {
        setText(id)
        textSize = 18f
        minHeight = 56.dp
        body.addView(this, LinearLayout.LayoutParams(-1, -2))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22.dp, 24.dp, 22.dp, 28.dp)
        }
        setContentView(ScrollView(this).apply { addView(body) })
        text(R.string.perception, 28)
        text(R.string.perception_help)
        toggle(R.string.share_perception).apply {
            isChecked = prefs.getBoolean(SHARE, false)
            setOnClickListener {
                prefs.edit().putBoolean(SHARE, isChecked).apply()
                prefs.resetHistory()
            }
        }
        text(R.string.share_help)
        location = toggle(R.string.location_access).apply {
            setOnClickListener {
                if (isChecked && !locationGranted()) {
                    requestPermissions(arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION), 1)
                } else enableLocation(isChecked)
            }
        }
        locate = button(R.string.check_location) {
            locate.isEnabled = false
            result.setText(R.string.locating)
            reading = manager.currentLocation { value ->
                locate.isEnabled = true
                result.text = when (value) {
                    is Reading.Value -> getString(R.string.fix_accuracy, value.data.accuracyMeters.toInt())
                    is Reading.Missing -> getString(R.string.location_unavailable)
                }
            }
        }
        result = text(R.string.location_help)
        text(R.string.notice_access, 20)
        text(R.string.notice_help)
        access = text(R.string.access_off)
        button(R.string.notification_settings) {
            startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        apps = button(R.string.choose_apps) { chooseApps() }
        count = text(R.string.notice_help)
        toggle(R.string.ui_access).apply {
            isChecked = prefs.getBoolean(PerceptionManager.UI_TREE, false)
            setOnClickListener {
                prefs.edit().putBoolean(PerceptionManager.UI_TREE, isChecked).apply()
                prefs.resetHistory()
            }
        }
        text(R.string.ui_help)
    }

    private fun locationGranted() = checkSelfPermission(ACCESS_COARSE_LOCATION) == PERMISSION_GRANTED

    private fun enableLocation(enabled: Boolean) {
        if (prefs.getBoolean(PerceptionManager.LOCATION, false) != enabled) prefs.resetHistory()
        prefs.edit().putBoolean(PerceptionManager.LOCATION, enabled).apply()
        location.isChecked = enabled
        locate.isEnabled = enabled
        if (!enabled) {
            reading?.close()
            result.setText(R.string.location_help)
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 1) enableLocation(locationGranted())
    }

    override fun onResume() {
        super.onResume()
        enableLocation(locationGranted() && prefs.getBoolean(PerceptionManager.LOCATION, false))
        val granted = getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(
            ComponentName(this, PhoneNotifications::class.java))
        access.setText(if (granted) R.string.access_on else R.string.access_off)
        count.visibility = if (granted) View.VISIBLE else View.GONE
        updateApps()
        if (granted) {
            var received = 0
            count.text = getString(R.string.notice_count, received)
            diagnostics = manager.subscribe(Interest(setOf(NoticeType.POSTED))) {
                count.text = getString(R.string.notice_count, ++received)
            }
        }
    }

    override fun onPause() {
        diagnostics?.close()
        diagnostics = null
        reading?.close()
        reading = null
        result.setText(R.string.location_help)
        super.onPause()
    }

    private fun allowed() = prefs.getStringSet(PerceptionManager.NOTIFICATION_APPS, emptySet()).orEmpty()
    private fun updateApps() {
        apps.text = getString(R.string.choose_apps, allowed().size)
    }

    @Suppress("DEPRECATION")
    private fun chooseApps() {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val options = packageManager.queryIntentActivities(intent, 0)
            .associate { it.activityInfo.packageName to it.loadLabel(packageManager).toString() }
            .minus(packageName).toMutableMap()
        val selected = allowed().toMutableSet()
        selected.forEach { options.putIfAbsent(it, it) }
        val rows = options.entries.sortedBy { it.value }
        AlertDialog.Builder(this).setTitle(R.string.notice_access)
            .setMultiChoiceItems(rows.map { it.value + "\n" + it.key }.toTypedArray(),
                BooleanArray(rows.size) { rows[it].key in selected }) { _, index, checked ->
                val key = rows[index].key
                if (checked) selected.add(key) else selected.remove(key)
            }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (allowed() != selected) prefs.resetHistory()
                prefs.edit().putStringSet(PerceptionManager.NOTIFICATION_APPS, selected).apply()
                updateApps()
            }.setNegativeButton(android.R.string.cancel, null).show()
    }
}
