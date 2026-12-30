package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.music.MusicPlayerUiState
import com.example.music.MusicRepeatMode
import com.example.music.TapMindMusicPlayerManager
import com.example.music.TapMindMusicTrack
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindErrorRose
import com.example.ui.theme.TapMindIndigo
import com.example.ui.theme.TapMindSuccessGreen
import com.example.ui.theme.TapMindWarningAmber

@Composable
fun MiniMusicPlayerBar(
    musicState: MusicPlayerUiState,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onDownloadCurrent: () -> Unit,
    onOpenLibrary: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    val track = musicState.currentTrack ?: return
    val progress = if (musicState.durationMs > 0L) {
        (musicState.positionMs.toFloat() / musicState.durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val downloadPct = musicState.downloadProgressMap[track.trackId]

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onOpenLibrary)
            .testTag("mini_music_player_bar"),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            1.dp,
            if (musicState.isPlaying) TapMindCyan.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outline
        ),
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 4.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TrackArtworkThumb(
                    artworkUrl = track.artworkUrl,
                    sizeDp = 42,
                    isOffline = track.isOfflineAvailable
                )

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = track.title,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (track.isOfflineAvailable) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = TapMindSuccessGreen.copy(alpha = 0.18f)
                            ) {
                                Text(
                                    text = "Offline",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TapMindSuccessGreen,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        } else if (downloadPct != null) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = TapMindCyan.copy(alpha = 0.18f)
                            ) {
                                Text(
                                    text = "$downloadPct%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TapMindCyan,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }

                    Text(
                        text = buildString {
                            append(track.artist)
                            if (musicState.durationMs > 0L) {
                                append(" • ")
                                append(TapMindMusicPlayerManager.formatDurationMs(musicState.positionMs))
                                append("/")
                                append(TapMindMusicPlayerManager.formatDurationMs(musicState.durationMs))
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (!track.isOfflineAvailable && downloadPct == null) {
                    IconButton(
                        onClick = onDownloadCurrent,
                        modifier = Modifier.testTag("mini_music_download_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.CloudDownload,
                            contentDescription = "Download track offline",
                            tint = TapMindCyan
                        )
                    }
                }

                IconButton(
                    onClick = onTogglePlayPause,
                    modifier = Modifier.testTag("mini_music_play_pause_button")
                ) {
                    if (musicState.isBuffering) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = TapMindCyan
                        )
                    } else {
                        Icon(
                            imageVector = if (musicState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (musicState.isPlaying) "Pause Music" else "Play Music",
                            tint = TapMindCyan
                        )
                    }
                }

                IconButton(
                    onClick = onNext,
                    modifier = Modifier.testTag("mini_music_next_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.SkipNext,
                        contentDescription = "Next Track",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                IconButton(
                    onClick = onStop,
                    modifier = Modifier.testTag("mini_music_stop_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Stop Music",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.5.dp),
                color = TapMindCyan,
                trackColor = MaterialTheme.colorScheme.surface
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MusicLibraryModalSheet(
    musicState: MusicPlayerUiState,
    onDismiss: () -> Unit,
    onSearchOnline: (String) -> Unit,
    onPlayTrack: (TapMindMusicTrack, List<TapMindMusicTrack>) -> Unit,
    onDownloadTrack: (TapMindMusicTrack) -> Unit,
    onDeleteOfflineTrack: (String) -> Unit,
    onSeekTo: (Long) -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onStop: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onImportAudioClick: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var searchInput by remember(musicState.searchQuery) { mutableStateOf(musicState.searchQuery) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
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
                    Surface(
                        shape = CircleShape,
                        color = TapMindCyan.copy(alpha = 0.16f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.LibraryMusic,
                            contentDescription = null,
                            tint = TapMindCyan,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(22.dp)
                        )
                    }
                    Column {
                        Text(
                            text = stringResource(R.string.music_sheet_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.music_sheet_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("music_sheet_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close Music Player"
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Search + Import local audio actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = searchInput,
                    onValueChange = { searchInput = it },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.music_search_hint),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onSearchOnline(searchInput) }),
                    trailingIcon = {
                        IconButton(
                            onClick = { onSearchOnline(searchInput) },
                            modifier = Modifier.testTag("music_search_submit_button")
                        ) {
                            if (musicState.isSearching) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = TapMindCyan
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = "Search Music",
                                    tint = TapMindCyan
                                )
                            }
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("music_search_input")
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = { onSearchOnline(searchInput) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("music_discover_trending_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (searchInput.isBlank()) "Indian Mix" else "Search",
                        maxLines = 1
                    )
                }

                Button(
                    onClick = onImportAudioClick,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TapMindIndigo.copy(alpha = 0.28f),
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("music_import_audio_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.AudioFile,
                        contentDescription = null,
                        tint = TapMindCyan,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.music_import_local_audio),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            val indianChips = listOf(
                Triple("mix", stringResource(R.string.music_chip_indian_mix), ""),
                Triple("bollywood", stringResource(R.string.music_chip_bollywood), "hindi bollywood song"),
                Triple("lofi", stringResource(R.string.music_chip_hindi_lofi), "hindi lofi"),
                Triple("punjabi", stringResource(R.string.music_chip_punjabi), "punjabi song"),
                Triple("bhajan", stringResource(R.string.music_chip_bhajan), "hindi bhajan aarti"),
                Triple("sufi", stringResource(R.string.music_chip_sufi), "hindi ghazal sufi"),
                Triple("classical", stringResource(R.string.music_chip_classical), "indian classical sitar flute")
            )
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("music_indian_genre_chips"),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(indianChips, key = { it.first }) { (chipId, label, chipQuery) ->
                    val selected = musicState.searchQuery.equals(chipQuery, ignoreCase = true)
                    FilterChip(
                        selected = selected,
                        onClick = {
                            searchInput = chipQuery
                            onSearchOnline(chipQuery)
                        },
                        label = {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = TapMindCyan.copy(alpha = 0.2f),
                            selectedLabelColor = TapMindCyan
                        ),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("music_indian_chip_$chipId")
                    )
                }
            }

            if (musicState.statusNotice.isNotBlank() || musicState.errorMessage.isNotBlank()) {
                val isErr = musicState.errorMessage.isNotBlank()
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = (if (isErr) TapMindErrorRose else TapMindCyan).copy(alpha = 0.12f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (isErr) musicState.errorMessage else musicState.statusNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isErr) TapMindErrorRose else TapMindCyan,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                    )
                }
            }

            // Full Player Controls Card when a track is loaded
            val activeTrack = musicState.currentTrack
            if (activeTrack != null) {
                Spacer(modifier = Modifier.height(10.dp))
                NowPlayingFullCard(
                    musicState = musicState,
                    track = activeTrack,
                    onSeekTo = onSeekTo,
                    onTogglePlayPause = onTogglePlayPause,
                    onNext = onNext,
                    onPrevious = onPrevious,
                    onStop = onStop,
                    onToggleShuffle = onToggleShuffle,
                    onCycleRepeat = onCycleRepeat,
                    onDownloadTrack = { onDownloadTrack(activeTrack) }
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(320.dp),
                contentPadding = PaddingValues(vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Offline Library Section
                item(key = "offline_header") {
                    Text(
                        text = "${stringResource(R.string.music_offline_library_header)} (${musicState.offlineTracks.size})",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = TapMindSuccessGreen
                    )
                }
                if (musicState.offlineTracks.isEmpty()) {
                    item(key = "offline_empty") {
                        Text(
                            text = stringResource(R.string.music_no_offline_tracks),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                } else {
                    items(musicState.offlineTracks, key = { "offline_${it.trackId}" }) { item ->
                        MusicTrackListRow(
                            track = item,
                            isCurrent = activeTrack?.trackId == item.trackId,
                            isPlayingCurrent = activeTrack?.trackId == item.trackId && musicState.isPlaying,
                            downloadPct = musicState.downloadProgressMap[item.trackId],
                            onPlayClick = { onPlayTrack(item, musicState.offlineTracks) },
                            onDownloadClick = { },
                            onDeleteOfflineClick = { onDeleteOfflineTrack(item.trackId) }
                        )
                    }
                }

                // Online Discovery Results Section
                val onlineOnly = musicState.searchResults.filterNot { res ->
                    musicState.offlineTracks.any { off -> off.trackId == res.trackId }
                }
                if (onlineOnly.isNotEmpty()) {
                    item(key = "online_header") {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "${stringResource(R.string.music_online_results_header)} (${onlineOnly.size})",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = TapMindCyan
                        )
                    }
                    items(onlineOnly, key = { "online_${it.trackId}" }) { item ->
                        MusicTrackListRow(
                            track = item,
                            isCurrent = activeTrack?.trackId == item.trackId,
                            isPlayingCurrent = activeTrack?.trackId == item.trackId && musicState.isPlaying,
                            downloadPct = musicState.downloadProgressMap[item.trackId],
                            onPlayClick = { onPlayTrack(item, musicState.searchResults) },
                            onDownloadClick = { onDownloadTrack(item) },
                            onDeleteOfflineClick = null
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NowPlayingFullCard(
    musicState: MusicPlayerUiState,
    track: TapMindMusicTrack,
    onSeekTo: (Long) -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onStop: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onDownloadTrack: () -> Unit
) {
    val totalMs = musicState.durationMs.coerceAtLeast(1L)
    var isDraggingSlider by remember { mutableStateOf(false) }
    var sliderDragValue by remember { mutableFloatStateOf(0f) }
    val displayPos = if (isDraggingSlider) {
        (sliderDragValue * totalMs).toLong()
    } else {
        musicState.positionMs.coerceIn(0L, totalMs)
    }
    val sliderPos = if (isDraggingSlider) {
        sliderDragValue
    } else {
        (musicState.positionMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
    }
    val dlPct = musicState.downloadProgressMap[track.trackId]

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TrackArtworkThumb(
                    artworkUrl = track.artworkUrl,
                    sizeDp = 50,
                    isOffline = track.isOfflineAvailable
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = track.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${track.artist} • ${track.sourceProvider}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (!track.isOfflineAvailable) {
                    IconButton(
                        onClick = onDownloadTrack,
                        enabled = dlPct == null,
                        modifier = Modifier.testTag("full_player_download_button")
                    ) {
                        if (dlPct != null) {
                            CircularProgressIndicator(
                                progress = { dlPct / 100f },
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.dp,
                                color = TapMindCyan
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.CloudDownload,
                                contentDescription = "Save Offline",
                                tint = TapMindCyan
                            )
                        }
                    }
                } else {
                    Icon(
                        imageVector = Icons.Default.OfflinePin,
                        contentDescription = "Offline Available",
                        tint = TapMindSuccessGreen,
                        modifier = Modifier.padding(horizontal = 8.dp)
                    )
                }
            }

            Slider(
                value = sliderPos,
                onValueChange = { newVal ->
                    isDraggingSlider = true
                    sliderDragValue = newVal
                },
                onValueChangeFinished = {
                    onSeekTo((sliderDragValue * totalMs).toLong())
                    isDraggingSlider = false
                },
                colors = SliderDefaults.colors(
                    thumbColor = TapMindCyan,
                    activeTrackColor = TapMindCyan
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("full_player_seek_slider")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = TapMindMusicPlayerManager.formatDurationMs(displayPos),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = TapMindMusicPlayerManager.formatDurationMs(totalMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onToggleShuffle,
                    modifier = Modifier.testTag("player_shuffle_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Shuffle,
                        contentDescription = "Toggle Shuffle",
                        tint = if (musicState.shuffleEnabled) TapMindCyan else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onPrevious,
                    modifier = Modifier.testTag("player_previous_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.SkipPrevious,
                        contentDescription = "Previous Track"
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = TapMindCyan,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onTogglePlayPause)
                        .testTag("player_play_pause_button")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (musicState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (musicState.isPlaying) "Pause" else "Play",
                            tint = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
                IconButton(
                    onClick = onNext,
                    modifier = Modifier.testTag("player_next_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.SkipNext,
                        contentDescription = "Next Track"
                    )
                }
                IconButton(
                    onClick = onCycleRepeat,
                    modifier = Modifier.testTag("player_repeat_button")
                ) {
                    Icon(
                        imageVector = if (musicState.repeatMode == MusicRepeatMode.ONE) {
                            Icons.Default.RepeatOne
                        } else {
                            Icons.Default.Repeat
                        },
                        contentDescription = "Cycle Repeat Mode",
                        tint = if (musicState.repeatMode != MusicRepeatMode.OFF) {
                            TapMindCyan
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                IconButton(
                    onClick = onStop,
                    modifier = Modifier.testTag("player_stop_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Stop,
                        contentDescription = "Stop Music",
                        tint = TapMindWarningAmber
                    )
                }
            }
        }
    }
}

@Composable
private fun MusicTrackListRow(
    track: TapMindMusicTrack,
    isCurrent: Boolean,
    isPlayingCurrent: Boolean,
    downloadPct: Int?,
    onPlayClick: () -> Unit,
    onDownloadClick: () -> Unit,
    onDeleteOfflineClick: (() -> Unit)?
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isCurrent) TapMindCyan.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant,
        border = if (isCurrent) BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.5f)) else null,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onPlayClick)
            .testTag("music_track_row_${track.trackId}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            TrackArtworkThumb(
                artworkUrl = track.artworkUrl,
                sizeDp = 42,
                isOffline = track.isOfflineAvailable
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold,
                    color = if (isCurrent) TapMindCyan else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(track.artist)
                        if (track.durationSec > 0) {
                            append(" • ")
                            append(TapMindMusicPlayerManager.formatDurationMs(track.durationSec * 1000L))
                        }
                        if (track.isOfflineAvailable) {
                            append(" • Offline")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (isPlayingCurrent) {
                Icon(
                    imageVector = Icons.Default.MusicNote,
                    contentDescription = "Currently Playing",
                    tint = TapMindCyan,
                    modifier = Modifier.size(18.dp)
                )
            }

            if (!track.isOfflineAvailable) {
                IconButton(
                    onClick = onDownloadClick,
                    enabled = downloadPct == null,
                    modifier = Modifier.testTag("download_track_button_${track.trackId}")
                ) {
                    if (downloadPct != null) {
                        CircularProgressIndicator(
                            progress = { downloadPct / 100f },
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = TapMindCyan
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.CloudDownload,
                            contentDescription = "Download offline",
                            tint = TapMindCyan
                        )
                    }
                }
            } else if (onDeleteOfflineClick != null) {
                IconButton(
                    onClick = onDeleteOfflineClick,
                    modifier = Modifier.testTag("delete_offline_track_button_${track.trackId}")
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = "Delete offline track",
                        tint = TapMindErrorRose
                    )
                }
            }
        }
    }
}

@Composable
private fun TrackArtworkThumb(
    artworkUrl: String,
    sizeDp: Int,
    isOffline: Boolean
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (isOffline) TapMindSuccessGreen.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier.size(sizeDp.dp)
    ) {
        if (artworkUrl.startsWith("http")) {
            AsyncImage(
                model = artworkUrl,
                contentDescription = "Track Artwork",
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(sizeDp.dp)
            )
        } else {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.background(TapMindIndigo.copy(alpha = 0.25f))
            ) {
                Icon(
                    imageVector = Icons.Default.MusicNote,
                    contentDescription = "Track Artwork",
                    tint = TapMindCyan,
                    modifier = Modifier.size((sizeDp / 2).dp)
                )
            }
        }
    }
}
