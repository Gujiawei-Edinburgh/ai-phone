package dev.aiphone

import android.app.Service
import android.content.Intent
import android.os.*
import android.os.Process

class AgentRuntimeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var current: NativeSession? = null
    private var destroyed = false

    private val runtime = object : IAgentRuntime.Stub() {
        override fun start(token: Long, video: Boolean, offline: Boolean, scope: String, manager: IAgentManager) {
            if (Binder.getCallingUid() != Process.myUid()) return
            main.post {
                if (destroyed || current != null) {
                    runCatching { manager.ended(token, R.string.error_service) }
                    return@post
                }
                val session = try {
                    NativeSession(applicationContext, token, Mode(video, offline), scope, manager)
                } catch (_: LinkageError) {
                    runCatching { manager.ended(token, R.string.error_service) }
                    return@post
                }
                val death = IBinder.DeathRecipient { main.post { session.cancel() } }
                try {
                    manager.asBinder().linkToDeath(death, 0)
                } catch (_: RemoteException) {
                    return@post
                }
                current = session
                session.launch { reason ->
                    current = null
                    runCatching { manager.asBinder().unlinkToDeath(death, 0) }
                    runCatching { manager.ended(token, reason) }
                }
            }
        }

        override fun perceived(token: Long, request: Long, payload: String) {
            if (Binder.getCallingUid() != Process.myUid()) return
            main.post { current?.takeIf { it.id == token }?.perceived(request, payload) }
        }

        override fun camera(token: Long, enabled: Boolean, front: Boolean) {
            if (Binder.getCallingUid() != Process.myUid()) return
            main.post { current?.takeIf { it.id == token }?.camera(enabled, front) }
        }

        override fun preview(token: Long, surface: android.view.Surface?) {
            if (Binder.getCallingUid() != Process.myUid()) {
                surface?.release()
                return
            }
            main.post {
                val session = current
                if (session?.id == token) session.preview(surface) else surface?.release()
            }
        }

        override fun stop(token: Long) {
            if (Binder.getCallingUid() != Process.myUid()) return
            main.post { current?.takeIf { it.id == token }?.cancel() }
        }
    }

    override fun onBind(intent: Intent) = runtime

    override fun onDestroy() {
        destroyed = true
        current?.cancel()
        super.onDestroy()
    }
}
