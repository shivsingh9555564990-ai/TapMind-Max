package com.example.band

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
import com.example.agent.TapMindAgentService

/**
 * High-priority exported MEDIA_BUTTON receiver so physical button presses on `Mini boost 4`
 * wake Push-to-Talk reliably even when the phone screen is locked or app process was dormant.
 */
class TapMindMediaButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MEDIA_BUTTON) return
        val event = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        } ?: return

        if (TapMindAgentService.isSyntheticMediaControlWindowActive()) {
            return
        }
        val audioMode = runCatching {
            (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode ?: AudioManager.MODE_NORMAL
        }.getOrDefault(AudioManager.MODE_NORMAL)
        if (audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_RINGTONE) {
            return
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK,
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_STOP,
                KeyEvent.KEYCODE_VOICE_ASSIST -> {
                    TapMindAgentService.dispatchHardwareMediaButtonClick(context.applicationContext)
                    if (isOrderedBroadcast) {
                        abortBroadcast()
                    }
                }
            }
        }
    }
}
