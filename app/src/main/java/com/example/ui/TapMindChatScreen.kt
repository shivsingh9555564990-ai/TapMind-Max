package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.skydive.agent.core.DeepXHostBridge
import ai.skydive.agent.ui.DeepXEmbeddedAppRoot
import com.example.R
import com.example.agent.AgentLiveState
import com.example.agent.AgentRunStatus
import com.example.agent.PermissionGateIds
import com.example.agent.PermissionStatusReport
import com.example.agent.PermissionUtils
import com.example.ai.MaleVoicePlaybackState
import com.example.ai.UpfrontInputFieldSpec
import com.example.data.ChatMessageEntity
import com.example.data.ChatSessionEntity
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import com.example.agent.AppNavigationTarget
import com.example.agent.PendingDocumentPickRequest
import com.example.agent.TapMindAppMode
import com.example.agent.TaskPlanHeadingItem
import com.example.agent.TaskPlanStatus
import com.example.agent.TaskSubMode
import com.example.agent.TranslatorDirection
import com.example.band.BluetoothBandState
import com.example.band.TapMindBluetoothBandManager
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindErrorRose
import com.example.ui.theme.TapMindIndigo
import com.example.ui.theme.TapMindSuccessGreen
import com.example.ui.theme.TapMindWarningAmber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class TapMindNavTab(val label: String) {
    TASK_AGENT("Task"),
    NORMAL_AI("Normal AI"),
    DEEPX("DeepX"),
    BAND_HUB("Band Hub")
}

@Composable
fun TapMindChatScreen(
    viewModel: ChatViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val taskMessages by viewModel.taskMessages.collectAsStateWithLifecycle()
    val taskSessions by viewModel.taskSessions.collectAsStateWithLifecycle()
    val activeTaskSessionId by viewModel.activeTaskSessionId.collectAsStateWithLifecycle()
    val normalMessages by viewModel.normalMessages.collectAsStateWithLifecycle()
    val normalSessions by viewModel.normalSessions.collectAsStateWithLifecycle()
    val activeNormalSessionId by viewModel.activeNormalSessionId.collectAsStateWithLifecycle()
    val memories by viewModel.memories.collectAsStateWithLifecycle()
    val lectureNotes by viewModel.lectureNotes.collectAsStateWithLifecycle()
    val liveState by viewModel.agentLiveState.collectAsStateWithLifecycle()
    val bandState by viewModel.bandState.collectAsStateWithLifecycle()
    val maleVoiceState by viewModel.maleVoiceState.collectAsStateWithLifecycle()
    val permissionStatus by viewModel.permissionStatus.collectAsStateWithLifecycle()
    val skippedPermissionIds by viewModel.skippedPermissionIds.collectAsStateWithLifecycle()
    val inputText by viewModel.inputText.collectAsStateWithLifecycle()
    val providerConfig by viewModel.providerConfig.collectAsStateWithLifecycle()
    val fetchedModelsByProvider by viewModel.fetchedModelsByProvider.collectAsStateWithLifecycle()
    val planCustomFetchedModels by viewModel.planCustomFetchedModels.collectAsStateWithLifecycle()
    val isFetchingModels by viewModel.isFetchingModels.collectAsStateWithLifecycle()
    val providerStatusMessage by viewModel.providerStatusMessage.collectAsStateWithLifecycle()
    val guardianName by viewModel.guardianName.collectAsStateWithLifecycle()
    val guardianPhone by viewModel.guardianPhone.collectAsStateWithLifecycle()
    val sosContacts by viewModel.sosContacts.collectAsStateWithLifecycle()
    val sosSaveStatus by viewModel.sosSaveStatus.collectAsStateWithLifecycle()
    val isDispatchingSos by viewModel.isDispatchingSos.collectAsStateWithLifecycle()
    val pendingDocumentPickRequest by viewModel.pendingDocumentPickRequest.collectAsStateWithLifecycle()
    val pendingNavigationRequest by viewModel.pendingNavigationRequest.collectAsStateWithLifecycle()
    val musicState by viewModel.musicState.collectAsStateWithLifecycle()
    val virtualBrowserState by viewModel.virtualBrowserState.collectAsStateWithLifecycle()

    var showProviderSheet by remember { mutableStateOf(false) }
    var showChatSessionsSheet by remember { mutableStateOf(false) }
    var showMusicLibrarySheet by remember { mutableStateOf(false) }
    var showVirtualBrowserSheet by remember { mutableStateOf(false) }
    val musicAudioPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.importLocalAudioUri(uri)
        }
    }
    // Initialize tab cleanly from persisted mode; sync smoothly when AI/user explicitly changes mode
    var activeTab by remember {
        mutableStateOf(
            if (liveState.activeAppMode == TapMindAppMode.TASK_MODE) {
                TapMindNavTab.TASK_AGENT
            } else {
                TapMindNavTab.NORMAL_AI
            }
        )
    }
    var recordingSubTabSignal by remember { mutableIntStateOf(0) }
    val deepXHostTabSignal by DeepXHostBridge.openDeepXTabSignal.collectAsStateWithLifecycle()

    LaunchedEffect(deepXHostTabSignal) {
        if (deepXHostTabSignal > 0) {
            activeTab = TapMindNavTab.DEEPX
        }
    }

    var activeAiDocPickRequest by remember { mutableStateOf<PendingDocumentPickRequest?>(null) }
    val aiRequestedDocPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val req = activeAiDocPickRequest
        activeAiDocPickRequest = null
        if (req != null && uri != null) {
            val saved = viewModel.saveDocumentToVault(req.key, req.labelHindi, uri)
            val feedbackText = if (saved != null) {
                "📄 Saved to Vault: ${saved.labelHindi} (${saved.displayName})"
            } else {
                "⚠️ Document सेव नहीं हो सका।"
            }
            android.widget.Toast.makeText(context, feedbackText, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    LaunchedEffect(liveState.activeAppMode) {
        if (liveState.activeAppMode == TapMindAppMode.TASK_MODE && activeTab == TapMindNavTab.NORMAL_AI) {
            activeTab = TapMindNavTab.TASK_AGENT
        } else if (liveState.activeAppMode == TapMindAppMode.NORMAL_MODE && activeTab == TapMindNavTab.TASK_AGENT) {
            activeTab = TapMindNavTab.NORMAL_AI
        }
    }

    LaunchedEffect(pendingNavigationRequest?.requestId) {
        val req = pendingNavigationRequest ?: return@LaunchedEffect
        when (req.target) {
            AppNavigationTarget.TASK_AGENT -> activeTab = TapMindNavTab.TASK_AGENT
            AppNavigationTarget.NORMAL_AI -> activeTab = TapMindNavTab.NORMAL_AI
            AppNavigationTarget.NOTES_PDF -> {
                activeTab = TapMindNavTab.BAND_HUB
                recordingSubTabSignal += 1
            }
            AppNavigationTarget.BAND_HUB -> activeTab = TapMindNavTab.BAND_HUB
            AppNavigationTarget.SETTINGS -> showProviderSheet = true
        }
        viewModel.clearPendingUiNavigation()
    }

    LaunchedEffect(pendingDocumentPickRequest?.requestId) {
        val req = pendingDocumentPickRequest ?: return@LaunchedEffect
        activeAiDocPickRequest = req
        viewModel.clearPendingDocumentPickRequest()
        runCatching {
            aiRequestedDocPickerLauncher.launch(arrayOf("image/*", "application/pdf", "*/*"))
        }.onFailure {
            activeAiDocPickRequest = null
        }
    }

    val isNormalTab = activeTab == TapMindNavTab.NORMAL_AI
    val displayedMessages = if (isNormalTab) normalMessages else taskMessages
    val displayedSessions = if (isNormalTab) normalSessions else taskSessions
    val displayedSessionId = if (isNormalTab) activeNormalSessionId else activeTaskSessionId

    // Separate LazyListState per mode prevents stale scroll offsets / blank viewports on tab switches
    val normalListState = rememberLazyListState()
    val taskListState = rememberLazyListState()
    val activeListState = if (isNormalTab) normalListState else taskListState
    var scrollToBottomJob by remember { mutableStateOf<Job?>(null) }
    var lastScrollBtnClickMs by remember { mutableStateOf(0L) }

    BackHandler(enabled = activeTab != TapMindNavTab.NORMAL_AI) {
        activeTab = TapMindNavTab.NORMAL_AI
        viewModel.selectAppMode(TapMindAppMode.NORMAL_MODE)
    }

    // Re-check all permissions & Bluetooth band connection on resume (plus delayed follow-up for OS commit lag)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermissions(scheduleFollowUpRecheck = true)
                viewModel.refreshBandState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val windowInfo = LocalWindowInfo.current
    LaunchedEffect(windowInfo.isWindowFocused) {
        if (windowInfo.isWindowFocused) {
            viewModel.refreshPermissions(scheduleFollowUpRecheck = true)
            viewModel.refreshBandState()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.refreshPermissions(scheduleFollowUpRecheck = true)
        viewModel.refreshBandState()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshPermissions(scheduleFollowUpRecheck = true)
        if (!granted) {
            PermissionUtils.openNotificationSettingsDirect(context)
        }
    }

    var redirectedFromGateOnDeny by remember { mutableStateOf(false) }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        viewModel.refreshPermissions(scheduleFollowUpRecheck = true)
        viewModel.refreshBandState()
        val allGranted = results.values.all { it }
        if (!allGranted && redirectedFromGateOnDeny) {
            PermissionUtils.openAppDetailsSettings(context)
        }
        redirectedFromGateOnDeny = false
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        viewModel.refreshPermissions(scheduleFollowUpRecheck = true)
        val anyLocationGranted = results.values.any { it }
        if (!anyLocationGranted && redirectedFromGateOnDeny) {
            PermissionUtils.openAppDetailsSettings(context)
        }
        redirectedFromGateOnDeny = false
    }

    var pendingEnableWakeWordAfterMicGrant by remember { mutableStateOf(false) }
    var pendingStartLectureRecordingAfterMicGrant by remember { mutableStateOf(false) }
    var pendingConnectLiveModeAfterMicGrant by remember { mutableStateOf<TapMindNavTab?>(null) }
    var showPermissionsPanelExpanded by remember { mutableStateOf(false) }

    val lectureRecordingPermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshPermissions()
        viewModel.refreshBandState()
        val shouldStart = pendingStartLectureRecordingAfterMicGrant
        pendingStartLectureRecordingAfterMicGrant = false
        if (shouldStart) {
            if (PermissionUtils.isMicrophonePermissionGranted(context)) {
                viewModel.startLectureRecording()
            } else {
                android.widget.Toast.makeText(
                    context,
                    "Recording के लिए Microphone permission Allow करना ज़रूरी है।",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                PermissionUtils.openAppDetailsSettings(context)
            }
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshPermissions()
        val startWake = pendingEnableWakeWordAfterMicGrant
        val startLecture = pendingStartLectureRecordingAfterMicGrant
        val connectLiveTab = pendingConnectLiveModeAfterMicGrant
        pendingEnableWakeWordAfterMicGrant = false
        pendingStartLectureRecordingAfterMicGrant = false
        pendingConnectLiveModeAfterMicGrant = null

        if (granted) {
            if (startWake && !liveState.isHeyMindWakeWordEnabled) {
                viewModel.toggleHeyMindWakeWord()
            } else if (liveState.isHeyMindWakeWordEnabled) {
                viewModel.syncHeyMindWakeWord()
            }
            if (startLecture) {
                viewModel.startLectureRecording()
            }
            when (connectLiveTab) {
                TapMindNavTab.NORMAL_AI -> viewModel.connectNormalLiveVoiceSession(startVoiceLoop = true)
                TapMindNavTab.TASK_AGENT -> viewModel.connectTaskLiveVoiceSession(startVoiceLoop = true)
                else -> Unit
            }
        } else {
            PermissionUtils.openAppDetailsSettings(context)
        }
    }

    val assistantRoleLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshPermissions(scheduleFollowUpRecheck = true)
        if (!PermissionUtils.isDefaultAssistantEnabled(context)) {
            PermissionUtils.openDefaultAssistantSettingsDirect(context)
        }
    }

    // Built-in Android Speech-to-Text launcher for manual mic button in chat bar
    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                viewModel.sendUnifiedCommand(spoken)
            }
        }
    }

    val coroutineScope = rememberCoroutineScope()

    var showStopTaskConfirmDialog by remember { mutableStateOf(false) }
    val isPlanThinkingNow = false
    val hasPlanCardAtBottom = !isNormalTab && (
        liveState.taskPlanItems.isNotEmpty() ||
            liveState.queuedPlanBatchesCount > 0
        )

    fun computeEstimatedLastListIndex(): Int {
        val hasPartialPreview = liveState.normalLivePartialTranscript.isNotBlank() &&
            (isNormalTab || liveState.isListeningVoice)
        var count = displayedMessages.size
        if (!isNormalTab) {
            count += 1 // quick control dock only (Task Mode is Execute-only)
        }
        if (liveState.pendingUpfrontInputs != null) count += 1
        if (displayedMessages.isEmpty() && !hasPartialPreview) count += 1 // empty welcome state
        if (hasPartialPreview) count += 1
        if (hasPlanCardAtBottom) count += 1
        return (count - 1).coerceAtLeast(0)
    }

    // Safe auto-scroll to latest message + inline task checklist card without colliding with manual down-arrow taps
    LaunchedEffect(displayedSessionId, activeTab) {
        scrollToBottomJob?.cancel()
        if (displayedMessages.isNotEmpty() || hasPlanCardAtBottom) {
            runCatching { activeListState.scrollToItem(computeEstimatedLastListIndex()) }
        }
    }

    LaunchedEffect(
        displayedMessages.size,
        displayedMessages.lastOrNull()?.id,
        liveState.taskPlanItems.size,
        liveState.taskPlanOverview,
        isPlanThinkingNow
    ) {
        if ((displayedMessages.isNotEmpty() || hasPlanCardAtBottom) && scrollToBottomJob?.isActive != true) {
            runCatching { activeListState.scrollToItem(computeEstimatedLastListIndex()) }
        }
    }

    if (!permissionStatus.isGateSatisfied(skippedPermissionIds)) {
        PermissionSetupGateScreen(
            permissionStatus = permissionStatus,
            bandState = bandState,
            skippedPermissionIds = skippedPermissionIds,
            onRequestMicrophone = {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            },
            onRequestBluetooth = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    redirectedFromGateOnDeny = true
                    bluetoothPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.BLUETOOTH_CONNECT,
                            Manifest.permission.BLUETOOTH_SCAN
                        )
                    )
                } else {
                    PermissionUtils.openBluetoothSettingsDirect(context)
                }
            },
            onRequestNotifications = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    PermissionUtils.openNotificationSettingsDirect(context)
                }
            },
            onRequestLocation = {
                redirectedFromGateOnDeny = true
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            },
            onOpenAccessibilitySettings = {
                PermissionUtils.openAccessibilitySettingsDirect(context)
            },
            onOpenOverlaySettings = {
                PermissionUtils.openOverlaySettingsDirect(context)
            },
            onOpenBatterySettings = {
                PermissionUtils.openBatteryOptimizationSettingsDirect(context)
            },
            onOpenDefaultAssistant = {
                val roleIntent = PermissionUtils.createAssistantRoleRequestIntent(context)
                if (roleIntent != null) {
                    runCatching { assistantRoleLauncher.launch(roleIntent) }.onFailure {
                        PermissionUtils.openDefaultAssistantSettingsDirect(context)
                    }
                } else {
                    PermissionUtils.openDefaultAssistantSettingsDirect(context)
                }
            },
            onOpenWriteSettings = {
                PermissionUtils.openWriteSettingsDirect(context)
            },
            onOpenDndPolicySettings = {
                PermissionUtils.openDndPolicySettingsDirect(context)
            },
            onRefreshStatus = {
                viewModel.refreshPermissions(scheduleFollowUpRecheck = true)
                viewModel.refreshBandState()
            },
            onSkipPermission = { permissionId ->
                viewModel.skipPermission(permissionId)
            },
            onContinueWithoutMissing = {
                viewModel.skipAllRemainingPermissions()
            },
            modifier = modifier
        )
        return
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            if (activeTab != TapMindNavTab.DEEPX) {
                TapMindTopHeader(
                    liveState = liveState,
                    permissionStatus = permissionStatus,
                    sessionsCount = displayedSessions.size,
                    onNewChat = { viewModel.startNewChatForMode(isNormal = isNormalTab) },
                    onOpenChatSessions = { showChatSessionsSheet = true },
                    onOpenProviderSettings = {
                        viewModel.clearProviderStatusMessage()
                        showProviderSheet = true
                    },
                    onToggleMute = { viewModel.toggleVoiceMute() },
                    onMinimizeToFloatingOrb = {
                        val canDrawOrb = com.example.agent.TapMindAccessibilityService.instance.value != null ||
                            PermissionUtils.isOverlayPermissionGranted(context)
                        if (!canDrawOrb) {
                            android.widget.Toast.makeText(
                                context,
                                "Floating AI Orb ke liye Display Over Other Apps permission Allow karein.",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                            PermissionUtils.openOverlaySettingsDirect(context)
                        } else {
                            com.example.agent.TapMindAgentService.enterFloatingSkydiveMode(context)
                            val moved = (context as? Activity)?.moveTaskToBack(true) == true
                            if (!moved) {
                                val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                                    addCategory(Intent.CATEGORY_HOME)
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                runCatching { context.startActivity(homeIntent) }
                            }
                        }
                    }
                )
            }
        },
        bottomBar = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (musicState.currentTrack != null || musicState.isBuffering) {
                    MiniMusicPlayerBar(
                        musicState = musicState,
                        onTogglePlayPause = { viewModel.toggleMusicPlayPause() },
                        onNext = { viewModel.musicNext() },
                        onDownloadCurrent = {
                            musicState.currentTrack?.let { viewModel.downloadMusicTrack(it) }
                        },
                        onOpenLibrary = { showMusicLibrarySheet = true },
                        onStop = { viewModel.musicStop() }
                    )
                }
                if (activeTab == TapMindNavTab.TASK_AGENT || activeTab == TapMindNavTab.NORMAL_AI) {
                    val isNormalTab = activeTab == TapMindNavTab.NORMAL_AI
                    val isLockedNow = !bandState.isAppUnlockedForBand
                    val isAiRunning = liveState.status == AgentRunStatus.RUNNING ||
                        liveState.status == AgentRunStatus.PLANNING ||
                        liveState.status == AgentRunStatus.ASKING_USER_VOICE ||
                        liveState.isNormalAiResponding ||
                        liveState.liveGoogleSearchStatus.isNotBlank()
                    TapMindChatInputBar(
                        inputText = inputText,
                        isListeningVoice = liveState.isListeningVoice,
                        isAiRunning = isAiRunning,
                        isNormalMode = isNormalTab,
                        isLockedByBand = isLockedNow,
                        isBandDisconnectedNotice = isLockedNow,
                        onInputChanged = viewModel::updateInputText,
                        onSendClick = {
                            if (!permissionStatus.isNotificationEnabled &&
                                PermissionGateIds.NOTIFICATIONS !in skippedPermissionIds &&
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                            ) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            viewModel.sendUnifiedCommand(preferNormalMode = isNormalTab)
                        },
                        onStopAiClick = {
                            if (activeTab == TapMindNavTab.TASK_AGENT) {
                                showStopTaskConfirmDialog = true
                            } else {
                                viewModel.stopActiveAiAndDisconnect(isNormalTab = true)
                            }
                        },
                        onMicClick = {
                            if (!permissionStatus.isMicrophoneEnabled) {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else if (activeTab == TapMindNavTab.NORMAL_AI) {
                                viewModel.triggerNormalVoiceTurn()
                            } else {
                                val voiceIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                    putExtra(
                                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                                    )
                                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                                    putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                                    putExtra(RecognizerIntent.EXTRA_PROMPT, "बोलिए TapMind को क्या करना है...")
                                }
                                runCatching { voiceLauncher.launch(voiceIntent) }.onFailure {
                                    viewModel.triggerVoiceListenNow()
                                }
                            }
                        }
                    )
                }

                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 4.dp
                ) {
                    NavigationBarItem(
                        selected = activeTab == TapMindNavTab.TASK_AGENT,
                        onClick = {
                            activeTab = TapMindNavTab.TASK_AGENT
                            viewModel.selectAppMode(TapMindAppMode.TASK_MODE)
                        },
                        icon = { Icon(Icons.Default.TouchApp, contentDescription = "Task Mode") },
                        label = { Text("Task") },
                        modifier = Modifier.testTag("nav_tab_task")
                    )
                    NavigationBarItem(
                        selected = activeTab == TapMindNavTab.NORMAL_AI,
                        onClick = {
                            activeTab = TapMindNavTab.NORMAL_AI
                            viewModel.selectAppMode(TapMindAppMode.NORMAL_MODE)
                        },
                        icon = { Icon(Icons.Default.SmartToy, contentDescription = "Normal AI") },
                        label = { Text("Normal AI") },
                        modifier = Modifier.testTag("nav_tab_normal_ai")
                    )
                    NavigationBarItem(
                        selected = activeTab == TapMindNavTab.DEEPX,
                        onClick = { activeTab = TapMindNavTab.DEEPX },
                        icon = { Icon(Icons.Default.Psychology, contentDescription = "DeepX Jarvis") },
                        label = { Text("DeepX") },
                        modifier = Modifier.testTag("nav_tab_deepx")
                    )
                    NavigationBarItem(
                        selected = activeTab == TapMindNavTab.BAND_HUB,
                        onClick = {
                            activeTab = TapMindNavTab.BAND_HUB
                            viewModel.refreshBandState()
                        },
                        icon = {
                            Icon(
                                imageVector = if (bandState.isAuthorizedBandConnected) {
                                    Icons.Default.BluetoothConnected
                                } else {
                                    Icons.Default.Headphones
                                },
                                contentDescription = "Smart Band Hub"
                            )
                        },
                        label = { Text("Band Hub") },
                        modifier = Modifier.testTag("nav_tab_band_hub")
                    )
                }
            }
        }
    ) { innerPadding ->
        val bodyBottomPad = innerPadding.calculateBottomPadding()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (activeTab == TapMindNavTab.DEEPX) {
                        Modifier
                            .padding(bottom = bodyBottomPad)
                            .consumeWindowInsets(PaddingValues(bottom = bodyBottomPad))
                    } else {
                        Modifier.padding(innerPadding)
                    }
                )
        ) {
            if (liveState.isAlarmRinging) {
                AlarmRingingBanner(
                    alarmLabel = liveState.ringingAlarmLabel.ifBlank { "TapMind Alarm" },
                    onStopAlarm = { viewModel.stopRingingAlarm() }
                )
            }

            // Show Band Status Strip only on TapMind's own tabs (never intrude on isolated DeepX root)
            val showBandStrip = activeTab != TapMindNavTab.DEEPX && (
                activeTab == TapMindNavTab.BAND_HUB ||
                    bandState.isAuthorizedBandConnected ||
                    liveState.activeTimerRemainingSec > 0 ||
                    liveState.isRecordingLecture
                )
            if (showBandStrip) {
                SmartBandStatusStrip(
                    bandState = bandState,
                    liveState = liveState,
                    onOpenBandHub = {
                        activeTab = TapMindNavTab.BAND_HUB
                        viewModel.refreshBandState()
                    }
                )
            }

            if (virtualBrowserState.isActive) {
                VirtualBrowserLivePill(
                    browserState = virtualBrowserState,
                    onWatchLive = { showVirtualBrowserSheet = true },
                    onCloseBrowser = { viewModel.closeVirtualBrowser() }
                )
            }

            when (activeTab) {
                TapMindNavTab.BAND_HUB -> {
                    SmartBandHubScreen(
                        liveState = liveState,
                        bandState = bandState,
                        permissionStatus = permissionStatus,
                        memories = memories,
                        guardianName = guardianName,
                        guardianPhone = guardianPhone,
                        sosContacts = sosContacts,
                        sosSaveStatus = sosSaveStatus,
                        isDispatchingSos = isDispatchingSos,
                        onRequestBluetoothPermission = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                bluetoothPermissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.BLUETOOTH_CONNECT,
                                        Manifest.permission.BLUETOOTH_SCAN
                                    )
                                )
                            }
                        },
                        onRequestLocationPermission = {
                            locationPermissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        },
                        onRequestMicPermission = {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        },
                        onOpenBluetoothSettings = { PermissionUtils.openBluetoothSettingsDirect(context) },
                        onRefreshBand = { viewModel.refreshBandState() },
                        onTestBandSpeaker = { viewModel.testBandSpeakerAudio() },
                        onBindBandDevice = { name, addr -> viewModel.bindAuthorizedBand(name, addr) },
                        onClearAuthorizedBand = { viewModel.clearAuthorizedBand() },
                        onToggleHardwareLock = { viewModel.setHardwareLockEnabled(it) },
                        onSelectActivationMode = { viewModel.selectActivationMode(it) },
                        onSelectTranslatorMode = { viewModel.selectTranslatorMode(it) },
                        onSelectOfflineLanguage = { viewModel.selectOfflineVoiceLanguage(it) },
                        onDownloadOfflineVoiceModels = { viewModel.downloadOrRefreshOfflineVoiceModels() },
                        onStartStudyTimer = { mins, lbl -> viewModel.startStudyTimer(mins, lbl) },
                        onCancelStudyTimer = { viewModel.cancelStudyTimer() },
                        onStopAlarm = { viewModel.stopRingingAlarm() },
                        onRunOfflineUtility = { viewModel.runOfflineUtilityCheck() },
                        onAddMemory = { k, v -> viewModel.addPersonalMemory(k, v) },
                        onDeleteMemory = { viewModel.deletePersonalMemory(it) },
                        onSaveDocumentToVault = { key, label, uri -> viewModel.saveDocumentToVault(key, label, uri) },
                        onDeleteDocumentFromVault = { key -> viewModel.removeDocumentFromVault(key) },
                        onSaveGuardian = { n, p -> viewModel.saveGuardianContact(n, p) },
                        onRemoveSosContact = { p -> viewModel.removeSosContact(p) },
                        onSetPrimarySosContact = { p -> viewModel.setPrimarySosContact(p) },
                        onResetSosSaveStatus = { viewModel.resetSosSaveStatus() },
                        onTriggerSos = { targetPhone, channel -> viewModel.triggerEmergencySos(context, targetPhone, channel) },
                        onClearFeedback = { viewModel.clearBandHubFeedback() },
                        lectureNotes = lectureNotes,
                        onRequestRecordingPermissions = {
                            pendingStartLectureRecordingAfterMicGrant = false
                            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                perms.add(Manifest.permission.BLUETOOTH_CONNECT)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                perms.add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            lectureRecordingPermissionsLauncher.launch(perms.toTypedArray())
                        },
                        onSelectMicSource = { viewModel.selectLectureMicSource(it) },
                        onStartRecording = {
                            if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
                                pendingStartLectureRecordingAfterMicGrant = true
                                val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    perms.add(Manifest.permission.BLUETOOTH_CONNECT)
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                                }
                                lectureRecordingPermissionsLauncher.launch(perms.toTypedArray())
                            } else {
                                viewModel.startLectureRecording()
                            }
                        },
                        onStopRecording = { viewModel.stopLectureRecordingAndGeneratePdf() },
                        onReadNoteOnBand = { viewModel.readNoteAloudOnBand(it) },
                        onDeleteNote = { viewModel.deleteLectureNote(it) },
                        recordingTabSignal = recordingSubTabSignal
                    )
                }

                TapMindNavTab.DEEPX -> {
                    val isUnlocked = bandState.isAuthorizedBandConnected && bandState.isAppUnlockedForBand
                    if (!isUnlocked) {
                        Surface(
                            modifier = Modifier
                                .fillMaxSize()
                                .statusBarsPadding(),
                            color = MaterialTheme.colorScheme.surface
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = "Hardware Locked",
                                    tint = TapMindErrorRose,
                                    modifier = Modifier.size(56.dp)
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(
                                    text = "DeepX Hardware Locked",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = TapMindErrorRose,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "DeepX is hardware-locked to ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}). Audio output is strictly restricted to your band speaker.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(20.dp))
                                Button(
                                    onClick = { activeTab = TapMindNavTab.BAND_HUB },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = TapMindCyan,
                                        contentColor = Color(0xFF080D1A)
                                    ),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("goto_band_hub_lock_btn")
                                ) {
                                    Text(
                                        text = "Go to Band Hub & Connect",
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    } else {
                        DeepXEmbeddedAppRoot(modifier = Modifier.fillMaxSize())
                    }
                }

                TapMindNavTab.TASK_AGENT, TapMindNavTab.NORMAL_AI -> {
                    // Keep Quick Control Dock fixed on Normal AI tab; on Task Mode tab it scrolls inside LazyColumn for max chat space!
                    if (activeTab == TapMindNavTab.NORMAL_AI) {
                        TapMindQuickControlDock(
                            isNormalTab = true,
                            liveState = liveState,
                            isLockedByBand = !bandState.isAppUnlockedForBand,
                            missingPermissionsCount = permissionStatus.missingRequiredPermissionsCount,
                            isPermissionsExpanded = showPermissionsPanelExpanded,
                            onTogglePermissionsExpanded = { showPermissionsPanelExpanded = !showPermissionsPanelExpanded },
                            onToggleLiveSession = {
                                if (liveState.isNormalLiveWsConnected) {
                                    viewModel.disconnectNormalLiveVoiceSession()
                                } else if (!permissionStatus.isMicrophoneEnabled) {
                                    pendingConnectLiveModeAfterMicGrant = TapMindNavTab.NORMAL_AI
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else {
                                    viewModel.connectNormalLiveVoiceSession(startVoiceLoop = true)
                                }
                            },
                            onToggleHeyRemind = {
                                if (!permissionStatus.isMicrophoneEnabled) {
                                    pendingEnableWakeWordAfterMicGrant = true
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else {
                                    viewModel.toggleHeyMindWakeWord()
                                }
                            },
                            onToggleDemoMax = {
                                viewModel.setDemoMaxStreamingEnabled(!liveState.isDemoMaxStreamingEnabled)
                            },
                            isMusicPlaying = musicState.isPlaying,
                            onOpenMusicPlayer = {
                                if (musicState.searchResults.isEmpty() && !musicState.isSearching) {
                                    viewModel.searchMusic("")
                                }
                                showMusicLibrarySheet = true
                            }
                        )
                    }

                    // Collapsible Permission Setup Card (expands cleanly only when user taps Setup)
                    AnimatedVisibility(
                        visible = showPermissionsPanelExpanded && !permissionStatus.allRequiredPermissionsGranted,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        PermissionRedirectBanner(
                            permissionStatus = permissionStatus,
                            onEnableAccessibility = {
                                PermissionUtils.openAccessibilitySettingsDirect(context)
                            },
                            onEnableOverlay = {
                                PermissionUtils.openOverlaySettingsDirect(context)
                            },
                            onEnableNotifications = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    PermissionUtils.openNotificationSettingsDirect(context)
                                }
                            },
                            onEnableMicrophone = {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            },
                            onEnableDefaultAssistant = {
                                val roleIntent = PermissionUtils.createAssistantRoleRequestIntent(context)
                                if (roleIntent != null) {
                                    runCatching { assistantRoleLauncher.launch(roleIntent) }.onFailure {
                                        PermissionUtils.openDefaultAssistantSettingsDirect(context)
                                    }
                                } else {
                                    PermissionUtils.openDefaultAssistantSettingsDirect(context)
                                }
                            },
                            onOpenBatteryOptimization = {
                                PermissionUtils.openBatteryOptimizationSettingsDirect(context)
                            },
                            onOpenWriteSettings = {
                                PermissionUtils.openWriteSettingsDirect(context)
                            },
                            onOpenDndPolicySettings = {
                                PermissionUtils.openDndPolicySettingsDirect(context)
                            },
                            onOpenFullPermissionSetup = {
                                showPermissionsPanelExpanded = false
                                viewModel.reopenPermissionSetupGate()
                            }
                        )
                    }

                    // Real-Time Live Google Search Status Pill (visible only while actively searching web)
                    AnimatedVisibility(
                        visible = liveState.liveGoogleSearchStatus.isNotBlank(),
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        LiveGoogleSearchStatusBanner(statusText = liveState.liveGoogleSearchStatus)
                    }

                    // 1e. Strict Hardware Lock Banner when Mini boost 4 is disconnected
                    AnimatedVisibility(
                        visible = !bandState.isAppUnlockedForBand
                    ) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                                .testTag("hardware_lock_banner_card"),
                            shape = RoundedCornerShape(14.dp),
                            color = TapMindErrorRose.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, TapMindErrorRose.copy(alpha = 0.5f))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = "Hardware Locked",
                                    tint = TapMindErrorRose
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Hardware Lock • ${com.example.band.TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = TapMindErrorRose,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "Connect ${com.example.band.TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${com.example.band.TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) — band speaker only",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Button(
                                    onClick = {
                                        activeTab = TapMindNavTab.BAND_HUB
                                        viewModel.refreshBandState()
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = TapMindCyan,
                                        contentColor = Color(0xFF080D1A)
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("unlock_band_hub_cta")
                                ) {
                                    Text(
                                        text = "Connect Band",
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    // 3. Strictly Isolated Chat Area (Task Agent History vs Normal AI History)
                    // In Task Mode, all top control cards scroll cleanly inside the LazyColumn so chat always gets maximum space!
                    val showLivePartialCard = liveState.normalLivePartialTranscript.isNotBlank() &&
                        (isNormalTab || liveState.isListeningVoice)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        if (isNormalTab && displayedMessages.isEmpty() && !showLivePartialCard) {
                            EmptyChatWelcomeState(
                                onQuickPromptClick = { quickCommand ->
                                    viewModel.sendUnifiedCommand(
                                        customCommand = quickCommand,
                                        preferNormalMode = true
                                    )
                                }
                            )
                        } else {
                            LazyColumn(
                                state = activeListState,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag(if (isNormalTab) "normal_chat_messages_list" else "chat_messages_list"),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                if (!isNormalTab) {
                                    item(key = "task_quick_control_dock") {
                                        TapMindQuickControlDock(
                                            isNormalTab = false,
                                            liveState = liveState,
                                            isLockedByBand = !bandState.isAppUnlockedForBand,
                                            missingPermissionsCount = permissionStatus.missingRequiredPermissionsCount,
                                            isPermissionsExpanded = showPermissionsPanelExpanded,
                                            onTogglePermissionsExpanded = { showPermissionsPanelExpanded = !showPermissionsPanelExpanded },
                                            onToggleLiveSession = {
                                                if (liveState.isTaskLiveWsConnected) {
                                                    viewModel.disconnectTaskLiveVoiceSession()
                                                } else if (!permissionStatus.isMicrophoneEnabled) {
                                                    pendingConnectLiveModeAfterMicGrant = TapMindNavTab.TASK_AGENT
                                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                                } else {
                                                    viewModel.connectTaskLiveVoiceSession(startVoiceLoop = true)
                                                }
                                            },
                                            onToggleHeyRemind = {
                                                if (!permissionStatus.isMicrophoneEnabled) {
                                                    pendingEnableWakeWordAfterMicGrant = true
                                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                                } else {
                                                    viewModel.toggleHeyMindWakeWord()
                                                }
                                            },
                                            onToggleDemoMax = {
                                                viewModel.setDemoMaxStreamingEnabled(!liveState.isDemoMaxStreamingEnabled)
                                            },
                                            isMusicPlaying = musicState.isPlaying,
                                            onOpenMusicPlayer = {
                                                if (musicState.searchResults.isEmpty() && !musicState.isSearching) {
                                                    viewModel.searchMusic("")
                                                }
                                                showMusicLibrarySheet = true
                                            }
                                        )
                                    }

                                }

                                val prompt = liveState.pendingUpfrontInputs
                                if (prompt != null) {
                                    item(key = "pending_upfront_inputs") {
                                        UpfrontTaskInputsBanner(
                                            promptTitleHindi = prompt.promptTitleHindi,
                                            fields = prompt.fields,
                                            onAttachDocumentUri = { key, labelHindi, uri ->
                                                val saved = viewModel.saveDocumentToVault(key, labelHindi, uri)
                                                saved?.let { "SAVED_DOCUMENT: ${it.displayName} (${it.mimeType}) | file=${it.localFilePath}" }
                                            },
                                            onSubmitFields = { filledMap ->
                                                viewModel.submitUpfrontInputs(filledMap)
                                            }
                                        )
                                    }
                                }

                                if (displayedMessages.isEmpty() && !showLivePartialCard) {
                                    item(key = "task_empty_welcome_state") {
                                        EmptyChatWelcomeState(
                                            onQuickPromptClick = { quickCommand ->
                                                viewModel.sendUnifiedCommand(
                                                    customCommand = quickCommand,
                                                    preferNormalMode = false
                                                )
                                            }
                                        )
                                    }
                                }

                                items(displayedMessages, key = { it.id }) { msg ->
                                    ChatMessageItem(
                                        message = msg,
                                        maleVoiceState = maleVoiceState,
                                        onToggleSpeakMaleVoice = { id, text ->
                                            viewModel.toggleSpeakMessageWithGeminiMaleVoice(id, text)
                                        },
                                        onRunSuggestedTask = { nextTask ->
                                            viewModel.sendUnifiedCommand(
                                                customCommand = nextTask,
                                                preferNormalMode = isNormalTab
                                            )
                                        }
                                    )
                                }
                                if (showLivePartialCard) {
                                    val isOfflineSpeechLive = liveState.isListeningVoice && !liveState.isNormalAiResponding
                                    item(key = "live_streaming_preview") {
                                        Surface(
                                            shape = RoundedCornerShape(16.dp),
                                            color = (if (isOfflineSpeechLive) TapMindSuccessGreen else TapMindCyan).copy(alpha = 0.12f),
                                            border = BorderStroke(1.dp, (if (isOfflineSpeechLive) TapMindSuccessGreen else TapMindCyan).copy(alpha = 0.5f)),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("live_offline_partial_preview_card")
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Text(
                                                    text = if (isOfflineSpeechLive) {
                                                        "🎙️ Listening (Phone Mic) — 2nd Click = Send"
                                                    } else {
                                                        "⚡ ${com.example.ai.AiProviderConfigStore.detectProviderLabel(providerConfig)} (${liveState.normalLiveWsModel.ifBlank { providerConfig.selectedModel }})"
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (isOfflineSpeechLive) TapMindSuccessGreen else TapMindCyan,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                Text(
                                                    text = liveState.normalLivePartialTranscript,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                            }
                                        }
                                    }
                                }

                                if (hasPlanCardAtBottom) {
                                    item(key = "task_plan_checklist_card") {
                                        TaskPlanChecklistCard(
                                            overview = liveState.taskPlanOverview,
                                            items = liveState.taskPlanItems,
                                            queuedBatchesCount = liveState.queuedPlanBatchesCount,
                                            isPlanThinking = isPlanThinkingNow,
                                            isExecuting = liveState.status == AgentRunStatus.RUNNING ||
                                                liveState.status == AgentRunStatus.PLANNING,
                                            statusDetail = liveState.liveStatusLine,
                                            showStartExecuteButton = false,
                                            onStartExecuteClick = { viewModel.startPlannedExecution() }
                                        )
                                    }
                                }
                            }

                            // Modern AI-Style Floating Scroll-to-Bottom Down-Arrow Button (Glitch-Proof on Rapid Taps!)
                            val showScrollToBottom by remember(displayedMessages.size, activeListState) {
                                derivedStateOf {
                                    displayedMessages.isNotEmpty() && activeListState.canScrollForward
                                }
                            }
                            androidx.compose.animation.AnimatedVisibility(
                                visible = showScrollToBottom,
                                enter = fadeIn() + scaleIn(initialScale = 0.85f),
                                exit = fadeOut() + scaleOut(targetScale = 0.85f),
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 16.dp, bottom = 14.dp)
                            ) {
                                SmallFloatingActionButton(
                                    onClick = {
                                        val now = System.currentTimeMillis()
                                        val isRapidRepeatTap = (now - lastScrollBtnClickMs) < 450L
                                        lastScrollBtnClickMs = now
                                        scrollToBottomJob?.cancel()
                                        scrollToBottomJob = coroutineScope.launch {
                                            try {
                                                val total = activeListState.layoutInfo.totalItemsCount
                                                    .takeIf { it > 0 } ?: displayedMessages.size
                                                val targetIdx = (total - 1).coerceAtLeast(0)
                                                if (isRapidRepeatTap) {
                                                    // Instant non-canceling snap prevents blank viewport on rapid taps
                                                    activeListState.scrollToItem(index = targetIdx, scrollOffset = 0)
                                                } else {
                                                    activeListState.animateScrollToItem(index = targetIdx, scrollOffset = 0)
                                                }
                                            } catch (_: CancellationException) {
                                                // Safe cancellation when user taps again or switches tab
                                            }
                                        }
                                    },
                                    shape = CircleShape,
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                    contentColor = TapMindCyan,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .border(1.2.dp, TapMindCyan.copy(alpha = 0.65f), CircleShape)
                                        .testTag("scroll_to_bottom_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowDown,
                                        contentDescription = "Scroll to latest message",
                                        modifier = Modifier.size(26.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showStopTaskConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showStopTaskConfirmDialog = false },
            title = {
                Text(
                    text = "टास्क बंद करें?",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "क्या आप श्योर हैं कि आप चल रहा टास्क पूरी तरह बंद करना चाहते हैं? बंद करने के बाद नया मैसेज भेजने पर AI पिछले 10 मैसेज की मेमोरी के साथ नए सिरे से शुरू करेगा।",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showStopTaskConfirmDialog = false
                        viewModel.stopActiveAiAndDisconnect(isNormalTab = false)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = TapMindErrorRose),
                    modifier = Modifier.testTag("confirm_stop_task_button")
                ) {
                    Text("हाँ, बंद करें", color = Color.White, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showStopTaskConfirmDialog = false },
                    modifier = Modifier.testTag("cancel_stop_task_button")
                ) {
                    Text("नहीं, चलने दें")
                }
            }
        )
    }

    if (showProviderSheet) {
        AiProviderSettingsSheet(
            currentConfig = providerConfig,
            fetchedModelsByProvider = fetchedModelsByProvider,
            isFetchingModels = isFetchingModels,
            statusMessage = providerStatusMessage,
            isFloatingTtsModeEnabled = liveState.isFloatingTtsModeEnabled,
            onToggleFloatingTtsMode = { enabled -> viewModel.setFloatingTtsModeEnabled(enabled) },
            isDemoMaxStreamingEnabled = liveState.isDemoMaxStreamingEnabled,
            onToggleDemoMaxStreaming = { enabled -> viewModel.setDemoMaxStreamingEnabled(enabled) },
            isScreenHighlighterEnabled = liveState.isScreenHighlighterEnabled,
            onToggleScreenHighlighter = { enabled -> viewModel.setScreenHighlighterEnabled(enabled) },
            onFetchModels = { draft, targetMode -> viewModel.fetchModelsForDraft(draft, targetMode) },
            onSaveAndRunDirect = { updated -> viewModel.saveProviderConfigAndRunDirect(updated) },
            onReloadPreloadedKey = { viewModel.reloadPreloadedGroqKey() },
            onReloadPreloadedGeminiKey = { viewModel.reloadPreloadedGeminiKey() },
            onReloadPreloadedPlanGeminiKey = { viewModel.reloadPreloadedPlanGeminiKey() },
            onReloadPreloadedGeminiNormalKey = { viewModel.reloadPreloadedGeminiNormalKey() },
            planCustomFetchedModels = planCustomFetchedModels,
            onFetchPlanCustomModels = { draft -> viewModel.fetchPlanCustomBaseUrlModels(draft) },
            customMusicBaseUrl = musicState.customMusicBaseUrl,
            onUpdateCustomMusicBaseUrl = { viewModel.setCustomMusicBaseUrl(it) },
            onDismiss = { showProviderSheet = false }
        )
    }

    if (showMusicLibrarySheet) {
        MusicLibraryModalSheet(
            musicState = musicState,
            onDismiss = { showMusicLibrarySheet = false },
            onSearchOnline = { query -> viewModel.searchMusic(query) },
            onPlayTrack = { track, queue -> viewModel.playMusicTrack(track, queue) },
            onDownloadTrack = { track -> viewModel.downloadMusicTrack(track) },
            onDeleteOfflineTrack = { id -> viewModel.deleteOfflineMusicTrack(id) },
            onSeekTo = { posMs -> viewModel.musicSeekTo(posMs) },
            onTogglePlayPause = { viewModel.toggleMusicPlayPause() },
            onNext = { viewModel.musicNext() },
            onPrevious = { viewModel.musicPrevious() },
            onStop = { viewModel.musicStop() },
            onToggleShuffle = { viewModel.toggleMusicShuffle() },
            onCycleRepeat = { viewModel.cycleMusicRepeat() },
            onImportAudioClick = {
                runCatching {
                    musicAudioPickerLauncher.launch(arrayOf("audio/*"))
                }
            }
        )
    }

    if (showVirtualBrowserSheet && virtualBrowserState.isActive) {
        VirtualBrowserWatcherSheet(
            browserState = virtualBrowserState,
            onAttachWebView = { container -> viewModel.attachVirtualBrowserView(container) },
            onDetachWebView = { container -> viewModel.detachVirtualBrowserView(container) },
            onGoBack = { viewModel.virtualBrowserBack() },
            onReload = { viewModel.virtualBrowserReload() },
            onCloseBrowser = { viewModel.closeVirtualBrowser() },
            onDismiss = { showVirtualBrowserSheet = false }
        )
    }

    if (showChatSessionsSheet) {
        ChatSessionsHistorySheet(
            sheetTitle = if (isNormalTab) "Normal AI History" else "Task Mode History",
            sheetSubtitle = if (isNormalTab) {
                "Normal Live AI ki alag history (Task Mode se 100% separate)"
            } else {
                "Mobile Automation Tasks ki alag history (Normal AI se 100% separate)"
            },
            sessions = displayedSessions,
            activeSessionId = displayedSessionId,
            onStartNewChat = {
                viewModel.startNewChatForMode(isNormal = isNormalTab)
                showChatSessionsSheet = false
            },
            onSelectSession = { sessionId ->
                viewModel.switchToChatSession(sessionId)
                showChatSessionsSheet = false
            },
            onDeleteSession = { sessionId ->
                viewModel.deleteChatSession(sessionId)
            },
            onDismiss = { showChatSessionsSheet = false }
        )
    }
}

@Composable
private fun TapMindTopHeader(
    liveState: AgentLiveState,
    permissionStatus: PermissionStatusReport,
    sessionsCount: Int,
    onNewChat: () -> Unit,
    onOpenChatSessions: () -> Unit,
    onOpenProviderSettings: () -> Unit,
    onToggleMute: () -> Unit,
    onMinimizeToFloatingOrb: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.img_tapmind_bot_avatar_1796527085242),
                    contentDescription = "TapMind Agent Avatar",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .border(1.5.dp, TapMindCyan, CircleShape)
                )

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        val dotColor = when {
                            !permissionStatus.allGranted -> TapMindWarningAmber
                            liveState.isListeningVoice || liveState.isSpeaking ||
                                liveState.status == AgentRunStatus.RUNNING ||
                                liveState.status == AgentRunStatus.PLANNING -> TapMindCyan
                            liveState.status == AgentRunStatus.PAUSED -> TapMindWarningAmber
                            else -> TapMindSuccessGreen
                        }
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                    }

                    Text(
                        text = buildString {
                            append(
                                when {
                                    liveState.isListeningVoice -> "🎙️ सुन रहा हूँ"
                                    liveState.isSpeaking -> "🔊 बोल रहा है"
                                    liveState.isActiveOrPaused -> "Active Task"
                                    else -> "Ready"
                                }
                            )
                            val modelTag = liveState.activeModel.ifBlank {
                                com.example.ai.AiProviderConfigStore.current().shortBadgeLabel()
                            }
                            append(" • $modelTag")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable(onClick = onOpenProviderSettings)
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                IconButton(
                    onClick = onNewChat,
                    modifier = Modifier.testTag("new_chat_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.AddComment,
                        contentDescription = "New Chat",
                        tint = TapMindCyan
                    )
                }

                IconButton(
                    onClick = onOpenChatSessions,
                    modifier = Modifier.testTag("open_chat_sessions_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Forum,
                        contentDescription = "Saved Chats ($sessionsCount)",
                        tint = TapMindCyan
                    )
                }

                IconButton(
                    onClick = onOpenProviderSettings,
                    modifier = Modifier.testTag("ai_provider_settings_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = stringResource(R.string.ai_provider_settings_desc),
                        tint = TapMindCyan
                    )
                }

                IconButton(
                    onClick = onToggleMute,
                    modifier = Modifier.testTag("toggle_voice_mute_button")
                ) {
                    Icon(
                        imageVector = if (liveState.isVoiceMuted) {
                            Icons.AutoMirrored.Filled.VolumeOff
                        } else {
                            Icons.AutoMirrored.Filled.VolumeUp
                        },
                        contentDescription = if (liveState.isVoiceMuted) "Unmute Voice" else "Mute Voice",
                        tint = if (liveState.isVoiceMuted) TapMindWarningAmber else TapMindCyan
                    )
                }

                IconButton(
                    onClick = onMinimizeToFloatingOrb,
                    modifier = Modifier.testTag("minimize_floating_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.PictureInPictureAlt,
                        contentDescription = stringResource(R.string.minimize_floating_desc),
                        tint = TapMindCyan
                    )
                }
            }
        }
    }
}

@Composable
private fun TapMindQuickControlDock(
    isNormalTab: Boolean,
    liveState: AgentLiveState,
    isLockedByBand: Boolean,
    missingPermissionsCount: Int,
    isPermissionsExpanded: Boolean,
    onTogglePermissionsExpanded: () -> Unit,
    onToggleLiveSession: () -> Unit,
    onToggleHeyRemind: () -> Unit,
    onToggleDemoMax: () -> Unit = {},
    isMusicPlaying: Boolean = false,
    onOpenMusicPlayer: () -> Unit = {}
) {
    val isLiveConnected = if (isNormalTab) liveState.isNormalLiveWsConnected else liveState.isTaskLiveWsConnected
    val isLiveConnecting = if (isNormalTab) liveState.isNormalLiveWsConnecting else liveState.isTaskLiveWsConnecting
    val liveModel = if (isNormalTab) liveState.normalLiveWsModel else liveState.taskLiveWsModel

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 1. Compact Primary Live Voice / Tunnel Pill Button
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(enabled = !isLockedByBand && !isLiveConnecting, onClick = onToggleLiveSession)
                    .testTag(if (isNormalTab) "normal_live_voice_button" else "task_live_ws_button"),
                color = when {
                    isLiveConnected -> TapMindErrorRose.copy(alpha = 0.18f)
                    isLiveConnecting -> TapMindIndigo.copy(alpha = 0.2f)
                    else -> TapMindCyan.copy(alpha = 0.16f)
                },
                border = BorderStroke(
                    1.dp,
                    when {
                        isLiveConnected -> TapMindErrorRose.copy(alpha = 0.7f)
                        isLiveConnecting -> TapMindIndigo
                        else -> TapMindCyan.copy(alpha = 0.7f)
                    }
                ),
                shape = RoundedCornerShape(14.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isLiveConnecting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = TapMindCyan
                        )
                    } else {
                        Icon(
                            imageVector = if (isLiveConnected) Icons.Default.Stop else Icons.Default.Mic,
                            contentDescription = "Live Voice Session",
                            tint = if (isLiveConnected) TapMindErrorRose else TapMindCyan,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                    Text(
                        text = when {
                            isLiveConnecting -> "Connecting..."
                            isLiveConnected && isNormalTab -> "Live Voice ON • Stop"
                            isLiveConnected -> "Task Live ON • Stop"
                            isNormalTab -> "Live Voice"
                            else -> "Task Live ⚡"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (isLiveConnected) TapMindErrorRose else TapMindCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // 2. Compact "Hey Mind" Background Wake Word Pill
            val wakeOn = liveState.isHeyMindWakeWordEnabled
            Surface(
                modifier = Modifier
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(onClick = onToggleHeyRemind)
                    .testTag("hey_mind_wake_word_strip"),
                color = if (wakeOn) TapMindSuccessGreen.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(
                    1.dp,
                    if (wakeOn) TapMindSuccessGreen.copy(alpha = 0.65f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                ),
                shape = RoundedCornerShape(14.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.RecordVoiceOver,
                        contentDescription = "Hey Mind Wake Word",
                        tint = if (wakeOn) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                    val wakeActivelyListening = wakeOn && liveState.isWakeWordListening
                    Text(
                        text = when {
                            wakeActivelyListening -> "Mind ●"
                            wakeOn -> "Mind ON"
                            else -> "Hey Mind"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (wakeOn) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }

            // 3. 1-Tap Demo Max Live Vision Streaming Pill in Task Mode OR Music Pill in Normal Mode
            if (!isNormalTab) {
                val demoMaxOn = liveState.isDemoMaxStreamingEnabled
                Surface(
                    modifier = Modifier
                        .height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(onClick = onToggleDemoMax)
                        .testTag("demo_max_quick_toggle"),
                    color = if (demoMaxOn) TapMindWarningAmber.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(
                        1.dp,
                        if (demoMaxOn) TapMindWarningAmber.copy(alpha = 0.8f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                    ),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Bolt,
                            contentDescription = stringResource(R.string.demo_max_streaming_title),
                            tint = if (demoMaxOn) TapMindWarningAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        val countSuffix = if (demoMaxOn && liveState.demoMaxLiveFramesSentCount > 0) {
                            " • ${liveState.demoMaxLiveFramesSentCount}f"
                        } else ""
                        Text(
                            text = (if (demoMaxOn) stringResource(R.string.demo_max_quick_badge_on)
                            else stringResource(R.string.demo_max_quick_badge_off)) + countSuffix,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (demoMaxOn) TapMindWarningAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                }
            } else {
                Surface(
                    modifier = Modifier
                        .height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(onClick = onOpenMusicPlayer)
                        .testTag("open_music_player_pill"),
                    color = if (isMusicPlaying) TapMindCyan.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(
                        1.dp,
                        if (isMusicPlaying) TapMindCyan.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                    ),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.LibraryMusic,
                            contentDescription = stringResource(R.string.open_music_player_desc),
                            tint = TapMindCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Music",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = TapMindCyan,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        // Ultra-slim status line showing per-mode AI engine state (+ 1-tap Music trigger in Task Mode)
        if (!isNormalTab) {
            val activeModelName = com.example.ai.AiProviderConfig.shortModelDisplayName(
                liveModel.ifBlank { com.example.ai.AiProviderConfig.GEMINI_TASK_LIVE_MODEL }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "⚡ Task Mode • Gemini 4 Live ($activeModelName • Auto-Plan & Execute)",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isLiveConnected) TapMindSuccessGreen else TapMindCyan,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp)
                )
                Surface(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onOpenMusicPlayer)
                        .testTag("task_open_music_player_chip"),
                    color = if (isMusicPlaying) TapMindCyan.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.LibraryMusic,
                            contentDescription = stringResource(R.string.open_music_player_desc),
                            tint = TapMindCyan,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "Music",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = TapMindCyan
                        )
                    }
                }
            }
        } else if (isLiveConnected) {
            val resolvedNow = com.example.ai.AiProviderConfigStore.resolveEndpoint()
            val activeModelName = com.example.ai.AiProviderConfig.shortModelDisplayName(
                liveModel.ifBlank { resolvedNow.selectedModel }
            )
            Text(
                text = "⚡ Normal AI Ready (${resolvedNow.providerLabel} • $activeModelName)",
                style = MaterialTheme.typography.labelSmall,
                color = TapMindSuccessGreen,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }

        if (missingPermissionsCount > 0) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onTogglePermissionsExpanded)
                    .testTag("toggle_permissions_setup_chip"),
                color = TapMindWarningAmber.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, TapMindWarningAmber.copy(alpha = 0.45f)),
                shape = RoundedCornerShape(10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "⚙️ $missingPermissionsCount setup permission${if (missingPermissionsCount > 1) "s" else ""} recommended (Top HUD / Mic / Touch)",
                        style = MaterialTheme.typography.labelSmall,
                        color = TapMindWarningAmber,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = if (isPermissionsExpanded) "Hide ▲" else "Setup ▼",
                        style = MaterialTheme.typography.labelSmall,
                        color = TapMindCyan,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun TaskSubModeSwitcherBar(
    currentSubMode: TaskSubMode,
    hasPlannedTasks: Boolean,
    isExecuting: Boolean,
    onSelectSubMode: (TaskSubMode) -> Unit,
    onStartPlannedExecution: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val isPlanSelected = currentSubMode == TaskSubMode.PLAN_MODE
        Surface(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable { onSelectSubMode(TaskSubMode.PLAN_MODE) }
                .testTag("task_submode_plan"),
            shape = RoundedCornerShape(12.dp),
            color = if (isPlanSelected) TapMindCyan.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(
                1.dp,
                if (isPlanSelected) TapMindCyan else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = stringResource(R.string.task_submode_plan_label),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (isPlanSelected) FontWeight.Bold else FontWeight.Medium,
                    color = if (isPlanSelected) TapMindCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        val isExecuteSelected = currentSubMode == TaskSubMode.EXECUTE_MODE
        Surface(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable { onSelectSubMode(TaskSubMode.EXECUTE_MODE) }
                .testTag("task_submode_execute"),
            shape = RoundedCornerShape(12.dp),
            color = if (isExecuteSelected) TapMindSuccessGreen.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(
                1.dp,
                if (isExecuteSelected) TapMindSuccessGreen else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = stringResource(R.string.task_submode_execute_label),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (isExecuteSelected) FontWeight.Bold else FontWeight.Medium,
                    color = if (isExecuteSelected) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (hasPlannedTasks && isPlanSelected && !isExecuting) {
            Button(
                onClick = onStartPlannedExecution,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("task_start_execute_button"),
                colors = ButtonDefaults.buttonColors(
                    containerColor = TapMindSuccessGreen,
                    contentColor = Color(0xFF080D1A)
                ),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(
                    text = stringResource(R.string.task_start_execute_cta),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun TaskPlanChecklistCard(
    overview: String,
    items: List<TaskPlanHeadingItem>,
    queuedBatchesCount: Int,
    isPlanThinking: Boolean = false,
    isExecuting: Boolean = false,
    statusDetail: String = "",
    showStartExecuteButton: Boolean = false,
    onStartExecuteClick: () -> Unit = {}
) {
    val completedCount = items.count { it.status == TaskPlanStatus.COMPLETED }
    val hasRunningItem = items.any { it.status == TaskPlanStatus.RUNNING }
    val allCompleted = items.isNotEmpty() && completedCount == items.size
    val showHeaderSpinner = isPlanThinking || hasRunningItem || (isExecuting && items.isNotEmpty() && !allCompleted)
    val accentColor = when {
        allCompleted && !showHeaderSpinner -> TapMindSuccessGreen
        else -> TapMindCyan
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .testTag("task_plan_checklist_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.82f)
        ),
        border = BorderStroke(1.dp, accentColor.copy(alpha = if (showHeaderSpinner) 0.7f else 0.42f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    when {
                        showHeaderSpinner -> {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .size(16.dp)
                                    .testTag("task_plan_header_spinner"),
                                strokeWidth = 2.2.dp,
                                color = accentColor,
                                trackColor = accentColor.copy(alpha = 0.22f)
                            )
                        }
                        allCompleted -> {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = stringResource(R.string.task_step_completed_desc),
                                tint = TapMindSuccessGreen,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        else -> {
                            Icon(
                                imageVector = Icons.Default.TouchApp,
                                contentDescription = stringResource(R.string.task_plan_overview_header),
                                tint = accentColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Text(
                        text = when {
                            items.isEmpty() && isPlanThinking -> stringResource(R.string.task_plan_creating_title)
                            else -> overview.ifBlank { stringResource(R.string.task_plan_overview_header) }
                        },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (items.isEmpty() && isPlanThinking) {
                        Text(
                            text = statusDetail.ifBlank { stringResource(R.string.task_plan_creating_subtitle) },
                            style = MaterialTheme.typography.labelSmall,
                            color = TapMindCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    } else if (showHeaderSpinner && statusDetail.isNotBlank()) {
                        Text(
                            text = "${stringResource(R.string.task_plan_verifying_label)} • $statusDetail",
                            style = MaterialTheme.typography.labelSmall,
                            color = TapMindCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (items.isNotEmpty()) {
                        Surface(
                            color = accentColor.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.task_plan_progress_fmt, completedCount, items.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = accentColor,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                    if (queuedBatchesCount > 0) {
                        Surface(
                            color = TapMindWarningAmber.copy(alpha = 0.2f),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.task_queued_batches_fmt, queuedBatchesCount),
                                style = MaterialTheme.typography.labelSmall,
                                color = TapMindWarningAmber,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }

            if (items.isNotEmpty()) {
                val progressFraction = (completedCount.toFloat() / items.size.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { progressFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = accentColor,
                    trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                )
            } else if (isPlanThinking) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = TapMindCyan,
                    trackColor = TapMindCyan.copy(alpha = 0.18f)
                )
            }

            items.forEachIndexed { idx, item ->
                val isItemSpinning = item.status == TaskPlanStatus.RUNNING ||
                    (isExecuting && !hasRunningItem && item.status == TaskPlanStatus.PENDING &&
                        idx == items.indexOfFirst { it.status == TaskPlanStatus.PENDING })
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isItemSpinning) TapMindCyan.copy(alpha = 0.09f) else Color.Transparent
                        )
                        .padding(
                            horizontal = if (isItemSpinning) 8.dp else 2.dp,
                            vertical = if (isItemSpinning) 6.dp else 2.dp
                        ),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        when {
                            isItemSpinning -> {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = TapMindCyan,
                                    trackColor = TapMindCyan.copy(alpha = 0.22f)
                                )
                            }
                            item.status == TaskPlanStatus.COMPLETED -> {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = stringResource(R.string.task_step_completed_desc),
                                    tint = TapMindSuccessGreen,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            item.status == TaskPlanStatus.FAILED -> {
                                Icon(
                                    imageVector = Icons.Default.ErrorOutline,
                                    contentDescription = stringResource(R.string.task_step_failed_desc),
                                    tint = TapMindErrorRose,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            else -> {
                                Box(
                                    modifier = Modifier
                                        .size(15.dp)
                                        .padding(2.dp)
                                        .border(1.5.dp, MaterialTheme.colorScheme.onSurfaceVariant, CircleShape)
                                )
                            }
                        }
                        Text(
                            text = "${item.id}. ${item.heading}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (isItemSpinning) FontWeight.Bold else FontWeight.SemiBold,
                            color = when {
                                isItemSpinning -> TapMindCyan
                                item.status == TaskPlanStatus.COMPLETED -> TapMindSuccessGreen
                                item.status == TaskPlanStatus.FAILED -> TapMindErrorRose
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    if (item.subTasks.isNotEmpty()) {
                        val activeSubIdx = if (isItemSpinning) {
                            item.subTasks.indexOfFirst { !it.isCompleted }
                        } else {
                            -1
                        }
                        Column(
                            modifier = Modifier.padding(start = 26.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            item.subTasks.forEachIndexed { sIdx, sub ->
                                val isSubVerifying = isItemSpinning && sIdx == activeSubIdx
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    when {
                                        sub.isCompleted -> {
                                            Icon(
                                                imageVector = Icons.Default.Check,
                                                contentDescription = stringResource(R.string.subtask_completed_desc),
                                                tint = TapMindSuccessGreen,
                                                modifier = Modifier.size(13.dp)
                                            )
                                        }
                                        isSubVerifying -> {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(11.dp),
                                                strokeWidth = 1.6.dp,
                                                color = TapMindCyan,
                                                trackColor = TapMindCyan.copy(alpha = 0.2f)
                                            )
                                        }
                                        else -> {
                                            Box(
                                                modifier = Modifier
                                                    .size(5.dp)
                                                    .clip(CircleShape)
                                                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
                                            )
                                        }
                                    }
                                    Text(
                                        text = sub.title,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (isSubVerifying) FontWeight.SemiBold else FontWeight.Normal,
                                        color = when {
                                            sub.isCompleted -> TapMindSuccessGreen
                                            isSubVerifying -> TapMindCyan
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (showStartExecuteButton) {
                Button(
                    onClick = onStartExecuteClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("task_plan_card_start_execute_button"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TapMindSuccessGreen,
                        contentColor = Color(0xFF080D1A)
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.task_start_execute_cta),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatSessionsHistorySheet(
    sheetTitle: String,
    sheetSubtitle: String,
    sessions: List<ChatSessionEntity>,
    activeSessionId: Long,
    onStartNewChat: () -> Unit,
    onSelectSession: (Long) -> Unit,
    onDeleteSession: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = sheetTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = sheetSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Button(
                    onClick = onStartNewChat,
                    modifier = Modifier.testTag("sheet_new_chat_button"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TapMindCyan,
                        contentColor = Color(0xFF080D1A)
                    ),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.AddComment,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "+ New Chat",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(sessions, key = { it.id }) { session ->
                    val isCurrent = session.id == activeSessionId
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onSelectSession(session.id) }
                            .testTag("chat_session_item_${session.id}"),
                        color = if (isCurrent) {
                            TapMindCyan.copy(alpha = 0.14f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                        },
                        border = BorderStroke(
                            1.dp,
                            if (isCurrent) TapMindCyan else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = session.title.ifBlank { "Chat #${session.id}" },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (isCurrent) {
                                        Surface(
                                            color = TapMindCyan,
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text(
                                                text = "ACTIVE",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color(0xFF080D1A),
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    } else if (session.isTaskCompleted) {
                                        Surface(
                                            color = TapMindSuccessGreen.copy(alpha = 0.2f),
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text(
                                                text = "DONE ✓",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = TapMindSuccessGreen,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = formatTimestamp(session.updatedAt),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            IconButton(
                                onClick = { onDeleteSession(session.id) },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = "Delete chat session",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

@Composable
private fun PermissionRedirectBanner(
    permissionStatus: PermissionStatusReport,
    onEnableAccessibility: () -> Unit,
    onEnableOverlay: () -> Unit,
    onEnableNotifications: () -> Unit,
    onEnableMicrophone: () -> Unit,
    onEnableDefaultAssistant: () -> Unit,
    onOpenBatteryOptimization: () -> Unit,
    onOpenWriteSettings: () -> Unit = {},
    onOpenDndPolicySettings: () -> Unit = {},
    onOpenFullPermissionSetup: () -> Unit = {}
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("permission_redirect_banner"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        border = BorderStroke(1.dp, TapMindWarningAmber.copy(alpha = 0.6f)),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Permissions status",
                    tint = TapMindWarningAmber,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.permission_banner_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            if (!permissionStatus.isOverlayEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Top HUD Bar Overlay (\"Hey Mind\")",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Pops up Top HUD + Mic over any screen even when app is closed",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(
                        onClick = onEnableOverlay,
                        modifier = Modifier.testTag("enable_overlay_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TapMindCyan,
                            contentColor = Color(0xFF080D1A)
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Allow HUD", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            if (!permissionStatus.isAccessibilityEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.TouchApp,
                            contentDescription = "Accessibility Touch Control",
                            tint = TapMindCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "Touch & Top Popup Control (Accessibility)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Required for exact clicks, scrolling & Top On-Screen Popup",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Button(
                        onClick = onEnableAccessibility,
                        modifier = Modifier.testTag("enable_accessibility_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TapMindCyan,
                            contentColor = Color(0xFF080D1A)
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Open Settings",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            if (!permissionStatus.isDefaultAssistantEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = "Default Digital Assistant",
                            tint = TapMindCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "Default Assistant (Wake from Home Button)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Set TapMind in place of Google/Gemini to wake Top Popup anytime",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onEnableDefaultAssistant,
                        modifier = Modifier.testTag("enable_assistant_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Set Assistant",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            if (!permissionStatus.isMicrophoneEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.RecordVoiceOver,
                            contentDescription = "Voice Microphone Control",
                            tint = TapMindSuccessGreen,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "2-Way Voice Conversation (Mic)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "AI asks in Hindi & auto-listens to your spoken reply",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onEnableMicrophone,
                        modifier = Modifier.testTag("enable_microphone_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Allow Mic",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            if (!permissionStatus.isNotificationEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.NotificationsActive,
                            contentDescription = "Notification Control",
                            tint = TapMindIndigo,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "Live Notification Bot Bar",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "See AI status, Pause/Stop & Reply from notification",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onEnableNotifications,
                        modifier = Modifier.testTag("enable_notification_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Allow",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            if (!permissionStatus.isBatteryOptimizationIgnored) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Unrestricted Background Battery",
                            tint = TapMindCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "Closed-App Wake (Unrestricted Battery)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Keep \"Hey Mind\" listening only when you explicitly turn it ON",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onOpenBatteryOptimization,
                        modifier = Modifier.testTag("enable_battery_unrestricted_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Fix",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            if (!permissionStatus.allDirectApiPermissionsGranted) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.direct_system_controls_banner_title),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    if (!permissionStatus.isWriteSettingsEnabled) {
                        OutlinedButton(
                            onClick = onOpenWriteSettings,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("enable_write_settings_button"),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.allow_write_settings_action),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                    if (!permissionStatus.isDndPolicyEnabled) {
                        OutlinedButton(
                            onClick = onOpenDndPolicySettings,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("enable_dnd_policy_button"),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.allow_dnd_policy_action),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }
            }

            if (!permissionStatus.allRequiredPermissionsGranted) {
                OutlinedButton(
                    onClick = onOpenFullPermissionSetup,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("reopen_permission_gate_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = "Open A-to-Z Permission Setup Checklist",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun UpfrontTaskInputsBanner(
    promptTitleHindi: String,
    fields: List<UpfrontInputFieldSpec>,
    onAttachDocumentUri: (key: String, labelHindi: String, uri: Uri) -> String?,
    onSubmitFields: (Map<String, String>) -> Unit
) {
    val fieldValues = remember(fields) {
        androidx.compose.runtime.mutableStateMapOf<String, String>().apply {
            fields.forEach { put(it.key, it.currentValue) }
        }
    }
    val attachedDocNames = remember(fields) {
        androidx.compose.runtime.mutableStateMapOf<String, String>()
    }
    var activePickerSpec by remember { mutableStateOf<UpfrontInputFieldSpec?>(null) }

    val docPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val spec = activePickerSpec ?: return@rememberLauncherForActivityResult
        if (uri != null) {
            val savedSummary = onAttachDocumentUri(spec.key, spec.labelHindi, uri)
            if (!savedSummary.isNullOrBlank()) {
                fieldValues[spec.key] = savedSummary
                val prettyName = savedSummary.substringAfter("SAVED_DOCUMENT: ").substringBefore(" (").ifBlank { "Saved" }
                attachedDocNames[spec.key] = prettyName
            }
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag("upfront_task_inputs_banner"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        border = BorderStroke(1.5.dp, TapMindCyan),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "📝 $promptTitleHindi",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )

            fields.forEach { spec ->
                if (spec.isDocument) {
                    val isAttached = fieldValues[spec.key]?.isNotBlank() == true
                    val attachedLabel = attachedDocNames[spec.key]
                        ?: fieldValues[spec.key]?.substringAfter("SAVED_DOCUMENT: ")?.substringBefore(" (").orEmpty()
                    OutlinedButton(
                        onClick = {
                            activePickerSpec = spec
                            docPickerLauncher.launch(arrayOf("image/*", "application/pdf", "*/*"))
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("upfront_doc_picker_${spec.key}"),
                        border = BorderStroke(
                            1.2.dp,
                            if (isAttached) TapMindSuccessGreen else TapMindCyan
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = if (isAttached) Icons.Default.CheckCircle else Icons.Default.AttachFile,
                            contentDescription = "Attach ${spec.labelHindi}",
                            tint = if (isAttached) TapMindSuccessGreen else TapMindCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (isAttached) {
                                "✓ ${spec.labelHindi}: ${attachedLabel.ifBlank { "Saved to Vault" }}"
                            } else {
                                "📎 ${spec.labelHindi} चुनें (Permanently Save)"
                            },
                            color = if (isAttached) TapMindSuccessGreen else TapMindCyan,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = fieldValues[spec.key].orEmpty(),
                        onValueChange = { fieldValues[spec.key] = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("upfront_input_${spec.key}"),
                        label = { Text(spec.labelHindi) },
                        placeholder = {
                            if (spec.placeholder.isNotBlank()) {
                                Text(spec.placeholder)
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TapMindCyan,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline
                        )
                    )
                }
            }

            Button(
                onClick = {
                    onSubmitFields(fieldValues.toMap())
                },
                enabled = fields.all { fieldValues[it.key]?.isNotBlank() == true },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("submit_upfront_inputs_button"),
                colors = ButtonDefaults.buttonColors(
                    containerColor = TapMindCyan,
                    contentColor = Color(0xFF080D1A)
                ),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    text = "✓ सेव करें और बिना रुके टास्क शुरू करें",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun EmptyChatWelcomeState(
    @Suppress("UNUSED_PARAMETER") onQuickPromptClick: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_tapmind_bot_avatar_1796527085242),
            contentDescription = "TapMind Autonomous Agent Core",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(76.dp)
                .clip(CircleShape)
                .border(2.dp, TapMindCyan.copy(alpha = 0.7f), CircleShape)
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = "TapMind AI Dost & Tasker",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground
        )

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = "Normal baat karni ho ya phone pe koi task karwana ho — neeche likho ya 🎙️ bol do.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(max = 420.dp)
        )
    }
}

@Composable
private fun ChatMessageItem(
    message: ChatMessageEntity,
    maleVoiceState: MaleVoicePlaybackState,
    onToggleSpeakMaleVoice: (Long, String) -> Unit,
    onRunSuggestedTask: (String) -> Unit
) {
    val context = LocalContext.current
    val isUser = message.sender == "USER"
    val timeText = formatTimestamp(message.timestamp)
    var copiedRecently by remember(message.id) { mutableStateOf(false) }

    LaunchedEffect(copiedRecently) {
        if (copiedRecently) {
            delay(2000L)
            copiedRecently = false
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        if (isUser) {
            Surface(
                modifier = Modifier.widthIn(max = 320.dp),
                shape = RoundedCornerShape(
                    topStart = 18.dp,
                    topEnd = 18.dp,
                    bottomStart = 18.dp,
                    bottomEnd = 4.dp
                ),
                color = TapMindIndigo
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(
                        text = message.text,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.72f),
                        modifier = Modifier.align(Alignment.End)
                    )
                }
            }
        } else {
            val (borderColor, badgeColor) = when (message.sender) {
                "PLAN" -> TapMindCyan to TapMindCyan
                "STEP" -> TapMindIndigo to TapMindIndigo
                "NORMAL_AI" -> TapMindCyan to TapMindCyan
                "ERROR" -> TapMindErrorRose to TapMindErrorRose
                "SUGGESTION" -> TapMindCyan to TapMindSuccessGreen
                else -> TapMindSuccessGreen to TapMindSuccessGreen
            }

            val suggestions = message.suggestedNextTasks
                ?.split("|")
                ?.map { it.trim() }
                ?.filter { it.isNotBlank() }
                .orEmpty()

            Card(
                modifier = Modifier.widthIn(max = 360.dp),
                shape = RoundedCornerShape(
                    topStart = 4.dp,
                    topEnd = 16.dp,
                    bottomStart = 16.dp,
                    bottomEnd = 16.dp
                ),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                border = BorderStroke(1.dp, borderColor.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val icon = when (message.sender) {
                                "ERROR" -> Icons.Default.ErrorOutline
                                "SYSTEM", "SUGGESTION" -> Icons.Default.CheckCircle
                                else -> Icons.Default.TouchApp
                            }
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = badgeColor,
                                modifier = Modifier.size(15.dp)
                            )
                            if (!message.actionBadge.isNullOrBlank()) {
                                Surface(
                                    color = badgeColor.copy(alpha = 0.16f),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = message.actionBadge,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = badgeColor,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }

                        Text(
                            text = timeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    val extractedImages = remember(message.text) {
                        extractImageUrlsFromText(message.text)
                    }
                    val displayText = remember(message.text, extractedImages) {
                        if (extractedImages.any { it.isMarkdownImage || it.isHtmlImageTag }) {
                            stripRenderedMarkdownImages(message.text)
                        } else {
                            message.text
                        }
                    }

                    if (displayText.isNotBlank()) {
                        val highlighted = remember(displayText) {
                            buildHighlightedReplyAnnotatedString(displayText)
                        }
                        Text(
                            text = highlighted,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    if (extractedImages.isNotEmpty()) {
                        ChatMessageImageCards(images = extractedImages)
                    }

                    if (suggestions.isNotEmpty()) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            suggestions.forEachIndexed { idx, suggestion ->
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onRunSuggestedTask(suggestion) }
                                        .testTag("suggested_next_task_$idx"),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.5f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = suggestion,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = TapMindCyan,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.Send,
                                            contentDescription = "Run suggested task",
                                            tint = TapMindCyan,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Action Row below EVERY completed AI reply (Copy Paragraph + Ultra-Fast Gemini Human Male Voice)
                    if (message.text.isNotBlank()) {
                        val isThisMsgActive = maleVoiceState.activeMessageId == message.id
                        val isThisMsgLoading = isThisMsgActive && maleVoiceState.isLoading
                        val isThisMsgPlaying = isThisMsgActive && maleVoiceState.isPlaying

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (copiedRecently) {
                                    TapMindSuccessGreen.copy(alpha = 0.16f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (copiedRecently) TapMindSuccessGreen.copy(alpha = 0.6f)
                                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("TapMind AI", message.text))
                                        copiedRecently = true
                                    }
                                    .testTag("copy_msg_${message.id}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(
                                        imageVector = if (copiedRecently) Icons.Default.Check else Icons.Default.ContentCopy,
                                        contentDescription = "Copy message",
                                        tint = if (copiedRecently) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        text = if (copiedRecently) "Copied" else "Copy",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = if (copiedRecently) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = when {
                                    isThisMsgPlaying -> TapMindCyan.copy(alpha = 0.2f)
                                    isThisMsgLoading -> TapMindIndigo.copy(alpha = 0.18f)
                                    else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                                },
                                border = BorderStroke(
                                    1.dp,
                                    when {
                                        isThisMsgPlaying -> TapMindCyan.copy(alpha = 0.75f)
                                        isThisMsgLoading -> TapMindIndigo.copy(alpha = 0.65f)
                                        else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                                    }
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        onToggleSpeakMaleVoice(message.id, message.text)
                                    }
                                    .testTag("speak_msg_${message.id}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    when {
                                        isThisMsgLoading -> {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(14.dp),
                                                strokeWidth = 2.dp,
                                                color = TapMindCyan
                                            )
                                            Text(
                                                text = "Voice...",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = TapMindCyan
                                            )
                                        }
                                        isThisMsgPlaying -> {
                                            Icon(
                                                imageVector = Icons.Default.Stop,
                                                contentDescription = "Stop voice",
                                                tint = TapMindCyan,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Text(
                                                text = "Stop",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = TapMindCyan
                                            )
                                        }
                                        else -> {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                                                contentDescription = "Listen in natural male voice",
                                                tint = TapMindCyan,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Text(
                                                text = "Listen",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Medium,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (isThisMsgActive && !isThisMsgLoading && !isThisMsgPlaying && maleVoiceState.errorHint.isNotBlank()) {
                            Text(
                                text = maleVoiceState.errorHint,
                                style = MaterialTheme.typography.labelSmall,
                                color = TapMindWarningAmber
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmartBandStatusStrip(
    bandState: BluetoothBandState,
    liveState: AgentLiveState,
    onOpenBandHub: () -> Unit
) {
    val isConnected = bandState.isAuthorizedBandConnected
    val accent = if (isConnected) TapMindSuccessGreen else TapMindWarningAmber
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenBandHub)
            .testTag("smart_band_status_strip"),
        color = accent.copy(alpha = 0.12f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = if (isConnected) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                    contentDescription = "Bluetooth Band connection",
                    tint = accent,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = buildString {
                        append(bandState.statusSummary)
                        if (liveState.translatorMode != TranslatorDirection.OFF) {
                            append(" • 🌐 ${liveState.translatorMode.label}")
                        }
                        if (liveState.activeTimerRemainingSec > 0) {
                            val m = liveState.activeTimerRemainingSec / 60
                            val s = liveState.activeTimerRemainingSec % 60
                            append(" • ⏱️ %02d:%02d".format(m, s))
                        }
                        if (liveState.isRecordingLecture) {
                            append(" • 🔴 REC")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = accent,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = if (isConnected) "BT Only" else "Connect →",
                style = MaterialTheme.typography.labelSmall,
                color = TapMindCyan,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun TapMindChatInputBar(
    inputText: String,
    isListeningVoice: Boolean,
    isAiRunning: Boolean = false,
    isNormalMode: Boolean = false,
    isLockedByBand: Boolean = false,
    isBandDisconnectedNotice: Boolean = false,
    onInputChanged: (String) -> Unit,
    onSendClick: () -> Unit,
    onStopAiClick: () -> Unit = {},
    onMicClick: () -> Unit
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    fun dispatchSendAndDismissKeyboard() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        onSendClick()
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
        modifier = Modifier
            .fillMaxWidth()
            .imePadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            IconButton(
                onClick = onMicClick,
                enabled = !isLockedByBand,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("voice_mic_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Mic,
                    contentDescription = "Voice Command Input",
                    tint = when {
                        isLockedByBand -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        isListeningVoice -> TapMindSuccessGreen
                        else -> TapMindCyan
                    }
                )
            }

            OutlinedTextField(
                value = inputText,
                onValueChange = onInputChanged,
                enabled = !isLockedByBand,
                modifier = Modifier
                    .weight(1f)
                    .testTag("chat_message_input"),
                placeholder = {
                    Text(
                        text = when {
                            isLockedByBand -> "🔒 Connect Mini boost 4 to unlock..."
                            isListeningVoice -> "🎙️ सुन रहा हूँ... बोलिए"
                            isBandDisconnectedNotice -> "Message TapMind (🔒 Mini boost 4 needed for AI)"
                            isNormalMode -> "Message TapMind or tap Live Voice..."
                            else -> stringResource(R.string.chat_input_placeholder)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                singleLine = false,
                maxLines = 3,
                shape = RoundedCornerShape(24.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (inputText.isNotBlank() && !isLockedByBand && !isAiRunning) {
                            dispatchSendAndDismissKeyboard()
                        }
                    }
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = TapMindCyan,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                    focusedContainerColor = MaterialTheme.colorScheme.background,
                    unfocusedContainerColor = MaterialTheme.colorScheme.background
                )
            )

            FilledIconButton(
                onClick = {
                    if (isAiRunning) {
                        onStopAiClick()
                    } else {
                        dispatchSendAndDismissKeyboard()
                    }
                },
                enabled = isAiRunning || (inputText.isNotBlank() && !isLockedByBand),
                modifier = Modifier
                    .size(48.dp)
                    .testTag(if (isAiRunning) "send_spinning_busy_button" else "send_start_button"),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = if (isAiRunning) TapMindCyan.copy(alpha = 0.2f) else TapMindCyan,
                    contentColor = if (isAiRunning) TapMindCyan else MaterialTheme.colorScheme.onPrimary,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            ) {
                if (isAiRunning) {
                    Box(contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(30.dp),
                            strokeWidth = 2.6.dp,
                            color = TapMindCyan
                        )
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = "AI Running — Tap to Stop",
                            tint = TapMindCyan,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = stringResource(R.string.action_send_start)
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveGoogleSearchStatusBanner(statusText: String) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("live_google_search_banner"),
        shape = RoundedCornerShape(12.dp),
        color = TapMindCyan.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.55f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = TapMindCyan
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun AlarmRingingBanner(
    alarmLabel: String,
    onStopAlarm: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("alarm_ringing_banner"),
        shape = RoundedCornerShape(14.dp),
        color = TapMindErrorRose.copy(alpha = 0.2f),
        border = BorderStroke(1.5.dp, TapMindErrorRose)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Default.NotificationsActive,
                    contentDescription = "Alarm ringing",
                    tint = TapMindErrorRose,
                    modifier = Modifier.size(22.dp)
                )
                Column {
                    Text(
                        text = "⏰ $alarmLabel Ringing!",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = TapMindErrorRose,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "लगातार बज रहा है — बंद करने के लिए Stop दबाएँ",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = onStopAlarm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = TapMindErrorRose,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.testTag("stop_ringing_alarm_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Stop,
                    contentDescription = stringResource(R.string.stop_alarm_action),
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.stop_alarm_action),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

private fun formatTimestamp(timestamp: Long): String {
    val sdf = SimpleDateFormat("hh:mm a", Locale.getDefault())
    return sdf.format(Date(timestamp))
}
