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
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import org.json.JSONObject
import java.net.URI

internal fun permissions(mode: Mode) = buildList {
    add(RECORD_AUDIO)
    if (mode.video) add(CAMERA)
}
fun Context.canCapture(mode: Mode) = permissions(mode).all { checkSelfPermission(it) == PERMISSION_GRANTED }

private const val GREEN = 0xff006454.toInt()
private const val INK = 0xff142e2a.toInt()

class SettingsActivity : Activity() {
    private val Int.dp get() = (this * resources.displayMetrics.density).toInt()
    private lateinit var body: LinearLayout

    private fun label(res: Int, size: Int = 17, top: Int = 12) = TextView(this).apply {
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

    private fun action(res: Int, primary: Boolean = false, click: () -> Unit) =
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

    private fun message(id: Int) = Toast.makeText(this, id, Toast.LENGTH_LONG).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dp, 32.dp, 24.dp, 32.dp)
        }
        setContentView(ScrollView(this).apply { addView(body) })
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        label(R.string.settings, 30, 0)
        action(R.string.perception) {
            startActivity(Intent(this, PerceptionActivity::class.java))
        }
        if (BuildConfig.DEBUG) {
            body.addView(Switch(this).apply {
                setText(R.string.offline)
                minHeight = 60.dp
                isChecked = preferences(context).mode().offline
                setOnCheckedChangeListener { _, checked ->
                    preferences(context).edit().putBoolean("offline", checked).remove("configured").apply()
                }
            })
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
