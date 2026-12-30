package com.toothpick.downloader.storage

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import uniffi.toothpick_core.MediaCategory
import java.io.File

object MediaStoreExporter {

    private fun subFolderFor(category: MediaCategory): String = when (category) {
        MediaCategory.VIDEO -> "Toothpick/Video"
        MediaCategory.AUDIO -> "Toothpick/Audio"
        MediaCategory.PHOTO -> "Toothpick/Photo"
        MediaCategory.FILE -> "Toothpick/Files"
    }

    fun exportToPublicDownloads(
        context: Context,
        jobId: String,
        sourceFile: File,
        filename: String,
        mimeType: String?,
        category: MediaCategory,
    ): Uri? = runCatching {
        val uri = export(context, sourceFile, filename, mimeType, category) ?: return null
        val index = context.getSharedPreferences("download_exports", Context.MODE_PRIVATE)
        val entries = index.getStringSet(jobId, null).orEmpty() + uri.toString()
        if (!index.edit().putStringSet(jobId, entries).commit()) {
            deleteUri(context, uri)
            return null
        }
        uri
    }.getOrNull()

    private fun export(
        context: Context,
        sourceFile: File,
        filename: String,
        mimeType: String?,
        category: MediaCategory,
    ): Uri? {
        if (!sourceFile.isFile || filename != File(filename).name) return null
        val resolvedMime = mimeType ?: "application/octet-stream"
        val relSubFolder = subFolderFor(category)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/$relSubFolder",
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            try {
                checkNotNull(resolver.openOutputStream(uri)).use { out ->
                    sourceFile.inputStream().use { input ->
                        check(input.copyTo(out, bufferSize = 256 * 1024) == sourceFile.length())
                    }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                check(resolver.update(uri, values, null, null) == 1)
                uri
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
                null
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                relSubFolder,
            )
            dir.mkdirs()
            val target = reserveExport(dir, filename)
            try {
                sourceFile.inputStream().use { input ->
                    target.outputStream().use { check(input.copyTo(it) == sourceFile.length()) }
                }
                Uri.fromFile(target)
            } catch (e: Exception) {
                target.delete()
                throw e
            }
        }
    }

    // Never guess by display name: another download may have the same title.
    fun forgetExports(context: Context, jobId: String, deleteFile: Boolean): Boolean {
        val index = context.getSharedPreferences("download_exports", Context.MODE_PRIVATE)
        val entries = index.getStringSet(jobId, null).orEmpty()
        val failed = if (!deleteFile) emptySet() else entries.filterNotTo(mutableSetOf()) {
            runCatching { deleteUri(context, Uri.parse(it)) }.getOrDefault(false)
        }
        val edit = index.edit()
        if (failed.isEmpty()) edit.remove(jobId) else edit.putStringSet(jobId, failed)
        return edit.commit() && failed.isEmpty()
    }

    private fun deleteUri(context: Context, uri: Uri): Boolean = when (uri.scheme) {
        "content" -> context.contentResolver.delete(uri, null, null) > 0
        "file" -> uri.path?.let { File(it) }?.let { !it.exists() || it.delete() } == true
        else -> false
    }

    fun openFile(context: Context, filePath: String, mimeType: String?) {
        val file = File(filePath)
        if (!file.isFile) return
        val uri = runCatching { FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        ) }.getOrNull() ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(Intent.createChooser(intent, filename(filePath))) }
    }

    fun shareFile(context: Context, filePath: String, mimeType: String?) {
        val file = File(filePath)
        if (!file.isFile) return
        val uri = runCatching { FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        ) }.getOrNull() ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType ?: "*/*"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, filename(filePath)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(chooser) }
    }

    private fun filename(path: String): String = File(path).name
}
