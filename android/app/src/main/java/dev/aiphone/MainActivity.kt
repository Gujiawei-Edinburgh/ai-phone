package dev.aiphone

import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.view.*
import android.widget.*
import android.widget.LinearLayout.LayoutParams

open class MainActivity : Activity() {
    protected val Int.dp get() = (this * resources.displayMetrics.density).toInt()
    private val ink = 0xff16181c.toInt()
    private val grey = 0xffeaedf2.toInt()
    private lateinit var orb: VoiceOrb
    private lateinit var stage: FrameLayout
    private lateinit var status: TextView
    private lateinit var info: TextView
    private lateinit var collapse: ImageButton
    protected lateinit var column: LinearLayout
    private lateinit var timer: Chronometer
    private lateinit var settings: ImageButton
    private lateinit var camera: ImageButton
    private lateinit var flip: ImageButton
    private lateinit var end: ImageButton
    private lateinit var start: Button
    private var texture: TextureView? = null
    private var requested: Mode? = null
    private var requestedId = 0L

    protected fun pill(color: Int) = RippleDrawable(ColorStateList.valueOf(0x33777777),
        GradientDrawable().apply { setColor(color); cornerRadius = 40.dp.toFloat() }, null)

    protected fun icon(image: Int, description: Int, click: () -> Unit) = ImageButton(this).apply {
        setImageResource(image)
        background = pill(grey)
        contentDescription = getString(description)
        setOnClickListener { click() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        column = LinearLayout(this).apply {
            setBackgroundColor(0xfffafbfd.toInt())
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(16.dp, 8.dp, 16.dp, 20.dp)
        }
        setContentView(column)
        val header = FrameLayout(this)
        column.addView(header, LayoutParams(-1, 52.dp))
        header.addView(TextView(this).apply {
            setText(R.string.app_name)
            setTextColor(ink)
            textSize = 20f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8.dp, 0, 0, 0)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_wave, 0, 0, 0)
            compoundDrawablePadding = 10.dp
        })
        settings = icon(R.drawable.ic_sliders, R.string.settings) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }.apply { background = pill(Color.TRANSPARENT) }
        timer = Chronometer(this).apply { textSize = 16f; gravity = Gravity.CENTER }
        header.addView(settings, FrameLayout.LayoutParams(48.dp, 48.dp, Gravity.END))
        header.addView(timer, FrameLayout.LayoutParams(-2, -1, Gravity.END).apply { marginEnd = 48.dp })
        collapse = icon(R.drawable.ic_collapse, R.string.compact) { compact() }
            .apply { background = pill(Color.TRANSPARENT) }
        header.addView(collapse, FrameLayout.LayoutParams(48.dp, 48.dp, Gravity.END))
        stage = FrameLayout(this)
        column.addView(stage, LayoutParams(-1, 0, 1f).apply { setMargins(0, 12.dp, 0, 12.dp) })
        orb = VoiceOrb(this)
        stage.addView(orb)
        status = TextView(this).apply {
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(ink)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        column.addView(status)
        info = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(12.dp, 8.dp, 12.dp, 0)
            setLineSpacing(2.dp.toFloat(), 1f)
        }
        column.addView(info)
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER }
        column.addView(controls, LayoutParams(-1, -2).apply { topMargin = 24.dp })
        camera = icon(R.drawable.ic_camera, R.string.video) {
            val session = AgentManagerService.session
            if (session.mode.video) AgentManagerService.camera(false) else request(true)
        }
        flip = icon(R.drawable.ic_flip, R.string.flip_front) {
            AgentManagerService.camera(true, !AgentManagerService.session.front)
        }
        end = icon(R.drawable.ic_end, R.string.stop) {
            AgentManagerService.stop(this)
        }.apply { setColorFilter(Color.WHITE); background = pill(0xffde3545.toInt()) }
        start = Button(this).apply {
            setText(R.string.start)
            textSize = 17f
            isAllCaps = false
            background = pill(ink)
            setTextColor(Color.WHITE)
            setPadding(24.dp, 0, 24.dp, 0)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_wave, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(Color.WHITE)
            compoundDrawablePadding = 12.dp
            setOnClickListener { request(false) }
        }
        controls.addView(camera, LayoutParams(64.dp, 64.dp))
        controls.addView(flip, LayoutParams(64.dp, 64.dp).apply { marginStart = 16.dp })
        controls.addView(end, LayoutParams(64.dp, 64.dp).apply { marginStart = 16.dp })
        controls.addView(start, LayoutParams(-2, 64.dp).apply { marginStart = 16.dp })
    }

    protected open fun compact() {
        val session = AgentManagerService.session
        if (session.phase == Phase.IDLE) return
        startActivity(InvocationActivity.resumeIntent(this, session.id))
        finish()
    }

    override fun onStart() {
        super.onStart()
        AgentManagerService.observe(::render)
    }

    override fun onStop() {
        AgentManagerService.removeObserver(::render)
        timer.stop()
        orb.animateSession(false)
        showPreview(false)
        super.onStop()
    }

    protected open fun render(session: Session) {
        val idle = session.phase == Phase.IDLE
        val active = session.phase == Phase.ACTIVE
        val mode = if (idle) preferences(this).mode() else session.mode
        val video = active && mode.video
        fun View.show(visible: Boolean) { visibility = if (visible) View.VISIBLE else View.GONE }
        settings.show(idle)
        collapse.show(!idle)
        timer.show(!idle)
        if (idle) timer.stop() else {
            timer.base = session.id / 1_000_000
            timer.start()
        }
        start.show(idle)
        end.show(!idle)
        end.isEnabled = session.phase != Phase.STOPPING
        camera.isEnabled = idle || active
        camera.alpha = if (camera.isEnabled) 1f else .4f
        camera.background = pill(if (video) ink else grey)
        camera.setColorFilter(if (video) Color.WHITE else ink)
        camera.contentDescription = getString(if (video) R.string.video_off else R.string.video)
        flip.show(video)
        flip.contentDescription = getString(if (session.front) R.string.flip_back else R.string.flip_front)
        status.setText(when (session.phase) {
            Phase.IDLE -> if (mode.offline) R.string.local else R.string.idle
            Phase.STARTING -> R.string.starting
            Phase.ACTIVE -> if (video) {
                if (session.front) R.string.front else R.string.rear
            } else if (mode.offline) R.string.local else R.string.active
            Phase.STOPPING -> R.string.stopping
        })
        info.setTextColor(if (session.error == 0) 0xff59616c.toInt() else 0xffb42932.toInt())
        info.setText(when {
            session.error != 0 -> session.error
            mode.offline -> R.string.test_info
            video -> R.string.sharing
            else -> R.string.live_info
        })
        orb.show(!video)
        orb.animateSession(active && !video && column.visibility == View.VISIBLE)
        showPreview(video && column.visibility == View.VISIBLE)
    }

    private fun showPreview(visible: Boolean) {
        if (!visible) {
            texture?.let {
                AgentManagerService.preview(null)
                stage.removeView(it)
                texture = null
            }
            return
        }
        if (texture != null) return
        val view = object : TextureView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = minOf(MeasureSpec.getSize(widthMeasureSpec),
                    MeasureSpec.getSize(heightMeasureSpec) * 3 / 4)
                setMeasuredDimension(width, width * 4 / 3)
            }
        }
        view.tag = "preview"
        texture = view
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, 26.dp.toFloat())
            }
        }
        view.clipToOutline = true
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                t.setDefaultBufferSize(640, 480)
                val surface = Surface(t)
                try { AgentManagerService.preview(surface) } finally { surface.release() }
            }
            override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                if (view === texture) AgentManagerService.preview(null)
                return true
            }
            override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureUpdated(t: SurfaceTexture) = Unit
        }
        stage.addView(view, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

    }

    private fun request(video: Boolean) {
        val session = AgentManagerService.session
        val mode = preferences(this).mode().copy(video = video)
        if (!mode.offline && !Settings.exists(this)) {
            Toast.makeText(this, R.string.error_settings, Toast.LENGTH_LONG).show()
            return
        }
        val needed = permissions(mode).toMutableList()
        if (Build.VERSION.SDK_INT >= 33 && session.phase == Phase.IDLE) needed.add(POST_NOTIFICATIONS)
        val missing = needed.filter { checkSelfPermission(it) != PERMISSION_GRANTED }
        requestedId = session.id
        if (missing.isEmpty()) begin(mode) else {
            requested = mode
            requestPermissions(missing.toTypedArray(), 1)
        }
    }

    private fun begin(mode: Mode) {
        if (requestedId != AgentManagerService.session.id) return
        if (!canCapture(mode)) {
            Toast.makeText(this, R.string.error_permission, Toast.LENGTH_LONG).show()
        } else if (requestedId != 0L) {
            AgentManagerService.camera(true)
        } else {
            preferences(this).edit().putBoolean("configured", true).apply()
            AgentManagerService.start(this, mode)
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        val mode = requested ?: return
        requested = null
        if (code == 1 && results.isNotEmpty()) begin(mode)
    }
}
