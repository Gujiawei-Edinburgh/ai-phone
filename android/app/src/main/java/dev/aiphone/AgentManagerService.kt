package dev.aiphone

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.*
import android.os.Process
import android.view.KeyEvent
import android.widget.Toast

/**
 * Stock Android implementation of the session owner. This is a private foreground
 * service in the app UID. The agent runs across Binder in the :agent process.
 */
class AgentManagerService : Service() {
    companion object {
        private const val CHANNEL = "session"
        private const val NOTIFICATION = 1
        private const val START = "dev.aiphone.START"
        private const val STOP = "dev.aiphone.STOP"
        @Volatile var session = Session()
            private set
        // Activities and the Quick Settings tile can be visible together.
        private val listeners = mutableSetOf<(Session) -> Unit>()

        fun observe(listener: (Session) -> Unit) {
            listeners.add(listener)
            listener(session)
        }

        fun removeObserver(listener: (Session) -> Unit) {
            listeners.remove(listener)
        }

        // The Activity and manager share the main looper. Only surface handles
        // cross Binder, never preview pixels.
        private var owner: AgentManagerService? = null

        fun camera(enabled: Boolean, front: Boolean = false) {
            val service = owner ?: return
            if (session.phase != Phase.ACTIVE) return
            val mode = session.mode.copy(video = enabled)
            if (!service.canCapture(mode)) return
            val next = session.copy(mode = mode, front = enabled && front)
            if (next == session) return
            try {
                if (enabled != session.mode.video) service.foreground(next)
                service.runtime?.camera(next.id, enabled, next.front)
                service.publish(next)
            } catch (_: Exception) {
                service.requestStop(R.string.error_capture)
            }
        }

        fun preview(surface: android.view.Surface?) {
            val service = owner ?: return
            if (session.phase != Phase.ACTIVE || !session.mode.video) return
            try {
                service.runtime?.preview(session.id, surface)
            } catch (_: RemoteException) {
                service.requestStop(R.string.error_service)
            }
        }

        fun start(context: Context, mode: Mode): Boolean {
            if (session.phase != Phase.IDLE) return false
            val error = when {
                !context.canCapture(mode) -> R.string.error_permission
                !mode.offline && !Settings.exists(context) -> R.string.error_settings
                else -> 0
            }
            if (error != 0) {
                Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                return false
            }
            val request = Intent(context, AgentManagerService::class.java).setAction(START)
                .putExtra("video", mode.video).putExtra("offline", mode.offline)
            try {
                return context.startForegroundService(request) != null
            } catch (_: RuntimeException) {
                Toast.makeText(context, R.string.error_service, Toast.LENGTH_LONG).show()
                return false
            }
        }

        private fun stopIntent(context: Context) =
            Intent(context, AgentManagerService::class.java).setAction(STOP)
                .putExtra("session", session.id)

        fun stop(context: Context) {
            context.startService(stopIntent(context))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var controls: MediaSession? = null
    private var binding: ServiceConnection? = null
    private var perception: WakePerception? = null
    private var runtime: IAgentRuntime? = null
    private var lastStartId = 0
    private var pendingFailure = 0
    private val renewWakeLock = object : Runnable {
        override fun run() {
            val lock = wake ?: return
            lock.acquire(90_000L)
            main.postDelayed(this, 60_000L)
        }
    }

    // Let a connected headset end a session without waking the display.
    // Never advertise "play" or reopen the camera from a media key.
    private fun stopControls(token: Long) = MediaSession(this, "AI Phone").apply {
        setCallback(object : MediaSession.Callback() {
            @Suppress("DEPRECATION")
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val key = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                // There is no "next track" gesture to disambiguate. Act on
                // the first press, even if the device never sends a key-up.
                if (key?.keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                    key?.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                    if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) onStop()
                    return true
                }
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
            override fun onPause() = onStop()
            override fun onStop() {
                if (session.id == token) requestStop()
            }
        }, main)
        setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_STOP or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE)
            .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
            .build())
        isActive = true
    }

    private val manager = object : IAgentManager.Stub() {
        override fun perceive(token: Long, request: Long, command: String) {
            if (Binder.getCallingUid() != Process.myUid()) return
            main.post {
                if (session.id != token) return@post
                perception?.request(request, command)
            }
        }

        override fun ready(token: Long) {
            if (Binder.getCallingUid() != Process.myUid()) return
            main.post {
                val next = session.ready(token)
                if (next != session) {
                    main.removeCallbacks(deadline)
                    publish(next)
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
                    feedback(Phase.ACTIVE)
                }
            }
        }

        override fun ended(token: Long, reason: Int) {
            if (Binder.getCallingUid() != Process.myUid()) return
            main.post {
                if (session.id == token) {
                    val error = when {
                        pendingFailure != 0 -> pendingFailure
                        session.phase == Phase.STOPPING -> 0
                        reason == 0 -> R.string.error_runtime
                        else -> reason
                    }
                    finish(token, error)
                }
            }
        }
    }

    private val deadline = Runnable {
        if (session.phase == Phase.STOPPING) finish(session.id, R.string.error_timeout)
        else requestStop(R.string.error_timeout)
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            START -> if (session.phase == Phase.IDLE) {
                val mode = Mode(intent.getBooleanExtra("video", false),
                    BuildConfig.DEBUG && intent.getBooleanExtra("offline", false))
                begin(mode)
            }
            STOP -> {
                if (session.phase == Phase.IDLE) stopSelfResult(startId)
                else if (session.id == intent.getLongExtra("session", -1)) requestStop()
            }
            else -> if (session.phase == Phase.IDLE) stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    private fun begin(mode: Mode) {
        val token = SystemClock.elapsedRealtimeNanos()
        pendingFailure = 0
        owner = this
        publish(session.start(token, mode))
        if (!canCapture(mode)) return finish(token, R.string.error_permission)
        if (!mode.offline && !Settings.exists(this)) return finish(token, R.string.error_settings)
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW)
            )
            foreground(session)
            // A session can outlive the display. Release on every completion,
            // timeout, Binder death, and service destruction.
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AIPhone:Session")
            wake!!.setReferenceCounted(false)
            renewWakeLock.run()
            controls = stopControls(token)
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    if (session.id != token || session.phase != Phase.STARTING) return
                    val peer = IAgentRuntime.Stub.asInterface(binder)
                    runtime = peer
                    try {
                        val scope = perceptionScope(mode.offline)
                        perception = WakePerception(applicationContext, mode.offline) { request, payload ->
                            if (session.id == token && session.phase != Phase.STOPPING) {
                                try {
                                    peer.perceived(token, request, payload)
                                } catch (_: RemoteException) {
                                    main.post { finish(token, R.string.error_service) }
                                }
                            }
                        }
                        peer.start(token, mode.video, mode.offline, scope, manager)
                    } catch (_: RemoteException) {
                        finish(token, R.string.error_service)
                    }
                }
                override fun onServiceDisconnected(name: ComponentName) = finish(token, R.string.error_service)
                override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
                override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
            }
            binding = connection
            if (!bindService(Intent(this, AgentRuntimeService::class.java), connection,
                    BIND_AUTO_CREATE or BIND_IMPORTANT)) {
                return finish(token, R.string.error_service)
            }
            main.postDelayed(deadline, 35_000)
        } catch (_: RuntimeException) {
            finish(token, R.string.error_service)
        }
    }

    private fun requestStop(error: Int = 0) {
        val next = session.stop()
        if (next == session) return
        closePerception()
        publish(next)
        pendingFailure = error
        main.removeCallbacks(deadline)
        val peer = runtime ?: return finish(next.id, error)
        try {
            peer.stop(next.id)
            main.postDelayed(deadline, 6_000)
        } catch (_: RemoteException) {
            finish(next.id, R.string.error_service)
        }
    }

    private fun foreground(state: Session) {
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            (if (state.mode.video) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
        startForeground(NOTIFICATION, notification(state), types)
    }

    private fun closePerception() {
        perception?.close()
        perception = null
    }

    private fun release() {
        closePerception()
        owner = null
        main.removeCallbacks(deadline)
        runtime = null
        binding?.let { runCatching { unbindService(it) } }
        binding = null
        controls?.release()
        controls = null
        main.removeCallbacks(renewWakeLock)
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun finish(token: Long, reason: Int) {
        val next = session.end(token, reason)
        if (next == session) return
        release()
        // A new foreground start may already be queued. Never tear down a
        // newer request, and only advertise idle once this stop was issued.
        stopSelfResult(lastStartId)
        publish(next)
        feedback(Phase.IDLE, reason != 0)
        if (reason != 0) Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        if (session.phase != Phase.IDLE) {
            runCatching { runtime?.stop(session.id) }
            release()
            publish(Session())
        }
        super.onDestroy()
    }

    private fun publish(next: Session) {
        session = next
        listeners.toList().forEach { it(next) }
    }

    private fun notification(session: Session = Companion.session): Notification {
        val action = PendingIntent.getService(this, session.id.toInt(), stopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, session.id.toInt(), InvocationActivity.resumeIntent(this, session.id),
            PendingIntent.FLAG_IMMUTABLE)
        val mode = session.mode
        val detail = getString(R.string.notice,
            getString(if (mode.offline) R.string.local else R.string.live),
            getString(if (mode.video) R.string.av else R.string.mic))
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_audio)
            .setContentTitle(getString(if (session.phase == Phase.ACTIVE) R.string.active else R.string.starting))
            .setContentText(detail).setContentIntent(open).setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), action).build()).build()
    }

    private fun feedback(phase: Phase, error: Boolean = false) {
        val active = phase == Phase.ACTIVE
        val pulse = when {
            error -> longArrayOf(0, 100, 100, 100, 100, 100)
            active -> longArrayOf(0, 90)
            else -> longArrayOf(0, 90, 90, 90)
        }
        getSystemService(VibratorManager::class.java).defaultVibrator
            .vibrate(VibrationEffect.createWaveform(pulse, -1))
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 55)
            tone.startTone(when {
                error -> ToneGenerator.TONE_PROP_NACK
                active -> ToneGenerator.TONE_PROP_ACK
                else -> ToneGenerator.TONE_PROP_BEEP2
            }, 350)
            main.postDelayed({ tone.release() }, 500)
        }
    }
}
