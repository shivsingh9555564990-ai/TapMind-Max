package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ai.AiProviderConfig
import com.example.ai.PlanModeProviderType
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindSuccessGreen

@Composable
fun PlanModeProviderCard(
    apiKeys: SnapshotStateList<String>,
    selectedKeyIdx: Int,
    onSelectKeyIdx: (Int) -> Unit,
    selectedModelId: String,
    onSelectModelId: (String) -> Unit,
    availableFlashModels: List<String>,
    isFetchingModels: Boolean,
    showKeysPlaintext: Boolean,
    onToggleShowKeys: () -> Unit,
    onFetchPlanModels: () -> Unit,
    onReloadPreloadedPlanKey: () -> String?,
    planProviderType: PlanModeProviderType = PlanModeProviderType.GEMINI_FLASH,
    onSelectPlanProviderType: (PlanModeProviderType) -> Unit = {},
    planBaseUrl: String = AiProviderConfig.CUSTOM_BASE_URL,
    onPlanBaseUrlChange: (String) -> Unit = {},
    planCustomApiKey: String = "",
    onPlanCustomApiKeyChange: (String) -> Unit = {},
    planCustomSelectedModelId: String = "",
    onSelectPlanCustomModelId: (String) -> Unit = {},
    availablePlanCustomModels: List<String> = emptyList(),
    onFetchPlanCustomModels: () -> Unit = {},
    onPreloadPlanBaseUrl: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val isCustomUrlMode = planProviderType == PlanModeProviderType.CUSTOM_BASE_URL
    val validKeyCount = apiKeys.count { it.isNotBlank() }
    var showCustomFlashModelBox by remember { mutableStateOf(false) }
    var customFlashModelInput by remember { mutableStateOf(selectedModelId) }
    var showCustomUrlModelBox by remember { mutableStateOf(false) }
    var customUrlModelInput by remember { mutableStateOf(planCustomSelectedModelId) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = TapMindCyan.copy(alpha = 0.08f),
        border = BorderStroke(1.4.dp, TapMindCyan.copy(alpha = 0.65f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("gemini_plan_vault_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Two-option Plan Mode Engine selector (Gemini Flash | My Base URL)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PlanModeProviderType.entries.forEach { option ->
                    val active = planProviderType == option
                    val tag = if (option == PlanModeProviderType.CUSTOM_BASE_URL) {
                        "plan_provider_tab_custom_url"
                    } else {
                        "plan_provider_tab_gemini_flash"
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (active) TapMindCyan.copy(alpha = 0.22f) else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            width = if (active) 1.4.dp else 1.dp,
                            color = if (active) TapMindCyan else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clickable { onSelectPlanProviderType(option) }
                            .testTag(tag)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (option == PlanModeProviderType.CUSTOM_BASE_URL) {
                                    Icons.Default.Link
                                } else {
                                    Icons.Default.AutoAwesome
                                },
                                contentDescription = option.displayLabel,
                                tint = if (active) TapMindCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = option.displayLabel,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                color = if (active) TapMindCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            if (isCustomUrlMode) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.plan_mode_base_url_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        val modelDisplay = planCustomSelectedModelId.trim().takeIf { it.isNotBlank() }
                            ?.let { AiProviderConfig.shortModelDisplayName(it) }
                            ?: "Auto (Live Models)"
                        Text(
                            text = "Model: $modelDisplay • Pure TEXT (0B Audio) • Synced Memory",
                            style = MaterialTheme.typography.labelSmall,
                            color = TapMindCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onToggleShowKeys,
                        modifier = Modifier.testTag("toggle_plan_url_key_visibility_button")
                    ) {
                        Icon(
                            imageVector = if (showKeysPlaintext) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = "Toggle Plan Mode Base URL key visibility",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.plan_mode_base_url_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = planBaseUrl,
                    onValueChange = onPlanBaseUrlChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("plan_custom_base_url_input"),
                    label = { Text("Base URL (OpenAI-compatible)") },
                    placeholder = { Text(AiProviderConfig.CUSTOM_BASE_URL) },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TapMindCyan,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                    )
                )

                OutlinedTextField(
                    value = planCustomApiKey,
                    onValueChange = onPlanCustomApiKeyChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("plan_custom_api_key_input"),
                    label = { Text("API Key (Optional)") },
                    placeholder = { Text("Leave blank if endpoint is keyless") },
                    singleLine = true,
                    visualTransformation = if (showKeysPlaintext) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TapMindCyan,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                    )
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onPreloadPlanBaseUrl,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.75f)),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("preload_plan_base_url_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Link,
                            contentDescription = "Preload default Plan Mode Base URL",
                            tint = TapMindCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.preload_url_action),
                            color = TapMindCyan,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    OutlinedButton(
                        onClick = onFetchPlanCustomModels,
                        enabled = !isFetchingModels && planBaseUrl.trim().isNotBlank(),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TapMindSuccessGreen.copy(alpha = 0.75f)),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("fetch_plan_custom_models_button")
                    ) {
                        if (isFetchingModels) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = TapMindSuccessGreen
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Fetching...",
                                color = TapMindSuccessGreen,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Fetch live models from Plan Mode Base URL",
                                tint = TapMindSuccessGreen,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.fetch_models_action),
                                color = TapMindSuccessGreen,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                if (availablePlanCustomModels.isNotEmpty()) {
                    Text(
                        text = "Base URL Live Models (${availablePlanCustomModels.size}):",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        availablePlanCustomModels.take(8).forEachIndexed { idx, modelId ->
                            val isSelected = modelId.equals(planCustomSelectedModelId.trim(), ignoreCase = true) ||
                                (planCustomSelectedModelId.isBlank() && idx == 0)
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) TapMindCyan.copy(alpha = 0.14f)
                                else MaterialTheme.colorScheme.surface,
                                border = BorderStroke(
                                    width = if (isSelected) 1.2.dp else 1.dp,
                                    color = if (isSelected) TapMindCyan else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable {
                                        onSelectPlanCustomModelId(modelId)
                                        customUrlModelInput = modelId
                                    }
                                    .testTag("plan_custom_model_option_$idx")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        RadioButton(
                                            selected = isSelected,
                                            onClick = {
                                                onSelectPlanCustomModelId(modelId)
                                                customUrlModelInput = modelId
                                            },
                                            colors = RadioButtonDefaults.colors(selectedColor = TapMindCyan)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = modelId,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (idx == 0) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = TapMindSuccessGreen.copy(alpha = 0.16f)
                                        ) {
                                            Text(
                                                text = "DEFAULT",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = TapMindSuccessGreen,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = { showCustomUrlModelBox = !showCustomUrlModelBox },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("toggle_plan_url_custom_model_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "Enter custom Plan Mode Base URL model ID",
                            tint = TapMindCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (showCustomUrlModelBox) "Hide Custom Model ID" else "Custom Model ID",
                            color = TapMindCyan,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                if (showCustomUrlModelBox) {
                    OutlinedTextField(
                        value = customUrlModelInput,
                        onValueChange = {
                            customUrlModelInput = it
                            val cleanId = it.trim()
                            if (cleanId.isNotBlank()) {
                                onSelectPlanCustomModelId(cleanId)
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("plan_url_custom_model_input"),
                        placeholder = { Text("Enter model ID from your endpoint") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TapMindCyan,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                        )
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.plan_mode_vault_title, validKeyCount),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        val modelDisplay = selectedModelId.trim().takeIf { it.isNotBlank() }
                            ?.let { AiProviderConfig.shortModelDisplayName(it) }
                            ?: "Auto Flash (Live Ranked)"
                        Text(
                            text = "Model: $modelDisplay • Pure TEXT (0B Audio) • Synced Memory",
                            style = MaterialTheme.typography.labelSmall,
                            color = TapMindCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = onToggleShowKeys,
                            modifier = Modifier.testTag("toggle_plan_key_visibility_button")
                        ) {
                            Icon(
                                imageVector = if (showKeysPlaintext) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = "Toggle Plan Mode key visibility",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        TextButton(
                            onClick = { apiKeys.add("") },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("add_plan_gemini_key_slot_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Add backup Plan Mode Gemini key",
                                tint = TapMindCyan,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Add Key",
                                color = TapMindCyan,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.plan_mode_vault_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                apiKeys.forEachIndexed { idx, keyVal ->
                    val isPrimary = idx == selectedKeyIdx.coerceIn(0, (apiKeys.size - 1).coerceAtLeast(0))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isPrimary) TapMindCyan.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            width = if (isPrimary) 1.2.dp else 1.dp,
                            color = if (isPrimary) TapMindCyan.copy(alpha = 0.65f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = if (isPrimary) TapMindCyan.copy(alpha = 0.18f)
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    ) {
                                        Text(
                                            text = if (isPrimary) "PLAN #${idx + 1}" else "BACKUP #${idx + 1}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isPrimary) TapMindCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                    val trimmedKey = keyVal.trim()
                                    if (trimmedKey.startsWith("AIza") || trimmedKey.startsWith("AQ.")) {
                                        Text(
                                            text = "Gemini Key ✓",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TapMindSuccessGreen
                                        )
                                    } else if (trimmedKey.startsWith("gsk_")) {
                                        Text(
                                            text = "Use a Gemini key (AIza...)",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }

                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (!isPrimary) {
                                        TextButton(
                                            onClick = { onSelectKeyIdx(idx) },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("make_active_plan_gemini_key_${idx}_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Check,
                                                contentDescription = "Set active Plan Mode Gemini key",
                                                tint = TapMindCyan,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text(
                                                text = "Use Primary",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = TapMindCyan
                                            )
                                        }
                                    }
                                    if (apiKeys.size > 1) {
                                        IconButton(
                                            onClick = {
                                                apiKeys.removeAt(idx)
                                                if (selectedKeyIdx >= apiKeys.size) {
                                                    onSelectKeyIdx((apiKeys.size - 1).coerceAtLeast(0))
                                                } else if (idx < selectedKeyIdx) {
                                                    onSelectKeyIdx((selectedKeyIdx - 1).coerceAtLeast(0))
                                                }
                                            },
                                            modifier = Modifier.testTag("delete_plan_gemini_key_${idx}_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Delete,
                                                contentDescription = "Delete Plan Mode Gemini API Key",
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = keyVal,
                                onValueChange = { apiKeys[idx] = it },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("gemini_plan_api_key_input_$idx"),
                                placeholder = { Text("Paste Gemini API Key (AIza...)") },
                                singleLine = true,
                                visualTransformation = if (showKeysPlaintext) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                                shape = RoundedCornerShape(10.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = TapMindCyan,
                                    unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                                )
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val restored = onReloadPreloadedPlanKey()
                            if (!restored.isNullOrBlank()) {
                                val others = apiKeys.map { it.trim() }.filter { it.isNotBlank() && it != restored }
                                apiKeys.clear()
                                apiKeys.add(restored)
                                apiKeys.addAll(others)
                                onSelectKeyIdx(0)
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.75f)),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("reload_preloaded_plan_gemini_key_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Key,
                            contentDescription = null,
                            tint = TapMindCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.reload_preloaded_gemini_key),
                            color = TapMindCyan,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    OutlinedButton(
                        onClick = onFetchPlanModels,
                        enabled = !isFetchingModels && validKeyCount > 0,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TapMindSuccessGreen.copy(alpha = 0.75f)),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("fetch_gemini_plan_models_button")
                    ) {
                        if (isFetchingModels) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = TapMindSuccessGreen
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Fetching...",
                                color = TapMindSuccessGreen,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = null,
                                tint = TapMindSuccessGreen,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.fetch_models_action),
                                color = TapMindSuccessGreen,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                if (availableFlashModels.isNotEmpty()) {
                    Text(
                        text = "Plan Mode Flash Models (${availableFlashModels.size} live — auto-failover if 404):",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        availableFlashModels.take(8).forEachIndexed { idx, modelId ->
                            val isSelected = modelId.equals(selectedModelId.trim(), ignoreCase = true) ||
                                (selectedModelId.isBlank() && idx == 0)
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) TapMindCyan.copy(alpha = 0.14f)
                                else MaterialTheme.colorScheme.surface,
                                border = BorderStroke(
                                    width = if (isSelected) 1.2.dp else 1.dp,
                                    color = if (isSelected) TapMindCyan else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable {
                                        onSelectModelId(modelId)
                                        customFlashModelInput = modelId
                                    }
                                    .testTag("plan_flash_model_option_$idx")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        RadioButton(
                                            selected = isSelected,
                                            onClick = {
                                                onSelectModelId(modelId)
                                                customFlashModelInput = modelId
                                            },
                                            colors = RadioButtonDefaults.colors(selectedColor = TapMindCyan)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = modelId,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (idx == 0) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = TapMindSuccessGreen.copy(alpha = 0.16f)
                                        ) {
                                            Text(
                                                text = "TOP FLASH",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = TapMindSuccessGreen,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = { showCustomFlashModelBox = !showCustomFlashModelBox },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("toggle_plan_custom_model_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "Enter custom Plan Mode Flash model ID",
                            tint = TapMindCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (showCustomFlashModelBox) "Hide Custom Flash ID" else "Custom Flash Model ID",
                            color = TapMindCyan,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                if (showCustomFlashModelBox) {
                    OutlinedTextField(
                        value = customFlashModelInput,
                        onValueChange = {
                            customFlashModelInput = it
                            val cleanId = it.trim()
                            if (cleanId.isNotBlank()) {
                                onSelectModelId(cleanId)
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("plan_custom_model_input"),
                        placeholder = { Text("e.g. gemini-3.5-flash / gemini-2.5-flash") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TapMindCyan,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                        )
                    )
                }
            }
        }
    }
}
