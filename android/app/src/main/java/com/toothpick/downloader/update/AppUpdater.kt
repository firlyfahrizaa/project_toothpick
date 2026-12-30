package com.toothpick.downloader.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val tagName: String,
    val releaseNotes: String,
    val apkUrl: String?,
    val apkName: String?,
    val isNewer: Boolean,
)

object AppUpdater {

    // Default GitHub repository slug (overrideable if forked)
    private const val DEFAULT_REPO = "firlyfahrizaa/project_toothpick"

    fun currentVersionName(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.1.0"
        }.getOrDefault("0.1.0")
    }

    suspend fun checkLatestRelease(
        context: Context,
        repoSlug: String = DEFAULT_REPO,
    ): Result<ReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL("https://api.github.com/repos/$repoSlug/releases/latest")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Toothpick-Android/${currentVersionName(context)}")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GitHub API returned HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            val notes = json.optString("body", "").trim()
            val assets = json.optJSONArray("assets")
            var apkUrl: String? = null
            var apkName: String? = null
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url", "").ifBlank { null }
                        apkName = name
                        break
                    }
                }
            }
            val current = currentVersionName(context)
            ReleaseInfo(
                tagName = tag.ifBlank { current },
                releaseNotes = notes,
                apkUrl = apkUrl,
                apkName = apkName,
                isNewer = isRemoteNewer(current, tag),
            )
        }
    }

    fun installApk(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) return false
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    internal fun isRemoteNewer(current: String, remote: String): Boolean {
        val curParts = current.removePrefix("v").split('.').mapNotNull { it.toIntOrNull() }
        val remParts = remote.removePrefix("v").split('.').mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(curParts.size, remParts.size)
        for (i in 0 until maxLen) {
            val c = curParts.getOrElse(i) { 0 }
            val r = remParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }
}
