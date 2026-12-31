package com.toothpick.downloader.hybrid

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

enum class YtdlpChannel(val repository: String) {
    STABLE("yt-dlp/yt-dlp"),
    NIGHTLY("yt-dlp/yt-dlp-nightly-builds");

    companion object {
        fun restore(saved: String?, version: String?): YtdlpChannel {
            entries.find { it.name == saved }?.let { return it }
            // Older installations only recorded the release tag, not the channel.
            return if (version?.matches(Regex("""\d{4}\.\d{2}\.\d{2}\.\d{6}""")) == true) NIGHTLY else STABLE
        }
    }
}

internal data class YtdlpRelease(val version: String, val url: String, val size: Long, val sha256: String) {
    companion object {
        fun parse(channel: YtdlpChannel, json: JSONObject): YtdlpRelease {
            val version = json.getString("tag_name")
            require(version.matches(Regex("""\d{4}\.\d{2}\.\d{2}(?:\.\d+)?"""))) { "Invalid yt-dlp version" }
            val assets = json.getJSONArray("assets")
            val binary = (0 until assets.length()).asSequence().map { assets.getJSONObject(it) }
                .singleOrNull { it.optString("name") == "yt-dlp" } ?: error("Missing or ambiguous yt-dlp asset")
            val url = "https://github.com/${channel.repository}/releases/download/$version/yt-dlp"
            require(binary.getString("browser_download_url") == url) { "Unexpected yt-dlp source" }
            val size = binary.getLong("size")
            require(size in 1L..32L * 1024 * 1024) { "Invalid yt-dlp size" }
            val digest = binary.getString("digest")
            require(digest.matches(Regex("sha256:[a-f0-9]{64}"))) { "Missing yt-dlp checksum" }
            return YtdlpRelease(version, url, size, digest.substringAfter(':'))
        }
    }
}

/** Network I/O never holds the engine lock. Only replace the Python archive between executions. */
internal class YtdlpUpdater(private val binary: File) {
    private val users = MutableStateFlow(0)
    private val client by lazy {
        OkHttpClient.Builder()
            .followSslRedirects(false)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    fun <T> runWithBinary(block: () -> T): T {
        synchronized(users) { users.value++ }
        return try {
            block()
        } finally {
            synchronized(users) { users.value-- }
        }
    }

    private fun get(url: String) = client.newCall(Request.Builder().url(url).build()).execute().also {
        if (it.code != 200) {
            it.close()
            error("GitHub HTTP ${it.code}")
        }
    }

    // The engine serializes automatic checks, manual channel changes and 403 recovery.
    suspend fun update(channel: YtdlpChannel, waiting: () -> Unit): Pair<String, Boolean> {
        val release = get("https://api.github.com/repos/${channel.repository}/releases/latest").use {
            YtdlpRelease.parse(channel, JSONObject(checkNotNull(it.body).string()))
        }
        if (matches(release, binary)) return release.version to false
        get(release.url).use { response ->
            stageAndInstall(release, checkNotNull(response.body).byteStream(), waiting)
        }
        return release.version to true
    }

    internal suspend fun stageAndInstall(release: YtdlpRelease, source: InputStream, waiting: () -> Unit) {
        val staged = File(binary.parentFile, "${binary.name}.pending")
        val context = currentCoroutineContext()
        try {
            source.use { input ->
                staged.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var remaining = release.size
                    while (true) {
                        context.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        remaining -= n
                        check(remaining >= 0) { "Oversized yt-dlp download" }
                        output.write(buffer, 0, n)
                    }
                }
            }
            check(matches(release, staged)) { "yt-dlp integrity check failed" }
            if (users.value > 0) waiting()
            while (true) {
                users.first { it == 0 }
                synchronized(users) {
                    // A new inspection may have started after first() returned.
                    if (users.value == 0) {
                        context.ensureActive()
                        Files.move(
                            staged.toPath(), binary.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                        )
                        return
                    }
                }
            }
        } finally {
            staged.delete()
        }
    }

    private fun matches(release: YtdlpRelease, file: File): Boolean {
        if (file.length() != release.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().toByteString().hex() == release.sha256
    }
}
