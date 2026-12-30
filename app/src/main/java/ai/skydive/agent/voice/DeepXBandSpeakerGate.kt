package ai.skydive.agent.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.util.Log
import ai.skydive.agent.service.McpState
import com.example.band.TapMindBluetoothBandManager

/**
 * Enforces TapMind's strict hardware lock & speaker-only audio routing across all DeepX
 * voice, Cartesia streaming, Gemini Live, and preview outputs:
 * - Zero audio may ever play via phone built-in speaker (TYPE_BUILTIN_SPEAKER) or earpiece.
 * - Whenever the authorized Bluetooth speaker (Mini boost 4 / 41:42:1B:85:1D:85) is connected,
 *   audio is always explicitly pinned to Mini boost 4.
 * - Avoids forcing SCO/BLE_HEADSET communication-device switching when Mini boost 4 is streaming
 *   over A2DP, preventing Bluetooth route oscillation and mid-sentence audio cuts.
 */
object DeepXBandSpeakerGate {
    private const val TAG = "DeepXBandSpeakerGate"
    @Volatile
    private var lastBlockedNoticeMs = 0L

    fun isAuthorizedBandConnected(context: Context): Boolean {
        val mgr = TapMindBluetoothBandManager.getInstance(context.applicationContext)
        val state = mgr.refreshState()
        return state.isAuthorizedBandConnected && findAuthorizedOutputDevice(context) != null
    }

    fun findAuthorizedOutputDevice(context: Context): AudioDeviceInfo? {
        val mgr = TapMindBluetoothBandManager.getInstance(context.applicationContext)
        val state = mgr.state.value
        if (!state.isAuthorizedBandConnected && !mgr.refreshState().isAuthorizedBandConnected) {
            return null
        }
        return mgr.findAuthorizedBluetoothOutputDevice()
    }

    /**
     * Returns true only when the output device is a sealed personal headset (wired/USB).
     * External Bluetooth loudspeakers like Mini boost 4 (A2DP / BLE speaker) leak audio into
     * the phone mic in open air and MUST keep loudspeaker echo cancellation & tail guards active.
     */
    fun isSealedHeadsetDeviceType(deviceType: Int): Boolean {
        return deviceType == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            deviceType == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            deviceType == AudioDeviceInfo.TYPE_USB_HEADSET
    }

    fun pinAudioTrack(context: Context, track: AudioTrack): Boolean {
        val btDevice = findAuthorizedOutputDevice(context)
        if (btDevice == null) {
            notifyBlocked(context)
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pinned = runCatching { track.setPreferredDevice(btDevice) }.getOrDefault(false)
            if (!pinned) {
                Log.w(TAG, "AudioTrack.setPreferredDevice failed for ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME}")
                notifyBlocked(context)
                return false
            }
        }
        return true
    }

    fun pinMediaPlayer(context: Context, player: MediaPlayer): Boolean {
        val btDevice = findAuthorizedOutputDevice(context)
        if (btDevice == null) {
            notifyBlocked(context)
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val pinned = runCatching { player.setPreferredDevice(btDevice) }.getOrDefault(false)
            if (!pinned) {
                Log.w(TAG, "MediaPlayer.setPreferredDevice failed for ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME}")
                notifyBlocked(context)
                return false
            }
        }
        return true
    }

    @Suppress("DEPRECATION")
    fun configureCommunicationDevice(context: Context, audioManager: AudioManager): AudioDeviceInfo? {
        val btDevice = findAuthorizedOutputDevice(context)
        runCatching { audioManager.isSpeakerphoneOn = false }
        if (btDevice == null) {
            notifyBlocked(context)
            return null
        }
        // Keep A2DP/BLE speakers on stable A2DP routing instead of forcing SCO oscillation.
        val isA2dpOrBleSpeaker = btDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && btDevice.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        if (isA2dpOrBleSpeaker) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { audioManager.clearCommunicationDevice() }
            }
            return btDevice
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commDevices = runCatching { audioManager.availableCommunicationDevices }.getOrNull().orEmpty()
            val match = commDevices.firstOrNull { it.id == btDevice.id }
            if (match != null) {
                runCatching { audioManager.setCommunicationDevice(match) }
            }
        }
        return btDevice
    }

    fun notifyBlocked(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastBlockedNoticeMs < 2500L) return
        lastBlockedNoticeMs = now
        val bandName = TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME
        val mac = TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC
        val msg = "🔇 $bandName ($mac) connect karein — phone speaker permanently blocked"
        McpState.setCaption(msg)
        McpState.appendLog("DeepX audio blocked: only $bandName speaker output is allowed")
    }
}
