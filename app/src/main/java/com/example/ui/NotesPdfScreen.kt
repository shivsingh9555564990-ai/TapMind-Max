package com.example.ui

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.agent.AgentLiveState
import com.example.agent.LectureMicSource
import com.example.agent.PermissionStatusReport
import com.example.data.LectureNoteEntity
import com.example.notes.NotesPdfGenerator
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindErrorRose
import com.example.ui.theme.TapMindSuccessGreen
import com.example.ui.theme.TapMindWarningAmber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun NotesPdfScreen(
    liveState: AgentLiveState,
    lectureNotes: List<LectureNoteEntity>,
    permissionStatus: PermissionStatusReport,
    onRequestRecordingPermissions: () -> Unit,
    onSelectMicSource: (LectureMicSource) -> Unit,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onReadNoteOnBand: (LectureNoteEntity) -> Unit,
    onDeleteNote: (Long) -> Unit
) {
    val context = LocalContext.current
    var expandedNoteId by remember { mutableStateOf<Long?>(null) }
    var pendingDeleteNote by remember { mutableStateOf<LectureNoteEntity?>(null) }

    pendingDeleteNote?.let { targetNote ->
        AlertDialog(
            onDismissRequest = { pendingDeleteNote = null },
            title = { Text("Delete Notes PDF?") },
            text = {
                Text("Are you sure you want to delete \"${targetNote.title}\"? This will remove the saved PDF file.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteNote(targetNote.id)
                        pendingDeleteNote = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = TapMindErrorRose),
                    modifier = Modifier.testTag("confirm_delete_note_${targetNote.id}")
                ) {
                    Text("Delete", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteNote = null },
                    modifier = Modifier.testTag("cancel_delete_note")
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("notes_pdf_screen"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Live Class / Meeting Recorder Hero Card
        item {
            val isRecording = liveState.isRecordingLecture
            val borderColor = if (isRecording) TapMindErrorRose else TapMindCyan
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.3.dp, borderColor.copy(alpha = 0.6f))
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(borderColor.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isRecording) Icons.Default.FiberManualRecord else Icons.Default.Description,
                                contentDescription = "Lecture Recorder",
                                tint = borderColor
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Class / Meeting Recorder → AI PDF",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (isRecording) {
                                    val m = liveState.lectureRecordingSeconds / 60
                                    val s = liveState.lectureRecordingSeconds % 60
                                    "🔴 Recording live in background • %02d:%02d".format(m, s)
                                } else {
                                    "Continuous background recording. Stop anytime to auto-build exam-ready Short Notes PDF."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isRecording) TapMindErrorRose else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    // Mic Source Switch (Smart Band Mic vs Phone Mic)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        LectureMicSource.entries.forEach { source ->
                            FilterChip(
                                selected = liveState.lectureMicSource == source,
                                onClick = { if (!isRecording) onSelectMicSource(source) },
                                enabled = !isRecording,
                                label = { Text(source.label) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("lecture_mic_${source.name.lowercase()}")
                            )
                        }
                    }

                    if (liveState.isProcessingLecturePdf) {
                        Surface(
                            color = TapMindCyan.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(22.dp),
                                    strokeWidth = 2.5.dp,
                                    color = TapMindCyan
                                )
                                Text(
                                    text = "AI is summarizing your lecture & generating styled Short Notes PDF...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TapMindCyan,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    val showMicError = !isRecording && !liveState.isProcessingLecturePdf &&
                        (liveState.activeActionBadge == "MIC ERROR" ||
                            liveState.activeActionBadge == "MIC NEEDED 🎙️" ||
                            liveState.activeActionBadge == "ERROR") &&
                        liveState.liveStatusLine.isNotBlank()
                    if (showMicError) {
                        Surface(
                            color = TapMindErrorRose.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, TapMindErrorRose.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("notes_mic_error_banner")
                        ) {
                            Text(
                                text = "⚠️ ${liveState.liveStatusLine}",
                                style = MaterialTheme.typography.bodySmall,
                                color = TapMindErrorRose,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    val missingRecordingPermLabels = buildList {
                        if (!permissionStatus.isMicrophoneEnabled) add("Microphone")
                        if (!permissionStatus.isNotificationEnabled) add("Notifications")
                        if (liveState.lectureMicSource == LectureMicSource.BAND_MIC &&
                            !permissionStatus.isBluetoothEnabled
                        ) {
                            add("Bluetooth")
                        }
                    }
                    if (!isRecording && !liveState.isProcessingLecturePdf && missingRecordingPermLabels.isNotEmpty()) {
                        Surface(
                            color = TapMindWarningAmber.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, TapMindWarningAmber.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("notes_missing_permissions_banner")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "🎙️ Recording शुरू करने से पहले Allow करें: ${missingRecordingPermLabels.joinToString(", ")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TapMindWarningAmber,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedButton(
                                    onClick = onRequestRecordingPermissions,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                    border = BorderStroke(1.dp, TapMindWarningAmber),
                                    modifier = Modifier.testTag("notes_allow_permissions_button")
                                ) {
                                    Text("Allow", color = TapMindWarningAmber, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }

                    Button(
                        onClick = { if (isRecording) onStopRecording() else onStartRecording() },
                        enabled = !liveState.isProcessingLecturePdf,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("toggle_lecture_recording_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isRecording) TapMindErrorRose else TapMindCyan
                        )
                    ) {
                        Icon(
                            imageVector = if (isRecording) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                            contentDescription = null,
                            tint = if (isRecording) Color.White else Color(0xFF080D1A)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (isRecording) "Stop & Generate Short Notes PDF" else "Start Class / Meeting Recording",
                            color = if (isRecording) Color.White else Color(0xFF080D1A),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // 2. Saved Short Notes PDF Section Header
        item {
            Text(
                text = "Saved Short Notes PDFs (${lectureNotes.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        if (lectureNotes.isEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.PictureAsPdf,
                            contentDescription = null,
                            tint = TapMindCyan,
                            modifier = Modifier.size(40.dp)
                        )
                        Text(
                            text = "No Lecture Notes PDFs Yet",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Tap Start Recording above or press your M3 Band button in class — TapMind will automatically create clean revision notes and save a PDF here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(lectureNotes, key = { it.id }) { note ->
                val isExpanded = expandedNoteId == note.id
                val dateFmt = remember(note.createdAt) {
                    SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date(note.createdAt))
                }
                val durText = "${note.durationSeconds / 60}m ${note.durationSeconds % 60}s"
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expandedNoteId = if (isExpanded) null else note.id }
                        .testTag("lecture_note_card_${note.id}")
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Surface(
                                    color = TapMindSuccessGreen.copy(alpha = 0.16f),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = "${note.subject} • $durText • $dateFmt",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TapMindSuccessGreen,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = note.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            IconButton(
                                onClick = { pendingDeleteNote = note },
                                modifier = Modifier.testTag("delete_note_${note.id}")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = "Delete note",
                                    tint = TapMindErrorRose
                                )
                            }
                        }

                        AnimatedVisibility(visible = isExpanded) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(
                                    text = note.summaryMarkdown,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val intent = NotesPdfGenerator.buildOpenPdfIntent(context, note.pdfFilePath)
                                    if (intent == null) {
                                        Toast.makeText(context, "PDF फ़ाइल डिवाइस पर नहीं मिली।", Toast.LENGTH_SHORT).show()
                                    } else if (runCatching { context.startActivity(intent) }.isFailure) {
                                        Toast.makeText(context, "PDF खोलने वाला ऐप (PDF Viewer) नहीं मिला।", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("open_pdf_${note.id}"),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                            ) {
                                Icon(Icons.Default.PictureAsPdf, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Open PDF")
                            }
                            OutlinedButton(
                                onClick = {
                                    val intent = NotesPdfGenerator.buildSharePdfIntent(context, note.pdfFilePath, note.title)
                                    if (intent == null) {
                                        Toast.makeText(context, "Share करने के लिए PDF फ़ाइल नहीं मिली।", Toast.LENGTH_SHORT).show()
                                    } else if (runCatching { context.startActivity(intent) }.isFailure) {
                                        Toast.makeText(context, "PDF शेयर नहीं हो सका।", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("share_pdf_${note.id}"),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                            ) {
                                Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Share")
                            }
                            OutlinedButton(
                                onClick = { onReadNoteOnBand(note) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("listen_note_${note.id}"),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Band")
                            }
                        }
                    }
                }
            }
        }
    }
}
