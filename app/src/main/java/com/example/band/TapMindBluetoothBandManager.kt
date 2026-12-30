package com.example.band

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.agent.AgentRuntimeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList

data class PairedBandDevice(
    val name: String,
    val address: String,
    val isConnectedNow: Boolean,
    val isAuthorized: Boolean
)

data class BandControlOutcome(
    val success: Boolean,
    val openedBluetoothSettings: Boolean = false,
    val deviceName: String = "",
    val deviceAddress: String = "",
    val message: String,
    val state: BluetoothBandState
)

data class BluetoothBandState(
    val isBluetoothOn: Boolean = false,
    val hasBluetoothPermission: Boolean = false,
    val hardwareLockEnabled: Boolean = true,
    val authorizedBandName: String = TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME,
    val authorizedBandAddress: String = TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC,
    val connectedAudioDeviceName: String = "",
    val connectedAudioDeviceAddress: String = "",
    val isAnyBluetoothAudioConnected: Boolean = false,
    val isAuthorizedBandConnected: Boolean = false,
    val isBandScoMicActive: Boolean = false,
    val pairedDevices: List<PairedBandDevice> = emptyList(),
    val statusSummary: String = "Unverified • Connect Mini boost 4 (41:42:1B:85:1D:85)"
) {
    /**
     * Audio output is strictly allowed ONLY when Mini boost 4 (41:42:1B:85:1D:85) is verified connected.
     * Phone built-in speaker and any unauthorized Bluetooth device are NEVER allowed.
     */
    val isAudioOutputPermitted: Boolean
        get() = isAuthorizedBandConnected

    /**
     * Entire app unlock requires verified hardware MAC match (41:42:1B:85:1D:85).
     */
    val isAppUnlockedForBand: Boolean
        get() = isAuthorizedBandConnected
}

/**
 * Manages strict MAC-locked Bluetooth Smart Band (`Mini boost 4` / `41:42:1B:85:1D:85`) verification,
 * real-time AudioDeviceCallback + BluetoothProfile monitoring, SCO mic routing, and instant disconnect kill-switch.
 */
class TapMindBluetoothBandManager private constructor(private val appContext: Context) {

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(BluetoothBandState())
    val state: StateFlow<BluetoothBandState> = _state.asStateFlow()

    private val disconnectListeners = CopyOnWriteArrayList<() -> Unit>()
    private val connectListeners = CopyOnWriteArrayList<() -> Unit>()
    private val connectedProfileAddresses = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var a2dpProxy: BluetoothA2dp? = null

    @Volatile
    private var headsetProxy: BluetoothHeadset? = null

    @Volatile
    private var isMonitoringStarted = false

    @Volatile
    private var scoMicActive = false

    private var pendingDisconnectConfirmRunnable: Runnable? = null

    private fun cancelPendingDisconnectKillCheck() {
        pendingDisconnectConfirmRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingDisconnectConfirmRunnable = null
    }

    private fun scheduleDebouncedDisconnectCheck(immediateIfAdapterOff: Boolean = false) {
        if (immediateIfAdapterOff || bluetoothManager?.adapter?.isEnabled != true) {
            cancelPendingDisconnectKillCheck()
            syncConnectedProfileAddresses()
            val updated = refreshState()
            if (!updated.isAudioOutputPermitted) {
                triggerEmergencyDisconnectKillSwitch()
            }
            return
        }
        cancelPendingDisconnectKillCheck()
        val confirmTask = Runnable {
            pendingDisconnectConfirmRunnable = null
            syncConnectedProfileAddresses()
            val latest = refreshState()
            if (!latest.isAudioOutputPermitted) {
                triggerEmergencyDisconnectKillSwitch()
            } else {
                Log.i(TAG, "Transient Bluetooth blip recovered within ${DISCONNECT_CONFIRM_DELAY_MS}ms — keeping task active.")
            }
        }
        pendingDisconnectConfirmRunnable = confirmTask
        mainHandler.postDelayed(confirmTask, DISCONNECT_CONFIRM_DELAY_MS)
    }

    private val profileServiceListener = object : BluetoothProfile.ServiceListener {
        @SuppressLint("MissingPermission")
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.A2DP) {
                a2dpProxy = proxy as? BluetoothA2dp
            } else if (profile == BluetoothProfile.HEADSET) {
                headsetProxy = proxy as? BluetoothHeadset
            }
            syncConnectedProfileAddresses()
            val wasAuthorized = _state.value.isAuthorizedBandConnected
            val updated = refreshState()
            if (updated.isAuthorizedBandConnected) {
                cancelPendingDisconnectKillCheck()
            }
            if (!wasAuthorized && updated.isAuthorizedBandConnected) {
                notifyAuthorizedConnected()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) {
                a2dpProxy = null
            } else if (profile == BluetoothProfile.HEADSET) {
                headsetProxy = null
            }
            syncConnectedProfileAddresses()
            val wasPermitted = _state.value.isAudioOutputPermitted
            refreshState()
            if (wasPermitted && !_state.value.isAudioOutputPermitted) {
                scheduleDebouncedDisconnectCheck()
            }
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            val wasAuthorized = _state.value.isAuthorizedBandConnected
            syncConnectedProfileAddresses()
            val updated = refreshState()
            if (updated.isAuthorizedBandConnected) {
                cancelPendingDisconnectKillCheck()
            }
            if (!wasAuthorized && updated.isAuthorizedBandConnected) {
                notifyAuthorizedConnected()
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val wasPermitted = _state.value.isAudioOutputPermitted
            syncConnectedProfileAddresses()
            refreshState()
            if (wasPermitted && !_state.value.isAudioOutputPermitted) {
                scheduleDebouncedDisconnectCheck()
            }
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                BluetoothDevice.ACTION_ACL_DISCONNECTED,
                BluetoothAdapter.ACTION_STATE_CHANGED,
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                    val wasPermitted = _state.value.isAudioOutputPermitted
                    val wasAuthorized = _state.value.isAuthorizedBandConnected
                    val adapterState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    val btTurnedOff = action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                        (adapterState == BluetoothAdapter.STATE_OFF || adapterState == BluetoothAdapter.STATE_TURNING_OFF)
                    syncConnectedProfileAddresses()
                    val updated = refreshState()
                    if (updated.isAuthorizedBandConnected) {
                        cancelPendingDisconnectKillCheck()
                    }
                    if (wasPermitted && !updated.isAudioOutputPermitted) {
                        scheduleDebouncedDisconnectCheck(immediateIfAdapterOff = btTurnedOff)
                    } else if (!wasAuthorized && updated.isAuthorizedBandConnected) {
                        notifyAuthorizedConnected()
                    }
                }
                BluetoothDevice.ACTION_ACL_CONNECTED,
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val wasAuthorized = _state.value.isAuthorizedBandConnected
                    syncConnectedProfileAddresses()
                    val updated = refreshState()
                    if (updated.isAuthorizedBandConnected) {
                        cancelPendingDisconnectKillCheck()
                    }
                    if (!wasAuthorized && updated.isAuthorizedBandConnected) {
                        notifyAuthorizedConnected()
                    }
                }
            }
        }
    }

    init {
        prefs.edit()
            .putString(KEY_AUTH_BAND_NAME, AUTHORIZED_BAND_NAME)
            .putString(KEY_AUTH_BAND_ADDRESS, AUTHORIZED_BAND_MAC)
            .putBoolean(KEY_HARDWARE_LOCK, true)
            .apply()
        startMonitoring()
        refreshState()
    }

    fun registerDisconnectKillSwitch(listener: () -> Unit) {
        if (!disconnectListeners.contains(listener)) {
            disconnectListeners.add(listener)
        }
    }

    fun unregisterDisconnectKillSwitch(listener: () -> Unit) {
        disconnectListeners.remove(listener)
    }

    fun registerAuthorizedConnectListener(listener: () -> Unit) {
        if (!connectListeners.contains(listener)) {
            connectListeners.add(listener)
        }
    }

    fun unregisterAuthorizedConnectListener(listener: () -> Unit) {
        connectListeners.remove(listener)
    }

    private fun notifyAuthorizedConnected() {
        cancelPendingDisconnectKillCheck()
        connectListeners.forEach { listener ->
            runCatching { listener.invoke() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun syncConnectedProfileAddresses() {
        connectedProfileAddresses.clear()
        if (!hasBluetoothConnectPermission()) return
        runCatching {
            a2dpProxy?.connectedDevices.orEmpty().forEach { dev ->
                dev.address?.trim()?.uppercase()?.takeIf { it.isNotBlank() }?.let { connectedProfileAddresses.add(it) }
            }
        }
        runCatching {
            headsetProxy?.connectedDevices.orEmpty().forEach { dev ->
                dev.address?.trim()?.uppercase()?.takeIf { it.isNotBlank() }?.let { connectedProfileAddresses.add(it) }
            }
        }
    }

    private fun triggerEmergencyDisconnectKillSwitch() {
        Log.w(TAG, "Authorized device ($AUTHORIZED_BAND_MAC) disconnected! Firing hardware lock kill-switch.")
        stopBandScoMic()
        AgentRuntimeState.update {
            it.copy(
                lastBandAudioBlockedNotice = "🔒 Unverified: Mini boost 4 ($AUTHORIZED_BAND_MAC) डिस्कनेक्ट हो गया — पूरा ऐप लॉक और ऑडियो बंद।"
            )
        }
        disconnectListeners.forEach { listener ->
            runCatching { listener.invoke() }
        }
    }

    fun startMonitoring() {
        if (isMonitoringStarted) return
        synchronized(this) {
            if (isMonitoringStarted) return
            isMonitoringStarted = true
            runCatching {
                audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            }.onFailure { e ->
                Log.w(TAG, "Failed to register AudioDeviceCallback: ${e.message}")
            }
            val adapter = bluetoothManager?.adapter
            if (adapter != null) {
                runCatching { adapter.getProfileProxy(appContext, profileServiceListener, BluetoothProfile.A2DP) }
                runCatching { adapter.getProfileProxy(appContext, profileServiceListener, BluetoothProfile.HEADSET) }
            }
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            }
            runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    bluetoothReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            }.onFailure { e ->
                Log.w(TAG, "Failed to register Bluetooth BroadcastReceiver: ${e.message}")
            }
        }
    }

    fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    /**
     * Hardware lock is permanently pinned to Mini boost 4 (41:42:1B:85:1D:85).
     */
    fun bindAuthorizedBand(@Suppress("UNUSED_PARAMETER") name: String, @Suppress("UNUSED_PARAMETER") address: String) {
        prefs.edit()
            .putString(KEY_AUTH_BAND_NAME, AUTHORIZED_BAND_NAME)
            .putString(KEY_AUTH_BAND_ADDRESS, AUTHORIZED_BAND_MAC)
            .putBoolean(KEY_HARDWARE_LOCK, true)
            .apply()
        refreshState()
    }

    fun clearAuthorizedBand() {
        // Strict security invariant: unbinding authorized MAC is disabled permanently.
        bindAuthorizedBand(AUTHORIZED_BAND_NAME, AUTHORIZED_BAND_MAC)
    }

    fun openBluetoothSettings(): Boolean {
        return runCatching {
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun readBondedDevicePairs(adapter: BluetoothAdapter): List<Pair<String, String>> {
        if (!hasBluetoothConnectPermission()) return emptyList()
        return runCatching {
            adapter.bondedDevices.orEmpty().mapNotNull { dev ->
                val addr = dev.address?.trim().orEmpty()
                if (addr.isBlank()) null
                else (dev.name?.trim().orEmpty().ifBlank { "Bluetooth Audio" } to addr)
            }
        }.getOrDefault(emptyList())
    }

    private fun resolveTargetBondedDevice(
        adapter: BluetoothAdapter,
        deviceQuery: String?,
        preferAuthorizedOrConnected: Boolean
    ): Pair<String, String>? {
        val paired = readBondedDevicePairs(adapter)
        if (paired.isEmpty()) return null
        val q = deviceQuery?.trim().orEmpty().lowercase()
        if (q.isNotBlank()) {
            paired.firstOrNull { (name, addr) ->
                name.lowercase().contains(q) || addr.lowercase().contains(q)
            }?.let { return it }
        }
        val cur = _state.value
        if (preferAuthorizedOrConnected) {
            if (cur.connectedAudioDeviceAddress.isNotBlank()) {
                paired.firstOrNull { it.second.equals(cur.connectedAudioDeviceAddress, ignoreCase = true) }
                    ?.let { return it }
            }
            if (cur.authorizedBandAddress.isNotBlank()) {
                paired.firstOrNull { it.second.equals(cur.authorizedBandAddress, ignoreCase = true) }
                    ?.let { return it }
            }
        } else if (cur.authorizedBandAddress.isNotBlank()) {
            paired.firstOrNull { it.second.equals(cur.authorizedBandAddress, ignoreCase = true) }
                ?.let { return it }
        }
        return paired.firstOrNull()
    }

    @SuppressLint("MissingPermission")
    private suspend fun invokeProfileConnectOrDisconnect(
        adapter: BluetoothAdapter,
        device: BluetoothDevice,
        connect: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val methodName = if (connect) "connect" else "disconnect"
        var invokedAny = false
        for (profileType in listOf(BluetoothProfile.HEADSET, BluetoothProfile.A2DP)) {
            val deferred = CompletableDeferred<Boolean>()
            val listener = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    val result = runCatching {
                        val method = proxy.javaClass.getMethod(methodName, BluetoothDevice::class.java)
                        (method.invoke(proxy, device) as? Boolean) ?: true
                    }.getOrElse { false }
                    runCatching { adapter.closeProfileProxy(profile, proxy) }
                    if (!deferred.isCompleted) deferred.complete(result)
                }

                override fun onServiceDisconnected(profile: Int) {
                    if (!deferred.isCompleted) deferred.complete(false)
                }
            }
            val requested = runCatching {
                adapter.getProfileProxy(appContext, listener, profileType)
            }.getOrDefault(false)
            if (requested) {
                val res = withTimeoutOrNull(1_600L) { deferred.await() } ?: false
                if (res) invokedAny = true
            }
        }
        invokedAny
    }

    @SuppressLint("MissingPermission")
    suspend fun connectBandDevice(deviceQuery: String? = null): BandControlOutcome = withContext(Dispatchers.IO) {
        val cur = refreshState()
        if (!cur.hasBluetoothPermission) {
            return@withContext BandControlOutcome(
                success = false,
                message = "Bluetooth permission (BLUETOOTH_CONNECT) missing. Please allow Bluetooth permission in Band Hub / App Settings.",
                state = cur
            )
        }
        val adapter = bluetoothManager?.adapter
        if (adapter == null || !cur.isBluetoothOn) {
            val opened = openBluetoothSettings()
            return@withContext BandControlOutcome(
                success = false,
                openedBluetoothSettings = opened,
                message = "Phone Bluetooth OFF hai. Maine Bluetooth Settings khol di hain — Bluetooth on karke Band connect karein.",
                state = refreshState()
            )
        }

        val targetPair = resolveTargetBondedDevice(adapter, deviceQuery, preferAuthorizedOrConnected = false)
        if (targetPair == null) {
            val opened = openBluetoothSettings()
            return@withContext BandControlOutcome(
                success = false,
                openedBluetoothSettings = opened,
                message = "Koi paired Bluetooth Band/Audio device nahi mila. Bluetooth Settings khol di hain — pehle apna Band pair karein.",
                state = refreshState()
            )
        }

        val (targetName, targetAddr) = targetPair
        if (cur.isAuthorizedBandConnected &&
            (cur.connectedAudioDeviceAddress.equals(targetAddr, ignoreCase = true) ||
                cur.connectedAudioDeviceName.equals(targetName, ignoreCase = true))
        ) {
            return@withContext BandControlOutcome(
                success = true,
                deviceName = targetName,
                deviceAddress = targetAddr,
                message = "$targetName pehle se connected hai.",
                state = cur
            )
        }

        val btDevice = runCatching { adapter.getRemoteDevice(targetAddr) }.getOrNull()
        if (btDevice != null) {
            invokeProfileConnectOrDisconnect(adapter, btDevice, connect = true)
            repeat(5) {
                delay(400L)
                val updated = refreshState()
                if (updated.connectedAudioDeviceName.isNotBlank() &&
                    (updated.connectedAudioDeviceAddress.equals(targetAddr, ignoreCase = true) ||
                        updated.connectedAudioDeviceName.contains(targetName, ignoreCase = true))
                ) {
                    if (updated.authorizedBandAddress.isBlank()) {
                        bindAuthorizedBand(targetName, targetAddr)
                    }
                    val finalState = refreshState()
                    return@withContext BandControlOutcome(
                        success = true,
                        deviceName = targetName,
                        deviceAddress = targetAddr,
                        message = "✅ $targetName real-time me Bluetooth se connect ho gaya hai.",
                        state = finalState
                    )
                }
            }
        }

        val latest = refreshState()
        val opened = openBluetoothSettings()
        BandControlOutcome(
            success = false,
            openedBluetoothSettings = opened,
            deviceName = targetName,
            deviceAddress = targetAddr,
            message = "⚠️ '$targetName' auto-connect nahi ho paya (Band powered off/range se bahar ho sakta hai ya Android OS ne system tap maanga hai). Bluetooth Settings khol di hain — wahan tap karein.",
            state = latest
        )
    }

    @SuppressLint("MissingPermission")
    suspend fun disconnectBandDevice(deviceQuery: String? = null): BandControlOutcome = withContext(Dispatchers.IO) {
        val cur = refreshState()
        stopBandScoMic()
        if (!cur.hasBluetoothPermission) {
            return@withContext BandControlOutcome(
                success = false,
                message = "Bluetooth permission missing — Bluetooth disconnect ke liye BLUETOOTH_CONNECT permission chahiye.",
                state = cur
            )
        }
        val adapter = bluetoothManager?.adapter
        if (adapter == null || !cur.isBluetoothOn) {
            return@withContext BandControlOutcome(
                success = false,
                message = "Bluetooth pehle se OFF hai.",
                state = cur
            )
        }
        val hasConnectedAudio = cur.connectedAudioDeviceName.isNotBlank()
        if (!hasConnectedAudio) {
            return@withContext BandControlOutcome(
                success = true,
                message = "Koi bhi Bluetooth Band/audio device abhi connected nahi hai.",
                state = cur
            )
        }

        val targetPair = resolveTargetBondedDevice(adapter, deviceQuery, preferAuthorizedOrConnected = true)
            ?: (cur.connectedAudioDeviceName to cur.connectedAudioDeviceAddress)
        val (targetName, targetAddr) = targetPair
        val btDevice = targetAddr.takeIf { it.isNotBlank() }?.let { addr ->
            runCatching { adapter.getRemoteDevice(addr) }.getOrNull()
        }

        if (btDevice != null) {
            invokeProfileConnectOrDisconnect(adapter, btDevice, connect = false)
            repeat(5) {
                delay(350L)
                val updated = refreshState()
                if (updated.connectedAudioDeviceName.isBlank()) {
                    return@withContext BandControlOutcome(
                        success = true,
                        deviceName = targetName,
                        deviceAddress = targetAddr,
                        message = "🔴 $targetName successfully Bluetooth se disconnect ho gaya hai.",
                        state = updated
                    )
                }
            }
        }

        val latest = refreshState()
        val opened = openBluetoothSettings()
        BandControlOutcome(
            success = false,
            openedBluetoothSettings = opened,
            deviceName = targetName,
            deviceAddress = targetAddr,
            message = "⚠️ Android OS ne '$targetName' ka direct auto-disconnect block kiya. Bluetooth Settings khol di hain — wahan Disconnect tap karein.",
            state = latest
        )
    }

    fun setHardwareLockEnabled(@Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Strict security invariant: hardware lock to Mini boost 4 (41:42:1B:85:1D:85) is always ON.
        prefs.edit()
            .putString(KEY_AUTH_BAND_NAME, AUTHORIZED_BAND_NAME)
            .putString(KEY_AUTH_BAND_ADDRESS, AUTHORIZED_BAND_MAC)
            .putBoolean(KEY_HARDWARE_LOCK, true)
            .apply()
        refreshState()
    }

    /**
     * Strictly finds a connected Bluetooth output AudioDeviceInfo matching Mini boost 4 (41:42:1B:85:1D:85).
     * NEVER returns built-in speaker, earpiece, wired headphones, or any unauthorized Bluetooth device!
     */
    fun findAuthorizedBluetoothOutputDevice(): AudioDeviceInfo? {
        val devices = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }.getOrDefault(emptyList())

        val btOutputs = devices.filter { isBluetoothAudioDeviceType(it.type) }
        if (btOutputs.isEmpty()) return null

        val profileMatch = connectedProfileAddresses.any {
            it.equals(AUTHORIZED_BAND_MAC, ignoreCase = true)
        }

        val eligible = btOutputs.filter { info ->
            val devName = info.productName?.toString().orEmpty()
            val devAddr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.address.orEmpty().trim() else ""
            val hasRealDevAddr = devAddr.isNotBlank() && !devAddr.equals("02:00:00:00:00:00", ignoreCase = true)
            if (hasRealDevAddr) {
                matchesAuthorizedBand(
                    deviceName = devName,
                    deviceAddress = devAddr,
                    authorizedName = AUTHORIZED_BAND_NAME,
                    authorizedAddress = AUTHORIZED_BAND_MAC,
                    hardwareLockEnabled = true
                )
            } else {
                // Only accept masked AudioDeviceInfo if active A2DP/Headset profile confirms exact MAC 41:42:1B:85:1D:85
                profileMatch && devName.contains(AUTHORIZED_BAND_NAME, ignoreCase = true)
            }
        }
        if (eligible.isEmpty()) return null

        // Prefer A2DP -> BLE Headset -> SCO
        return eligible.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            ?: eligible.firstOrNull {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            ?: eligible.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: eligible.first()
    }

    /**
     * Finds connected Bluetooth SCO/BLE input microphone ONLY for authorized MAC (41:42:1B:85:1D:85).
     */
    fun findBluetoothInputDevice(): AudioDeviceInfo? {
        val devices = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        }.getOrDefault(emptyList())

        val btInputs = devices.filter {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
        if (btInputs.isEmpty()) return null

        val profileMatch = connectedProfileAddresses.any {
            it.equals(AUTHORIZED_BAND_MAC, ignoreCase = true)
        }

        return btInputs.firstOrNull { info ->
            val devName = info.productName?.toString().orEmpty()
            val devAddr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.address.orEmpty().trim() else ""
            val hasRealDevAddr = devAddr.isNotBlank() && !devAddr.equals("02:00:00:00:00:00", ignoreCase = true)
            if (hasRealDevAddr) {
                matchesAuthorizedBand(
                    deviceName = devName,
                    deviceAddress = devAddr,
                    authorizedName = AUTHORIZED_BAND_NAME,
                    authorizedAddress = AUTHORIZED_BAND_MAC,
                    hardwareLockEnabled = true
                )
            } else {
                profileMatch && devName.contains(AUTHORIZED_BAND_NAME, ignoreCase = true)
            }
        }
    }

    /**
     * Routes microphone input to the connected Bluetooth Band (HFP/SCO) for hands-free pocket capture.
     */
    @Suppress("DEPRECATION")
    fun startBandScoMic(): Boolean {
        val btOutput = findAuthorizedBluetoothOutputDevice() ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDevices = audioManager.availableCommunicationDevices
                val target = commDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (target != null) {
                    val ok = audioManager.setCommunicationDevice(target)
                    scoMicActive = ok
                    refreshState()
                    return@runCatching ok
                }
            }
            if (audioManager.isBluetoothScoAvailableOffCall) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                scoMicActive = true
                refreshState()
                true
            } else {
                Log.i(TAG, "SCO unavailable off-call for ${btOutput.productName}")
                false
            }
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    fun stopBandScoMic() {
        if (!scoMicActive) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        }
        scoMicActive = false
        refreshState()
    }

    @SuppressLint("MissingPermission")
    fun refreshState(): BluetoothBandState {
        val hasPerm = hasBluetoothConnectPermission()
        val adapter = bluetoothManager?.adapter
        val btOn = runCatching { adapter?.isEnabled == true }.getOrDefault(false)

        val authName = AUTHORIZED_BAND_NAME
        val authAddr = AUTHORIZED_BAND_MAC
        val lockEnabled = true

        val allBtOutputs = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { isBluetoothAudioDeviceType(it.type) }
        }.getOrDefault(emptyList())

        val authorizedOutput = findAuthorizedBluetoothOutputDevice()
        val profileAuthorized = hasPerm && btOn && allBtOutputs.isNotEmpty() &&
            connectedProfileAddresses.any { it.equals(authAddr, ignoreCase = true) }
        val isAuthorizedConnected = authorizedOutput != null || profileAuthorized
        val anyBtOutput = authorizedOutput ?: allBtOutputs.firstOrNull()

        val connectedName = anyBtOutput?.productName?.toString().orEmpty().trim()
            .ifBlank { if (isAuthorizedConnected) authName else "" }
        val connectedAddr = if (anyBtOutput != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            anyBtOutput.address.orEmpty().trim()
        } else ""
            .ifBlank { if (profileAuthorized) authAddr else "" }

        // Build bonded Bluetooth devices list if BLUETOOTH_CONNECT is granted
        val pairedList = mutableListOf<PairedBandDevice>()
        if (hasPerm && adapter != null && btOn) {
            val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
            val connectedNamesLower = allBtOutputs.map { it.productName?.toString().orEmpty().trim().lowercase() }.toSet()
            val connectedAddrsUpper = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                (allBtOutputs.map { it.address.orEmpty().trim().uppercase() } + connectedProfileAddresses)
                    .filter { it.isNotBlank() }.toSet()
            } else connectedProfileAddresses.toSet()

            for (dev in bonded) {
                val dName = runCatching { dev.name }.getOrNull().orEmpty().ifBlank { "Bluetooth Audio" }
                val dAddr = runCatching { dev.address }.getOrNull().orEmpty().uppercase()
                val isConn = (dAddr.isNotBlank() && dAddr in connectedAddrsUpper) ||
                    (dName.isNotBlank() && dName.lowercase() in connectedNamesLower)
                val isAuth = dAddr.equals(authAddr, ignoreCase = true)
                pairedList.add(
                    PairedBandDevice(
                        name = dName,
                        address = dAddr,
                        isConnectedNow = isConn,
                        isAuthorized = isAuth
                    )
                )
            }
        }
        val sortedPaired = pairedList.sortedWith(
            compareByDescending<PairedBandDevice> { it.isAuthorized }
                .thenByDescending { it.isConnectedNow }
                .thenBy { it.name.lowercase() }
        )

        val summary = when {
            isAuthorizedConnected -> "🎧 $authName ($authAddr) Verified • BT Audio Only"
            !hasPerm -> "🔒 BLUETOOTH_CONNECT Permission Required"
            allBtOutputs.isNotEmpty() -> {
                "🔒 Unverified Device (${connectedName.ifBlank { "Unknown" }}) • Connect $authName ($authAddr)"
            }
            !btOn -> "🔒 Unverified • Bluetooth OFF"
            else -> "🔒 Unverified • Connect $authName ($authAddr)"
        }

        val updated = BluetoothBandState(
            isBluetoothOn = btOn,
            hasBluetoothPermission = hasPerm,
            hardwareLockEnabled = lockEnabled,
            authorizedBandName = authName,
            authorizedBandAddress = authAddr,
            connectedAudioDeviceName = connectedName,
            connectedAudioDeviceAddress = connectedAddr,
            isAnyBluetoothAudioConnected = allBtOutputs.isNotEmpty(),
            isAuthorizedBandConnected = isAuthorizedConnected,
            isBandScoMicActive = scoMicActive,
            pairedDevices = sortedPaired,
            statusSummary = summary
        )
        _state.value = updated
        if (isAuthorizedConnected) {
            AgentRuntimeState.update {
                if (it.lastBandAudioBlockedNotice.isNotBlank()) it.copy(lastBandAudioBlockedNotice = "") else it
            }
        }
        return updated
    }

    fun getConnectionStatusHindi(): String {
        val st = refreshState()
        return if (st.isAuthorizedBandConnected) {
            "आपका $AUTHORIZED_BAND_NAME ($AUTHORIZED_BAND_MAC) ब्लूटूथ से वेरीफाइड और कनेक्टेड है।"
        } else {
            "असत्यापित डिवाइस: कृपया $AUTHORIZED_BAND_NAME ($AUTHORIZED_BAND_MAC) कनेक्ट करें।"
        }
    }

    companion object {
        private const val TAG = "TapMindBandMgr"
        private const val DISCONNECT_CONFIRM_DELAY_MS = 2_500L
        private const val PREFS_NAME = "tapmind_smart_band_prefs"
        private const val KEY_AUTH_BAND_NAME = "authorized_band_name"
        private const val KEY_AUTH_BAND_ADDRESS = "authorized_band_address"
        private const val KEY_HARDWARE_LOCK = "hardware_lock_enabled"

        const val AUTHORIZED_BAND_NAME = "Mini boost 4"
        const val AUTHORIZED_BAND_MAC = "41:42:1B:85:1D:85"

        @Volatile
        private var INSTANCE: TapMindBluetoothBandManager? = null

        fun getInstance(context: Context): TapMindBluetoothBandManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: TapMindBluetoothBandManager(context.applicationContext).also { INSTANCE = it }
            }
        }

        fun isBluetoothAudioDeviceType(type: Int): Boolean {
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            ) {
                return true
            }
            return false
        }

        /**
         * Strict MAC-verified anti-spoofing band-matching predicate:
         * - When hardwareLockEnabled is true and authorizedAddress is provided, ONLY an exact MAC match passes.
         *   Name-only spoofing (same Bluetooth name, different or missing MAC) is strictly REJECTED.
         */
        fun matchesAuthorizedBand(
            deviceName: String,
            deviceAddress: String,
            authorizedName: String,
            authorizedAddress: String,
            hardwareLockEnabled: Boolean
        ): Boolean {
            if (!hardwareLockEnabled) return true
            val cleanAuthName = authorizedName.trim()
            val cleanAuthAddr = authorizedAddress.trim()
            val cleanDevAddr = deviceAddress.trim()
            val cleanDevName = deviceName.trim()

            if (cleanAuthAddr.isNotBlank()) {
                if (cleanDevAddr.isBlank() || cleanDevAddr.equals("02:00:00:00:00:00", ignoreCase = true)) {
                    return false
                }
                return cleanAuthAddr.equals(cleanDevAddr, ignoreCase = true)
            }
            if (cleanAuthName.isNotBlank() && cleanDevName.isNotBlank()) {
                return cleanDevName.equals(cleanAuthName, ignoreCase = true)
            }
            return false
        }
    }
}
