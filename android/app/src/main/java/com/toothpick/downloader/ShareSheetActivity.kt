package com.toothpick.downloader

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.toothpick.downloader.data.DownloadRepository
import com.toothpick.downloader.data.HybridInspection
import com.toothpick.downloader.hybrid.YtdlpFormatOption
import com.toothpick.downloader.ui.theme.ToothpickTheme
import uniffi.toothpick_core.MediaAsset

class ShareSheetActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val sharedText = when {
            intent?.action == Intent.ACTION_SEND && intent.type == "text/plain" ->
                intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            intent?.action == Intent.ACTION_VIEW && intent.data != null ->
                intent.data.toString()
            else -> ""
        }
        val url = Regex("(https?://|magnet:\\?)\\S+").find(sharedText)?.value ?: sharedText.trim()
        if (url.isBlank()) {
            finish()
            return
        }

        val repository = (application as ToothpickApp).repository

        setContent {
            ToothpickTheme {
                QuickShareBottomSheet(
                    url = url,
                    repository = repository,
                    onDismiss = { finish() },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickShareBottomSheet(
    url: String,
    repository: DownloadRepository,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var loading by remember { mutableStateOf(true) }
    var inspection by remember(url) { mutableStateOf<HybridInspection?>(null) }
    var activeAccountId by remember(url) { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val selectedIds = remember { mutableStateListOf<String>() }
    var ytdlpAudioMode by remember { mutableStateOf(false) }
    var selectedYtdlpOption by remember { mutableStateOf<YtdlpFormatOption?>(null) }
    var includeSubtitles by remember { mutableStateOf(false) }
    var allowPlaylist by remember { mutableStateOf(false) }

    LaunchedEffect(url) {
        loading = true
        errorMsg = null
        repository.inspectHybridWithAccount(url)
            .onSuccess { (res, accountId) ->
                activeAccountId = accountId
                inspection = res
                when (res) {
                    is HybridInspection.Native -> {
                        selectedIds.clear()
                        val items = res.media.items
                        if (items.isNotEmpty()) {
                            val allPhotos = items.all { !it.isAudioOnly && it.mimeType?.startsWith("image/") == true }
                            if (allPhotos) selectedIds.addAll(items.map { it.id }) else selectedIds.add(items.first().id)
                        }
                    }
                    is HybridInspection.Ytdlp -> {
                        selectedYtdlpOption = res.info.options.firstOrNull()
                    }
                    is HybridInspection.Torrent -> {
                        selectedIds.clear()
                        selectedIds.addAll(res.info.files.map { it.index.toString() })
                    }
                }
            }
            .onFailure { err ->
                errorMsg = err.message ?: "Inspection failed"
            }
        loading = false
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (loading) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(vertical = 16.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                    Column {
                        Text(
                            text = "Inspecting link...",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = url,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                when (val result = inspection) {
                    is HybridInspection.Native -> {
                        val media = result.media
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AssistChip(onClick = {}, label = { Text(media.platform.name) })
                            if (!media.author.isNullOrBlank()) {
                                Text(
                                    text = media.author!!,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        Text(
                            text = media.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )

                        if (media.items.size > 1) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${media.items.size} formats / items",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                TextButton(onClick = {
                                    if (selectedIds.size == media.items.size) {
                                        selectedIds.clear()
                                    } else {
                                        selectedIds.clear()
                                        selectedIds.addAll(media.items.map { it.id })
                                    }
                                }) {
                                    Text(if (selectedIds.size == media.items.size) "Clear All" else "Select All")
                                }
                            }
                        }

                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().height((media.items.size.coerceAtMost(4) * 62).dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(media.items, key = { it.id }) { asset ->
                                AssetOptionRow(
                                    asset = asset,
                                    checked = asset.id in selectedIds,
                                    onToggle = {
                                        if (asset.id in selectedIds) selectedIds.remove(asset.id) else selectedIds.add(asset.id)
                                    },
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    repository.enqueueAssets(listOf(media.items.first()), activeAccountId)
                                    onDismiss()
                                },
                                modifier = Modifier.height(48.dp),
                            ) { Text("1-Tap Best") }
                            Button(
                                onClick = {
                                    repository.enqueueAssets(media.items.filter { it.id in selectedIds }, activeAccountId)
                                    onDismiss()
                                },
                                enabled = selectedIds.isNotEmpty(),
                                modifier = Modifier.weight(1f).height(48.dp),
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Download (${selectedIds.size})")
                            }
                        }
                    }

                    is HybridInspection.Ytdlp -> {
                        val info = result.info
                        val videoOpts = info.options.filter { !it.isAudioOnly }
                        val audioOpts = info.options.filter { it.isAudioOnly }
                        val visibleOpts = if (ytdlpAudioMode) audioOpts else videoOpts

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AssistChip(onClick = {}, label = { Text(info.platformLabel, maxLines = 1, softWrap = false) })
                            if (!info.uploader.isNullOrBlank()) {
                                Text(
                                    text = info.uploader,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Text(
                            text = info.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = !ytdlpAudioMode,
                                onClick = {
                                    ytdlpAudioMode = false
                                    selectedYtdlpOption = videoOpts.firstOrNull()
                                },
                                label = { Text("Video (MP4)", maxLines = 1, softWrap = false) },
                            )
                            FilterChip(
                                selected = ytdlpAudioMode,
                                onClick = {
                                    ytdlpAudioMode = true
                                    selectedYtdlpOption = audioOpts.firstOrNull()
                                },
                                label = { Text("Audio (MP3)", maxLines = 1, softWrap = false) },
                            )
                        }

                        if (!ytdlpAudioMode && (info.hasSubtitles || info.isPlaylist)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (info.hasSubtitles) {
                                    FilterChip(
                                        selected = includeSubtitles,
                                        onClick = { includeSubtitles = !includeSubtitles },
                                        label = { Text("Embed Subtitles", maxLines = 1, softWrap = false) },
                                    )
                                }
                                if (info.isPlaylist) {
                                    FilterChip(
                                        selected = allowPlaylist,
                                        onClick = { allowPlaylist = !allowPlaylist },
                                        label = { Text("Full Playlist (${info.playlistCount})", maxLines = 1, softWrap = false) },
                                    )
                                }
                            }
                        }

                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().height((visibleOpts.size.coerceAtMost(4) * 56).dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(visibleOpts, key = { it.id }) { opt ->
                                val selected = selectedYtdlpOption?.id == opt.id
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    },
                                    onClick = { selectedYtdlpOption = opt },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        RadioButton(selected = selected, onClick = { selectedYtdlpOption = opt })
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = opt.label,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    info.options.firstOrNull()?.let { best ->
                                        repository.enqueueYtdlp(info, best, includeSubtitles, allowPlaylist, accountId = activeAccountId)
                                    }
                                    onDismiss()
                                },
                                modifier = Modifier.height(48.dp),
                            ) { Text("1-Tap Best") }
                            Button(
                                onClick = {
                                    selectedYtdlpOption?.let { chosen ->
                                        repository.enqueueYtdlp(info, chosen, includeSubtitles, allowPlaylist, accountId = activeAccountId)
                                    }
                                    onDismiss()
                                },
                                enabled = selectedYtdlpOption != null,
                                modifier = Modifier.weight(1f).height(48.dp),
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Download")
                            }
                        }
                    }

                    is HybridInspection.Torrent -> {
                        val info = result.info
                        AssistChip(onClick = {}, label = { Text("BitTorrent · No-Seed") })
                        Text(
                            text = info.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${info.files.size} file(s) · ${formatBytes(info.totalBytes.toLong())} · Upload disabled",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().height((info.files.size.coerceAtMost(4) * 56).dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(info.files, key = { it.index.toInt() }) { f ->
                                val key = f.index.toString()
                                val checked = key in selectedIds
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (checked) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    },
                                    onClick = {
                                        if (checked) selectedIds.remove(key) else selectedIds.add(key)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = {
                                                if (checked) selectedIds.remove(key) else selectedIds.add(key)
                                            },
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = f.path,
                                                style = MaterialTheme.typography.labelLarge,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = formatBytes(f.sizeBytes.toLong()),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Button(
                            onClick = {
                                val indices = selectedIds.mapNotNull { it.toUIntOrNull() }
                                repository.enqueueTorrent(info.source, indices, info.name)
                                onDismiss()
                            },
                            enabled = selectedIds.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Download (${selectedIds.size}) · No-Seed")
                        }
                    }

                    null -> {
                        Text(
                            text = errorMsg ?: "Unable to inspect link",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(onClick = onDismiss) { Text("Close") }
                            Spacer(Modifier.width(8.dp))
                            Button(onClick = {
                                repository.enqueue(url)
                                onDismiss()
                            }) { Text("Download Direct") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AssetOptionRow(
    asset: MediaAsset,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (checked) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        onClick = onToggle,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = checked, onCheckedChange = { onToggle() })
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = asset.qualityLabel,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = asset.filename,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
