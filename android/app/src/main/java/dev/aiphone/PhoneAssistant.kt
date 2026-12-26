package dev.aiphone

import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

// Android owns the invocation gesture. This service never listens itself.
class PhoneAssistant : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        PerceptionManager.get(this).assist.ready(this)
    }

    override fun onShutdown() {
        PerceptionManager.get(this).assist.disconnect(this)
        super.onShutdown()
    }

    override fun onDestroy() {
        PerceptionManager.get(this).assist.disconnect(this)
        super.onDestroy()
    }
}

class AssistantSessions : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?) = object : VoiceInteractionSession(this) {
        private val reader get() = PerceptionManager.get(applicationContext).assist
        private var requestId = 0L

        override fun onPrepareShow(args: Bundle?, showFlags: Int) {
            super.onPrepareShow(args, showFlags)
            requestId = args?.getLong(AssistReader.REQUEST) ?: 0L
            setUiEnabled(requestId == 0L)
        }

        override fun onHandleAssist(state: AssistState) {
            if (requestId != 0L) reader.deliver(requestId, state)
        }

        override fun onShow(args: Bundle?, showFlags: Int) {
            super.onShow(args, showFlags)
            if (requestId != 0L) {
                if (!reader.attach(requestId, this)) hide()
                return
            }
            val trusted = SHOW_SOURCE_ASSIST_GESTURE or SHOW_SOURCE_PUSH_TO_TALK
            if (showFlags and trusted != 0 &&
                showFlags and (SHOW_SOURCE_ACTIVITY or SHOW_SOURCE_APPLICATION) == 0) {
                val app = applicationContext
                if (AgentManagerService.session.phase != Phase.IDLE) {
                    AgentManagerService.stop(app)
                } else if (!app.getSystemService(KeyguardManager::class.java).isDeviceLocked) {
                    startAssistantActivity(Intent(app, InvocationActivity::class.java))
                }
            }
            hide()
        }
    }
}
