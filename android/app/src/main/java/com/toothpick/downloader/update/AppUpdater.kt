package com.toothpick.downloader.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.LocalDate

data class ReleaseInfo(
    val tagName: String,
    val releaseNotes: String,
    val apkUrl: String?,
    val apkName: String?,
    val isNewer: Boolean,
    val apkSizeBytes: Long? = null,
)

enum class ApkInstallOutcome {
    LAUNCHED,
    SIGNATURE_MISMATCH,
    REJECTED,
    FAILED,
}

data class ApkSignatureMismatch(
    val filename: String,
)

object AppUpdater {

    // Default GitHub repository slug (overrideable if forked)
    private const val DEFAULT_REPO = "firlyfahrizaa/project_toothpick"
    private const val PREFS_NAME = "toothpick_updater_prefs"
    private const val KEY_DISMISSED_DATE = "dismissed_update_date"

    fun currentVersionName(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.1.0"
        }.getOrDefault("0.1.0")
    }

    fun todayDateKey(): String = LocalDate.now().toString()

    fun isDismissedToday(context: Context, today: String = todayDateKey()): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_DISMISSED_DATE, null) == today
    }

    fun dismissForToday(context: Context, today: String = todayDateKey()) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_DISMISSED_DATE, today).apply()
    }

    internal fun shouldShowAutoUpdatePrompt(
        dismissedDate: String?,
        today: String,
        release: ReleaseInfo,
    ): Boolean {
        if (dismissedDate == today) return false
        return release.isNewer && !release.apkUrl.isNullOrBlank()
    }

    internal fun formatChangelogForDialog(rawNotes: String): String {
        val cleaned = rawNotes
            .lineSequence()
            .map { line ->
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("### ") -> trimmed.removePrefix("### ").trim()
                    trimmed.startsWith("## ") -> trimmed.removePrefix("## ").trim()
                    trimmed.startsWith("# ") -> trimmed.removePrefix("# ").trim()
                    trimmed.startsWith("- ") -> "• ${trimmed.removePrefix("- ").trim()}"
                    trimmed.startsWith("* ") -> "• ${trimmed.removePrefix("* ").trim()}"
                    else -> trimmed
                }
            }
            .joinToString("\n")
            .replace("**", "")
            .replace("`", "")
            .replace(Regex("""\[([^\]]+)]\([^)]+\)"""), "$1")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
        return cleaned.ifBlank { "Bug fixes, stability improvements, and performance optimizations." }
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
            try {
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
                var apkSize: Long? = null
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url", "").ifBlank { null }
                            apkName = name
                            apkSize = a.optLong("size", 0L).takeIf { it > 0L }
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
                    apkSizeBytes = apkSize,
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    // Rust stages each download in <saveDir>/<jobId>/<filename>, including after resume.
    internal fun isStagedUpdate(updateDir: File, id: String, apk: File): Boolean =
        apk.parentFile == File(updateDir, id)

    internal fun hasMatchingCertDigest(
        installedDigests: Set<String>,
        archiveDigests: Set<String>,
    ): Boolean? {
        if (installedDigests.isEmpty() || archiveDigests.isEmpty()) return null
        return installedDigests == archiveDigests
    }

    @Suppress("DEPRECATION")
    private fun extractSignerSha256Digests(info: PackageInfo?): Set<String> {
        if (info == null) return emptySet()
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            signingInfo.apkContentsSigners
        } else {
            info.signatures
        } ?: return emptySet()

        return sigs.map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    @Suppress("DEPRECATION")
    fun verifyApkSignatureMatchesInstalled(context: Context, apkFile: File): Boolean? {
        if (!apkFile.exists()) return null
        return runCatching {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val installedInfo = pm.getPackageInfo(context.packageName, flags)
            val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return null
            if (archiveInfo.packageName != context.packageName) return null
            val newer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                archiveInfo.longVersionCode > installedInfo.longVersionCode
            } else {
                archiveInfo.versionCode > installedInfo.versionCode
            }
            if (!newer) return null
            hasMatchingCertDigest(
                installedDigests = extractSignerSha256Digests(installedInfo),
                archiveDigests = extractSignerSha256Digests(archiveInfo),
            )
        }.getOrNull()
    }

    fun installApkWithCheck(context: Context, apkFile: File): ApkInstallOutcome {
        when (verifyApkSignatureMatchesInstalled(context, apkFile)) {
            false -> return ApkInstallOutcome.SIGNATURE_MISMATCH
            null -> return ApkInstallOutcome.REJECTED
            true -> Unit
        }
        return if (installApk(context, apkFile)) {
            ApkInstallOutcome.LAUNCHED
        } else {
            ApkInstallOutcome.FAILED
        }
    }

    private fun installApk(context: Context, apkFile: File): Boolean {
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
