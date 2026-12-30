package com.example.ui

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.Assistant
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DoNotDisturbOn
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.agent.PermissionGateIds
import com.example.agent.PermissionStatusReport
import com.example.band.BluetoothBandState
import com.example.band.TapMindBluetoothBandManager
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindErrorRose
import com.example.ui.theme.TapMindSuccessGreen
import com.example.ui.theme.TapMindWarningAmber

private data class GatePermissionItem(
    val id: String,
    val title: String,
    val description: String,
    val actionLabel: String,
    val isGranted: Boolean,
    val icon: ImageVector,
    val onFixClick: () -> Unit
)

@Composable
fun PermissionSetupGateScreen(
    permissionStatus: PermissionStatusReport,
    bandState: BluetoothBandState,
    skippedPermissionIds: Set<String> = emptySet(),
    onRequestMicrophone: () -> Unit,
    onRequestBluetooth: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestLocation: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenDefaultAssistant: () -> Unit,
    onOpenWriteSettings: () -> Unit = {},
    onOpenDndPolicySettings: () -> Unit = {},
    onRefreshStatus: () -> Unit,
    onSkipPermission: (String) -> Unit = {},
    onContinueWithoutMissing: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val items = listOf(
        GatePermissionItem(
            id = PermissionGateIds.MICROPHONE,
            title = "1. Microphone (RECORD_AUDIO)",
            description = "Push-to-Talk, Hey Mind aur offline recording ke liye zaroori hai.",
            actionLabel = "Allow Mic",
            isGranted = permissionStatus.isMicrophoneEnabled,
            icon = Icons.Default.Mic,
            onFixClick = onRequestMicrophone
        ),
        GatePermissionItem(
            id = PermissionGateIds.BLUETOOTH,
            title = "2. Nearby Devices / Bluetooth",
            description = "Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) verify aur audio control ke liye.",
            actionLabel = "Allow Bluetooth",
            isGranted = permissionStatus.isBluetoothEnabled,
            icon = Icons.Default.Bluetooth,
            onFixClick = onRequestBluetooth
        ),
        GatePermissionItem(
            id = PermissionGateIds.NOTIFICATIONS,
            title = "3. Notifications",
            description = "Background service, SOS alerts aur timer/alarm ke liye.",
            actionLabel = "Allow Alerts",
            isGranted = permissionStatus.isNotificationEnabled,
            icon = Icons.Default.NotificationsActive,
            onFixClick = onRequestNotifications
        ),
        GatePermissionItem(
            id = PermissionGateIds.LOCATION,
            title = "4. Location (GPS)",
            description = "Emergency SOS me aapka exact live Google Maps link bhejne ke liye.",
            actionLabel = "Allow GPS",
            isGranted = permissionStatus.isLocationEnabled,
            icon = Icons.Default.LocationOn,
            onFixClick = onRequestLocation
        ),
        GatePermissionItem(
            id = PermissionGateIds.ACCESSIBILITY,
            title = "5. Accessibility Service",
            description = "Task AI clicks, scroll, YouTube Ad Skip aur screen highlight ke liye.",
            actionLabel = "Open Setting",
            isGranted = permissionStatus.isAccessibilityEnabled,
            icon = Icons.Default.AccessibilityNew,
            onFixClick = onOpenAccessibilitySettings
        ),
        GatePermissionItem(
            id = PermissionGateIds.OVERLAY,
            title = "6. Display Over Other Apps",
            description = "Top HUD bar aur doosre apps ke upar visual highlight dikhane ke liye.",
            actionLabel = "Open Setting",
            isGranted = permissionStatus.isOverlayEnabled,
            icon = Icons.Default.Layers,
            onFixClick = onOpenOverlaySettings
        ),
        GatePermissionItem(
            id = PermissionGateIds.BATTERY,
            title = "7. Unrestricted Battery",
            description = "App Info -> App battery usage -> 'Allow background usage' ke text par tap karke 'Unrestricted' chunein (na dena ho to Skip karein).",
            actionLabel = "Open Setting",
            isGranted = permissionStatus.isBatteryOptimizationIgnored,
            icon = Icons.Default.BatteryChargingFull,
            onFixClick = onOpenBatterySettings
        ),
        GatePermissionItem(
            id = PermissionGateIds.ASSISTANT,
            title = "8. Default Digital Assistant",
            description = "System voice assistant aur hardware shortcut triggers ke liye.",
            actionLabel = "Set Assistant",
            isGranted = permissionStatus.isDefaultAssistantEnabled,
            icon = Icons.Default.Assistant,
            onFixClick = onOpenDefaultAssistant
        ),
        GatePermissionItem(
            id = PermissionGateIds.WRITE_SETTINGS,
            title = "9. Modify System Settings (Direct Brightness)",
            description = "AI bina Settings khole background me screen brightness aur auto-brightness seedha badal sake.",
            actionLabel = "Allow Write",
            isGranted = permissionStatus.isWriteSettingsEnabled,
            icon = Icons.Default.Brightness6,
            onFixClick = onOpenWriteSettings
        ),
        GatePermissionItem(
            id = PermissionGateIds.DND_POLICY,
            title = "10. Do Not Disturb Access (Direct Sound/DND)",
            description = "AI bina Settings khole background me Silent/Vibrate mode aur DND set kar sake.",
            actionLabel = "Allow DND",
            isGranted = permissionStatus.isDndPolicyEnabled,
            icon = Icons.Default.DoNotDisturbOn,
            onFixClick = onOpenDndPolicySettings
        )
    )

    val grantedCount = permissionStatus.grantedRequiredPermissionsCount
    val totalCount = permissionStatus.totalRequiredPermissionsCount
    val firstMissingItem = items.firstOrNull { !it.isGranted && it.id !in skippedPermissionIds }
        ?: items.firstOrNull { !it.isGranted }
    val progress = (grantedCount.toFloat() / totalCount.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag("permission_setup_gate_screen"),
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (firstMissingItem != null) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 6.dp
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = firstMissingItem.onFixClick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 50.dp)
                                .testTag("gate_next_missing_permission_button"),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = TapMindCyan,
                                contentColor = Color(0xFF080D1A)
                            ),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                text = "Next Missing: ${firstMissingItem.title.substringAfter(". ")}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        OutlinedButton(
                            onClick = onContinueWithoutMissing,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("gate_skip_continue_button"),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                text = "Skip Missing Permissions & Enter App →",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 640.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.45f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(42.dp)
                                            .clip(CircleShape)
                                            .background(TapMindCyan.copy(alpha = 0.16f))
                                            .border(1.dp, TapMindCyan.copy(alpha = 0.55f), CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.VerifiedUser,
                                            contentDescription = "A-to-Z Permission Gate",
                                            tint = TapMindCyan,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                    Column {
                                        Text(
                                            text = "TapMind A-to-Z Setup",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = "$grantedCount / $totalCount Permissions Allowed",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (grantedCount == totalCount) TapMindSuccessGreen else TapMindWarningAmber
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = onRefreshStatus,
                                    modifier = Modifier.testTag("gate_refresh_permissions_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = "Refresh permissions status",
                                        tint = TapMindCyan
                                    )
                                }
                            }

                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(99.dp)),
                                color = TapMindCyan,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant
                            )

                            Text(
                                text = "Zaroori permissions Allow karein. Jo permission aap nahi dena chahte us par 'Skip' dabayein ya niche 'Skip Missing Permissions & Enter App' se aage badhein.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (bandState.isAppUnlockedForBand) {
                                    TapMindSuccessGreen.copy(alpha = 0.12f)
                                } else {
                                    TapMindErrorRose.copy(alpha = 0.10f)
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (bandState.isAppUnlockedForBand) {
                                        TapMindSuccessGreen.copy(alpha = 0.45f)
                                    } else {
                                        TapMindErrorRose.copy(alpha = 0.4f)
                                    }
                                )
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = if (bandState.isAppUnlockedForBand) {
                                            Icons.Default.CheckCircle
                                        } else {
                                            Icons.Default.Lock
                                        },
                                        contentDescription = null,
                                        tint = if (bandState.isAppUnlockedForBand) TapMindSuccessGreen else TapMindErrorRose,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = if (bandState.isAppUnlockedForBand) {
                                            "Hardware Lock Verified: ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME}"
                                        } else {
                                            "Hardware Lock Active: Audio & AI sirf ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) se chalega"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }

                items(items, key = { it.id }) { item ->
                    val isSkipped = !item.isGranted && item.id in skippedPermissionIds
                    val cardBorderColor = when {
                        item.isGranted -> TapMindSuccessGreen.copy(alpha = 0.45f)
                        isSkipped -> TapMindWarningAmber.copy(alpha = 0.55f)
                        else -> TapMindErrorRose.copy(alpha = 0.55f)
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable(enabled = !item.isGranted, onClick = item.onFixClick)
                            .testTag("gate_perm_card_${item.id}"),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        ),
                        border = BorderStroke(1.dp, cardBorderColor)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                item.isGranted -> TapMindSuccessGreen.copy(alpha = 0.14f)
                                                isSkipped -> TapMindWarningAmber.copy(alpha = 0.14f)
                                                else -> TapMindErrorRose.copy(alpha = 0.14f)
                                            }
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = item.icon,
                                        contentDescription = item.title,
                                        tint = when {
                                            item.isGranted -> TapMindSuccessGreen
                                            isSkipped -> TapMindWarningAmber
                                            else -> TapMindErrorRose
                                        },
                                        modifier = Modifier.size(20.dp)
                                    )
                                }

                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Text(
                                        text = item.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = item.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                if (item.isGranted) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = TapMindSuccessGreen.copy(alpha = 0.16f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.CheckCircle,
                                                contentDescription = "Allowed",
                                                tint = TapMindSuccessGreen,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = "Allowed",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = TapMindSuccessGreen
                                            )
                                        }
                                    }
                                } else if (isSkipped) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = TapMindWarningAmber.copy(alpha = 0.16f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.FastForward,
                                                contentDescription = "Skipped",
                                                tint = TapMindWarningAmber,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = "Skipped",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = TapMindWarningAmber
                                            )
                                        }
                                    }
                                }
                            }

                            if (!item.isGranted) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Button(
                                        onClick = item.onFixClick,
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("gate_fix_btn_${item.id}"),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = TapMindCyan,
                                            contentColor = Color(0xFF080D1A)
                                        ),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Text(
                                            text = item.actionLabel,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    if (!isSkipped) {
                                        OutlinedButton(
                                            onClick = { onSkipPermission(item.id) },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("gate_skip_btn_${item.id}"),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                            shape = RoundedCornerShape(10.dp)
                                        ) {
                                            Text(
                                                text = "Skip",
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                item {
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }
}
