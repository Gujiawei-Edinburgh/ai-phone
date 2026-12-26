package dev.aiphone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** One instance per Binder request. The main thread never waits for Rust or a device. */
class NativeSession(
    private val app: Context,
    val id: Long,
    private val mode: Mode,
    private val scope: String,
    private val manager: IAgentManager
) {
    companion object {
        init { System.loadLibrary("ai_phone_android") }
    }

    private external fun run(app: Context, id: Long, config: String, scope: String, video: Boolean, offline: Boolean): Boolean
    private external fun submit(id: Long, kind: Int, bytes: ByteArray): Boolean
    private external fun receive(id: Long, request: Long, payload: String): Boolean
    private external fun stop(id: Long)

    private val main = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean()
    private val reason = AtomicInteger()
    private val sessionError = if (mode.offline) R.string.error_test else R.string.error_runtime
    private val audio = AudioDevice(app, ::capture, ::cancel)
    private val cameras = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var video: CameraDevice? = null
    @Volatile private var enabled = mode.video
    @Volatile private var generation = 0
    private var surface: android.view.Surface? = null
    private var fps = 0
    private var kbps = 0
    private var interval = 0
    private var agentReady = false
    private var notified = false
    @Volatile private var lastMic = 0L
    @Volatile private var lastCamera = 0L

    private val monitor = object : Runnable {
        override fun run() {
            if (isCancelled()) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastMic > 10_000 || enabled && now - lastCamera > 10_000 ||
                runCatching { audio.silenced() }.getOrDefault(true)) {
                cancel(R.string.error_capture)
            } else {
                main.postDelayed(this, 1000)
            }
        }
    }

    fun launch(ended: (Int) -> Unit) {
        thread(name = "canary-session") {
            try {
                val config = if (mode.offline) "" else Settings.read(app)
                run(app, id, config, scope, mode.video, mode.offline)
            } catch (_: Exception) {
                // Provider and JNI errors may contain private content.
                reason.compareAndSet(0, sessionError)
            } finally {
                val expected = cancelled.getAndSet(true)
                if (!expected) reason.compareAndSet(0, sessionError)
                main.removeCallbacks(monitor)
                runCatching { audio.close() }
                cameras.submit { video?.close() }.get()
                cameras.shutdown()
                main.post {
                    surface?.release()
                    surface = null
                    ended(reason.get())
                }
            }
        }
    }

    fun cancel(error: Int = 0) {
        if (!cancelled.compareAndSet(false, true)) return
        reason.set(error)
        stop(id)
    }

    private fun capture(kind: Int, data: ByteArray) {
        if (isCancelled()) return
        if (!submit(id, kind, data)) return cancel(sessionError)
        val now = SystemClock.elapsedRealtime()
        val first = if (kind == 0) {
            (lastMic == 0L).also { lastMic = now }
        } else {
            (lastCamera == 0L).also { lastCamera = now }
        }
        if (first) main.post { checkReady() }
    }

    private fun checkReady() {
        if (!notified && !isCancelled() && agentReady && lastMic != 0L && (!mode.video || lastCamera != 0L)) {
            notified = true
            runCatching { manager.ready(id) }.onFailure { cancel() }
            main.postDelayed(monitor, 1000)
        }
    }

    // JNI callbacks on the session worker. Keep these names in sync with bridge.rs.
    fun perceive(request: Long, command: String) {
        if (!isCancelled()) runCatching { manager.perceive(id, request, command) }
            .onFailure { cancel(R.string.error_service) }
    }

    fun perceived(request: Long, payload: String) {
        if (!isCancelled() && !receive(id, request, payload)) cancel(R.string.error_service)
    }

    fun isCancelled() = cancelled.get()
    fun agentReady() { main.post { agentReady = true; checkReady() } }

    fun startMedia(fps: Int, kbps: Int, intervalMs: Int) {
        if (isCancelled()) return
        try {
            // Opening the encoder can take longer than the entire bounded
            // PCM queue on a cold start. Start the microphone last.
            this.fps = fps
            this.kbps = kbps
            interval = intervalMs
            if (mode.video) openCamera(false, 0)
            if (!isCancelled()) audio.start()
        } catch (_: Exception) {
            cancel(R.string.error_capture)
        }
    }

    fun preview(next: android.view.Surface?) {
        val old = surface
        surface = next
        video?.preview(next)
        old?.release()
    }

    private fun openCamera(front: Boolean, version: Int) {
        val device = CameraDevice(app, front, { kind, data ->
            if (version == generation) capture(kind, data)
        }) {
            if (version == generation) cancel(R.string.error_capture)
        }
        video = device
        main.post {
            if (version == generation && surface != null) device.preview(surface)
        }
        device.start(fps, kbps, interval)
    }

    fun camera(on: Boolean, front: Boolean) {
        if (isCancelled()) return
        val version = ++generation
        val changed = enabled != on
        lastCamera = SystemClock.elapsedRealtime()
        enabled = on
        if (!on) {
            surface?.release()
            surface = null
        }
        // Serialize close/open and provider state changes. A flip keeps video on.
        try {
            cameras.execute {
                try {
                    video?.close()
                    video = null
                    if (isCancelled()) return@execute
                    if (changed && !submit(id, if (on) 3 else 4, byteArrayOf())) {
                        return@execute cancel(sessionError)
                    }
                    if (on && version == generation) openCamera(front, version)
                } catch (_: Exception) {
                    cancel(R.string.error_capture)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Session shutdown won the race.
        }
    }

    fun play(bytes: ByteArray) = audio.play(bytes)
    fun position() = audio.position()
    fun flush() = audio.flush()
}
