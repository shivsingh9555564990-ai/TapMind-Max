package com.example.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Restores background "Hey Mind" wake-word listening after device boot, app update, or task removal
 * ONLY when the user explicitly opted into background Wake Word mode (under Option B it is OFF by default).
 */
class TapMindBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == ACTION_RESTART_TASK_RECOVERY) {
            val checkpoint = LongTaskCheckpointStore.load(context.applicationContext)
            if (checkpoint != null && checkpoint.status != LongTaskCheckpoint.STATUS_PAUSED) {
                val recoverIntent = Intent(context.applicationContext, TapMindAgentService::class.java).apply {
                    this.action = TapMindAgentService.ACTION_RESTART_TASK_RECOVERY
                }
                runCatching {
                    ContextCompat.startForegroundService(context.applicationContext, recoverIntent)
                }.onFailure { err ->
                    Log.w(TAG, "Task recovery service restart skipped: ${err.message}")
                }
            }
            return
        }
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == ACTION_RESTART_WAKE_SERVICE
        ) {
            AgentRuntimeState.ensureVaultLoaded(context.applicationContext)
            val state = AgentRuntimeState.state.value
            val shouldRunWake = state.isHeyMindWakeWordEnabled &&
                state.activationMode == BandActivationMode.WAKE_WORD &&
                PermissionUtils.isMicrophonePermissionGranted(context.applicationContext)
            if (shouldRunWake) {
                Log.i(TAG, "Restoring TapMind background Hey Mind service on $action")
                val svcIntent = Intent(context.applicationContext, TapMindAgentService::class.java).apply {
                    this.action = TapMindAgentService.ACTION_SYNC_WAKE_WORD
                }
                runCatching {
                    ContextCompat.startForegroundService(context.applicationContext, svcIntent)
                }.onFailure { err ->
                    Log.w(TAG, "Wake service restart skipped ($action): ${err.message}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "TapMindBootReceiver"
        const val ACTION_RESTART_WAKE_SERVICE = "com.example.tapmind.ACTION_RESTART_WAKE_SERVICE"
        const val ACTION_RESTART_TASK_RECOVERY = "com.example.tapmind.ACTION_RESTART_TASK_RECOVERY"
    }
}
