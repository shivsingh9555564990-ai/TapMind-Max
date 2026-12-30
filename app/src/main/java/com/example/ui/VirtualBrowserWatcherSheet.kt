package com.example.ui

import android.content.Intent
import android.net.Uri
import android.widget.FrameLayout
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.browser.VirtualBrowserUiState
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindErrorRose
import com.example.ui.theme.TapMindWarningAmber

@Composable
fun VirtualBrowserLivePill(
    browserState: VirtualBrowserUiState,
    onWatchLive: () -> Unit,
    onCloseBrowser: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!browserState.isActive) return

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("virtual_browser_live_pill"),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.5f))
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Public,
                    contentDescription = stringResource(R.string.virtual_browser_pill_label),
                    tint = TapMindCyan,
                    modifier = Modifier.size(18.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = browserState.pageTitle.ifBlank { stringResource(R.string.virtual_browser_pill_label) },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = browserState.currentUrl.ifBlank { browserState.lastActionSummary },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = onWatchLive,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.7f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TapMindCyan),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("virtual_browser_watch_live_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Visibility,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = stringResource(R.string.virtual_browser_watch_live),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                IconButton(
                    onClick = onCloseBrowser,
                    modifier = Modifier.testTag("virtual_browser_pill_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.virtual_browser_close_desc),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (browserState.isLoading) {
                LinearProgressIndicator(
                    progress = { (browserState.progressPct / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = TapMindCyan
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VirtualBrowserWatcherSheet(
    browserState: VirtualBrowserUiState,
    onAttachWebView: (FrameLayout) -> Unit,
    onDetachWebView: (FrameLayout) -> Unit,
    onGoBack: () -> Unit,
    onReload: () -> Unit,
    onCloseBrowser: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val webViewContainer = remember { FrameLayout(context) }

    DisposableEffect(webViewContainer) {
        onAttachWebView(webViewContainer)
        onDispose {
            onDetachWebView(webViewContainer)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(
                    onClick = onGoBack,
                    enabled = browserState.historyCanGoBack,
                    modifier = Modifier.testTag("virtual_browser_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back"
                    )
                }
                IconButton(
                    onClick = onReload,
                    modifier = Modifier.testTag("virtual_browser_reload_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Reload"
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = browserState.pageTitle.ifBlank { stringResource(R.string.virtual_browser_pill_label) },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = browserState.currentUrl,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (browserState.currentUrl.startsWith("http")) {
                    IconButton(
                        onClick = {
                            runCatching {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(browserState.currentUrl)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                            }
                        },
                        modifier = Modifier.testTag("virtual_browser_open_chrome_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = stringResource(R.string.virtual_browser_open_chrome),
                            tint = TapMindCyan
                        )
                    }
                }
                IconButton(
                    onClick = {
                        onCloseBrowser()
                        onDismiss()
                    },
                    modifier = Modifier.testTag("virtual_browser_sheet_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.virtual_browser_close_desc),
                        tint = TapMindErrorRose
                    )
                }
            }

            if (browserState.statusWarning.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = TapMindWarningAmber.copy(alpha = 0.14f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                ) {
                    Text(
                        text = "Notice: ${browserState.statusWarning}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TapMindWarningAmber,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            if (browserState.isLoading) {
                LinearProgressIndicator(
                    progress = { (browserState.progressPct / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                    color = TapMindCyan
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            AndroidView(
                factory = { webViewContainer },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(480.dp)
                    .testTag("virtual_browser_webview_host")
            )

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}
