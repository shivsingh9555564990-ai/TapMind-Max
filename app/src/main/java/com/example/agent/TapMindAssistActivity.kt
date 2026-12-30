package com.example.agent

import android.app.Activity
import android.os.Bundle
import android.util.Log

/**
 * Zero-UI translucent activity invoked by Android OS when the user triggers the Default Digital Assistant
 * (e.g. long-pressing Home button, swiping up from corner, or holding Power button).
 *
 * It does NOT open the main TapMind chat screen — instead, it immediately wakes up TapMind's
 * Top On-Screen Popup Bar over the current screen, speaks in Indian Male Devanagari Voice
 * ("जी बताइए, क्या करना है?"), and listens for the user's voice command.
 */
class TapMindAssistActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "TapMindAssistActivity triggered via system Assistant gesture: ${intent?.action}")
        TapMindAgentService.wakeUpAsAssistant(applicationContext)
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val TAG = "TapMindAssistActivity"
    }
}
