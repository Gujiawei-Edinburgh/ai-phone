package dev.aiphone

import android.Manifest.permission.*
import android.app.Activity
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import org.json.JSONObject
import java.net.URI

private fun permissions(mode: Mode) = buildList {
    add(RECORD_AUDIO)
    if (mode.video) add(CAMERA)
}
fun Context.canCapture(mode: Mode) = permissions(mode).all { checkSelfPermission(it) == PERMISSION_GRANTED }

private const val GREEN = 0xff006454.toInt()
private const val INK = 0xff142e2a.toInt()

abstract class Screen : Activity() {
    protected val Int.dp get() = (this * resources.displayMetrics.density).toInt()
    protected lateinit var body: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dp, 32.dp, 24.dp, 32.dp)
        }
        setContentView(ScrollView(this).apply { addView(body) })
    }

    protected fun label(res: Int, size: Int = 17, top: Int = 12) = TextView(this).apply {
        setText(res)
        setTextColor(INK)
        textSize = size.toFloat()
        if (size >= 24) {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isAccessibilityHeading = true
        }
        setLineSpacing(0f, 1.12f)
        setPadding(0, top.dp, 0, 4.dp)
        body.addView(this)
    }

    protected fun action(res: Int, primary: Boolean = false, click: () -> Unit) =
        Button(this).apply {
            isAllCaps = false
            setText(res)
            textSize = if (primary) 21f else 17f
            minHeight = if (primary) 68.dp else 54.dp
            setTextColor(if (primary) Color.WHITE else GREEN)
            setPadding(16.dp, 12.dp, 16.dp, 12.dp)
            background = GradientDrawable().apply {
                cornerRadius = 16.dp.toFloat()
                setColor(if (primary) GREEN else 0xffe0eee9.toInt())
            }
            setOnClickListener { click() }
            body.addView(this, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = if (primary) 24.dp else 12.dp
            })
        }

    protected fun message(id: Int) = Toast.makeText(this, id, Toast.LENGTH_LONG).show()
}

class MainActivity : Screen() {
    private lateinit var status: TextView
    private lateinit var error: TextView
    private lateinit var info: TextView
    private lateinit var toggle: Button
    private lateinit var video: Switch
    private lateinit var offline: Switch
    private lateinit var settings: Button
    private var requested: Mode? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        label(R.string.app_name, 20, 0).apply {
            setTextColor(GREEN)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_phone, 0, 0, 0)
            compoundDrawablePadding = 12.dp
            gravity = Gravity.CENTER_VERTICAL
        }
        status = label(R.string.idle, 34, 28).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        error = label(R.string.error_runtime).apply {
            setTextColor(0xff982d22.toInt())
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        }
        info = label(R.string.live_info)
        toggle = action(R.string.start, true) {
            if (AgentManagerService.session.phase == Phase.IDLE) requestStart()
            else AgentManagerService.stop(this)
        }
        video = option(R.string.video, "video")
        offline = option(R.string.offline, "offline").apply {
            if (!BuildConfig.DEBUG) visibility = View.GONE
        }
        settings = action(R.string.settings) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        val roles = getSystemService(RoleManager::class.java)
        if (roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
            action(R.string.assistant) {
                val request = if (roles.isRoleHeld(RoleManager.ROLE_ASSISTANT))
                    Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS)
                else roles.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
                runCatching { startActivity(request) }
                    .onFailure { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
            }
            label(R.string.assistant_info, 15, 18)
        }
    }

    private fun option(res: Int, key: String) = Switch(this).apply {
        setText(res)
        textSize = 18f
        setTextColor(INK)
        minHeight = 64.dp
        isChecked = preferences(context).getBoolean(key, true)
        setOnCheckedChangeListener { _, checked ->
            preferences(context).edit().putBoolean(key, checked).remove("configured").apply()
            render(AgentManagerService.session)
        }
        body.addView(this)
    }

    override fun onStart() {
        super.onStart()
        AgentManagerService.listener = ::render
        render(AgentManagerService.session)
    }

    override fun onStop() {
        AgentManagerService.listener = null
        super.onStop()
    }

    private fun render(session: Session) {
        val idle = session.phase == Phase.IDLE
        val mode = if (idle) preferences(this).mode() else session.mode
        status.setText(when (session.phase) {
            Phase.IDLE -> R.string.idle
            Phase.STARTING -> R.string.starting
            Phase.ACTIVE -> R.string.active
            Phase.STOPPING -> R.string.stopping
        })
        error.visibility = if (session.error == 0) View.GONE else View.VISIBLE
        if (session.error != 0) error.setText(session.error)
        info.setText(if (mode.offline) R.string.test_info else R.string.live_info)
        toggle.setText(if (idle) R.string.start else R.string.stop)
        toggle.isEnabled = session.phase != Phase.STOPPING
        listOf(video, offline, settings).forEach {
            it.isEnabled = idle
            it.alpha = if (idle) 1f else 0.6f
        }
    }

    private fun requestStart() {
        val mode = preferences(this).mode()
        if (!mode.offline && !Settings.exists(this)) {
            message(R.string.error_settings)
            return
        }
        val needed = permissions(mode).toMutableList()
        if (Build.VERSION.SDK_INT >= 33) needed.add(POST_NOTIFICATIONS)
        val missing = needed.filter { checkSelfPermission(it) != PERMISSION_GRANTED }
        if (missing.isEmpty()) begin(mode)
        else {
            requested = mode
            requestPermissions(missing.toTypedArray(), 1)
        }
    }

    private fun begin(mode: Mode) {
        if (!canCapture(mode)) return message(R.string.error_permission)
        preferences(this).edit().putBoolean("configured", true).apply()
        AgentManagerService.start(this, mode)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        val mode = requested ?: return
        requested = null
        if (code == 1 && results.isNotEmpty()) begin(mode)
    }
}

class SettingsActivity : Screen() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        label(R.string.settings, 30, 0)
        label(R.string.settings_info)
        fun field(res: Int, value: String = "", password: Boolean = false): EditText {
            val label = label(res, 15)
            return EditText(this).apply {
                id = View.generateViewId()
                label.labelFor = id
                isSingleLine = true
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                inputType = InputType.TYPE_CLASS_TEXT or if (password)
                    InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setText(value)
                minHeight = 52.dp
                body.addView(this)
            }
        }
        val moss = field(R.string.moss, password = true)
        val backend = field(R.string.backend, password = true)
        val model = field(R.string.model)
        val url = field(R.string.url, "https://api.deepseek.com")
        val effort = field(R.string.effort, "high")
        action(R.string.save, true) {
            val endpoint = runCatching { URI(url.text.toString().trimEnd('/')) }.getOrNull()
            if (moss.text.isBlank() || backend.text.isBlank() || model.text.isBlank() ||
                endpoint?.scheme != "https" || endpoint.host == null || endpoint.userInfo != null ||
                endpoint.query != null || endpoint.fragment != null) {
                message(R.string.settings_error)
            } else {
                val json = JSONObject().put("moss_key", moss.text.toString().trim())
                    .put("backend_key", backend.text.toString().trim())
                    .put("backend_model", model.text.toString().trim())
                    .put("backend_url", endpoint.toString())
                    .put("reasoning_effort", effort.text.toString().trim())
                runCatching { Settings.save(this, json.toString()) }
                    .onSuccess { finish() }.onFailure { message(R.string.save_error) }
            }
        }
        action(R.string.forget) {
            runCatching { Settings.forget(this) }
                .onSuccess { finish() }.onFailure { message(R.string.save_error) }
        }
    }
}
