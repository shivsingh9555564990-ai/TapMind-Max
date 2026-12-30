package com.example.agent

import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log

/**
 * Full Android VoiceInteractionService so modern Android devices (Android 10–16)
 * officially list TapMind in "Default Digital Assistant App" / RoleManager.ROLE_ASSISTANT
 * and wake TapMind directly from Home long-press, corner swipe, or Power assistant gesture.
 */
class TapMindVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        Log.i(TAG, "TapMind VoiceInteractionService ready as Default Digital Assistant")
        runCatching {
            TapMindAgentService.ensureWakeWordServiceAlive(applicationContext)
        }
    }

    companion object {
        private const val TAG = "TapMindVoiceAssist"
    }
}

class TapMindVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return TapMindVoiceInteractionSession(this)
    }
}

class TapMindVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        Log.i(TAG, "Default Assistant gesture received — waking TapMind Top Popup & Mic")
        runCatching {
            TapMindAgentService.wakeUpAsAssistant(context.applicationContext)
        }
        // Immediately hide the blank system assistant window so TapMind's own sleek non-blocking
        // Top HUD Popup & Mic stays visible over the user's live app without dimming the screen.
        runCatching {
            hide()
        }
    }

    companion object {
        private const val TAG = "TapMindAssistSession"
    }
}
