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
        setDisabledShowContext(
            VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT
        )
    }
}

class AssistantSessions : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?) = object : VoiceInteractionSession(this) {
        override fun onShow(args: Bundle?, showFlags: Int) {
            super.onShow(args, showFlags)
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
