package com.toothpick.downloader.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.toothpick_core.HttpHeader
import java.net.HttpURLConnection
import java.net.URL

data class PreviewPayload(
    val title: String,
    val imageUrls: List<String>,
    val videoUrl: String? = null,
    val headers: List<HttpHeader> = emptyList(),
)

private const val PREVIEW_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

private val previewBitmapCache = LruCache<String, ImageBitmap>(16)

@Composable
private fun rememberRemoteBitmap(url: String?, headers: List<HttpHeader>): Pair<ImageBitmap?, Boolean> {
    if (url.isNullOrBlank()) return null to false
    val cached = previewBitmapCache.get(url)
    if (cached != null) return cached to false

    val state by produceState<Pair<ImageBitmap?, Boolean>>(initialValue = null to true, key1 = url) {
        val loaded = withContext(Dispatchers.IO) { fetchBitmap(url, headers) }
        if (loaded != null) previewBitmapCache.put(url, loaded)
        value = loaded to false
    }
    return state
}

private fun fetchBitmap(rawUrl: String, headers: List<HttpHeader>): ImageBitmap? {
    return runCatching {
        val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            readTimeout = 8_000
            instanceFollowRedirects = true
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36",
            )
            headers.forEach { setRequestProperty(it.name, it.value) }
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return@runCatching null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (maxDim / sample > 1280) sample *= 2

            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

@Composable
fun MediaPreviewBanner(
    thumbnailUrl: String?,
    hasPlayableVideo: Boolean,
    photoCount: Int,
    headers: List<HttpHeader> = emptyList(),
    onOpenPreview: () -> Unit,
) {
    val (bitmap, loading) = rememberRemoteBitmap(thumbnailUrl, headers)
    if (thumbnailUrl.isNullOrBlank() && !hasPlayableVideo) return

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(180.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onOpenPreview),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = "Content preview",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (loading) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
        }

        // Play or Preview pill overlay
        Surface(
            shape = CircleShape,
            color = Color.Black.copy(alpha = 0.62f),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (hasPlayableVideo) Icons.Rounded.PlayArrow else Icons.Rounded.Visibility,
                    contentDescription = "Preview",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = when {
                        hasPlayableVideo -> "Preview Video"
                        photoCount > 1 -> "Preview ($photoCount Photos)"
                        else -> "Preview"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
fun MediaPreviewDialog(
    payload: PreviewPayload,
    onDismiss: () -> Unit,
) {
    var index by remember(payload) { mutableIntStateOf(0) }
    val safeIndex = index.coerceIn(0, (payload.imageUrls.size - 1).coerceAtLeast(0))
    val currentImage = payload.imageUrls.getOrNull(safeIndex)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = Color.Black,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = payload.title,
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (payload.videoUrl == null && payload.imageUrls.size > 1) {
                        Text(
                            text = "${safeIndex + 1} / ${payload.imageUrls.size}",
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close preview", tint = Color.White)
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!payload.videoUrl.isNullOrBlank()) {
                        SmoothVideoPlayer(
                            videoUrl = payload.videoUrl,
                            headers = payload.headers,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (currentImage != null) {
                        val (bitmap, loading) = rememberRemoteBitmap(currentImage, payload.headers)
                        when {
                            bitmap != null -> Image(
                                bitmap = bitmap,
                                contentDescription = payload.title,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                            loading -> CircularProgressIndicator(color = Color.White)
                            else -> Text("Preview unavailable", color = Color.White.copy(alpha = 0.7f))
                        }
                    } else {
                        Text("Preview unavailable", color = Color.White.copy(alpha = 0.7f))
                    }
                }

                if (payload.videoUrl == null && payload.imageUrls.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            onClick = { if (safeIndex > 0) index = safeIndex - 1 },
                            enabled = safeIndex > 0,
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Previous",
                                tint = if (safeIndex > 0) Color.White else Color.Gray,
                            )
                        }
                        Text(
                            text = "Photo ${safeIndex + 1} of ${payload.imageUrls.size}",
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                        )
                        IconButton(
                            onClick = { if (safeIndex < payload.imageUrls.lastIndex) index = safeIndex + 1 },
                            enabled = safeIndex < payload.imageUrls.lastIndex,
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.ArrowForward,
                                contentDescription = "Next",
                                tint = if (safeIndex < payload.imageUrls.lastIndex) Color.White else Color.Gray,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun SmoothVideoPlayer(
    videoUrl: String,
    headers: List<HttpHeader>,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var isBuffering by remember(videoUrl) { mutableStateOf(true) }
    var errorText by remember(videoUrl) { mutableStateOf<String?>(null) }

    val exoPlayer = remember(videoUrl, headers) {
        val ua = headers.firstOrNull { it.name.equals("User-Agent", ignoreCase = true) }?.value
            ?: PREVIEW_USER_AGENT
        val extraHeaders = headers
            .filterNot { it.name.equals("User-Agent", ignoreCase = true) }
            .associate { it.name to it.value }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
            .apply {
                if (extraHeaders.isNotEmpty()) {
                    setDefaultRequestProperties(extraHeaders)
                }
            }
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()
            .apply {
                repeatMode = Player.REPEAT_MODE_ONE
                playWhenReady = true
                setMediaItem(MediaItem.fromUri(videoUrl))
                prepare()
            }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                errorText = "Playback failed (${error.errorCodeName})"
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = true
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
            },
            update = { view ->
                if (view.player !== exoPlayer) {
                    view.player = exoPlayer
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        if (isBuffering && errorText == null) {
            CircularProgressIndicator(color = Color.White)
        }
        errorText?.let { msg ->
            Text(text = msg, color = Color.White.copy(alpha = 0.85f))
        }
    }
}
