package dev.aiphone

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
import android.widget.*

/** A small, non-modal window in its own task. No system overlay permission. */
class InvocationActivity : MainActivity() {
    companion object {
        private const val RESUME = "resume_session"

        // A stale notification must never start a fresh microphone session.
        fun resumeIntent(context: Context, id: Long) =
            Intent(context, InvocationActivity::class.java).putExtra(RESUME, id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }

    private var fresh = false
    private var participated = false
    private var small = false
    private lateinit var bar: LinearLayout
    private lateinit var expandButton: LinearLayout
    private lateinit var pulse: VoiceOrb
    private lateinit var clock: Chronometer
    private lateinit var title: TextView
    private lateinit var stop: ImageButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = AgentManagerService.session
        val resume = intent.hasExtra(RESUME)
        if (resume && (session.id == 0L || session.id != intent.getLongExtra(RESUME, 0))) {
            finish()
            return
        }
        val prefs = preferences(this)
        val configured = prefs.getBoolean("configured", false) && canCapture(prefs.mode())
        fresh = savedInstanceState == null && !resume && configured
        participated = savedInstanceState?.getBoolean("participated") == true || resume
        bar = controls()
        addContentView(bar, FrameLayout.LayoutParams(-1, -1))
        present(savedInstanceState?.getBoolean("small") ?: (fresh || resume))
    }

    override fun onPostResume() {
        super.onPostResume()
        if (!fresh || isFinishing) return
        fresh = false
        if (getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            finish()
            return
        }
        if (AgentManagerService.session.phase == Phase.IDLE &&
            !AgentManagerService.start(this, preferences(this).mode())) {
            expand()
        }
    }

    private fun controls(): LinearLayout {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(6.dp, 0, 10.dp, 0)
            background = GradientDrawable().apply {
                cornerRadius = 40.dp.toFloat()
                setColor(0xff191c23.toInt())
                setStroke(1.dp, 0xff404550.toInt())
            }
            elevation = 6.dp.toFloat()
        }
        expandButton = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = pill(Color.TRANSPARENT)
            contentDescription = getString(R.string.expand)
            setOnClickListener { expand() }
        }
        pulse = VoiceOrb(this)
        expandButton.addView(pulse, LinearLayout.LayoutParams(62.dp, 62.dp))
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        title = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        clock = Chronometer(this).apply {
            setTextColor(0xffc2cad8.toInt())
            textSize = 13f
        }
        labels.addView(title)
        labels.addView(clock)
        expandButton.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        expandButton.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_expand)
            setColorFilter(Color.WHITE)
        }, LinearLayout.LayoutParams(36.dp, 48.dp))
        row.addView(expandButton, LinearLayout.LayoutParams(0, -1, 1f))
        row.addView(icon(R.drawable.ic_hide, R.string.background_voice) {
            finish()
        }.apply {
            background = pill(Color.TRANSPARENT)
            setColorFilter(Color.WHITE)
        }, LinearLayout.LayoutParams(48.dp, 48.dp))
        stop = icon(R.drawable.ic_end, R.string.stop) { AgentManagerService.stop(this) }.apply {
            setColorFilter(Color.WHITE)
            background = pill(0xffde3545.toInt())
        }
        row.addView(stop, LinearLayout.LayoutParams(48.dp, 48.dp))
        return row
    }

    override fun compact() {
        present(true)
        render(AgentManagerService.session)
    }

    private fun expand() {
        present(false)
        render(AgentManagerService.session)
    }

    private fun present(compact: Boolean) {
        small = compact
        column.visibility = if (small) View.GONE else View.VISIBLE
        bar.visibility = if (small) View.VISIBLE else View.GONE
        window.attributes = window.attributes.apply {
            gravity = if (small) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
            y = if (small) 18.dp else 0
            width = if (small) minOf(340.dp, resources.configuration.screenWidthDp.dp - 24.dp) else -1
            height = if (small) 72.dp else -1
            flags = if (small) flags or FLAG_NOT_TOUCH_MODAL else flags and FLAG_NOT_TOUCH_MODAL.inv()
        }
        window.statusBarColor = if (small) Color.TRANSPARENT else 0xfffafbfd.toInt()
        window.navigationBarColor = window.statusBarColor
    }

    override fun render(session: Session) {
        if (isFinishing) return
        val idle = session.phase == Phase.IDLE
        if (!idle) participated = true
        else if (participated) {
            finish()
            return
        }
        super.render(session)
        pulse.animateSession(small && session.phase == Phase.ACTIVE)
        if (!small) {
            clock.stop()
            return
        }
        val label = when {
            session.phase == Phase.STOPPING -> R.string.stopping
            session.phase != Phase.ACTIVE -> R.string.starting
            session.mode.video -> R.string.camera_live
            session.mode.offline -> R.string.local
            else -> R.string.app_name
        }
        title.setText(label)
        expandButton.stateDescription = getString(label)
        clock.visibility = if (idle) View.GONE else View.VISIBLE
        if (!idle) {
            clock.base = session.id / 1_000_000
            clock.start()
        }
        stop.isEnabled = !idle && session.phase != Phase.STOPPING
    }

    override fun onStop() {
        if (::bar.isInitialized) {
            clock.stop()
            pulse.animateSession(false)
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("participated", participated)
        outState.putBoolean("small", small)
        super.onSaveInstanceState(outState)
    }
}
