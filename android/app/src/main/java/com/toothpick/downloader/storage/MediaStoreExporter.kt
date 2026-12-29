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
        sourceFile: File,
        filename: String,
        mimeType: String?,
        category: MediaCategory,
    ): Uri? {
        if (!sourceFile.exists()) return null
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
                resolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { input ->
                        input.copyTo(out, bufferSize = 256 * 1024)
                    }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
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
            val target = File(dir, filename)
            sourceFile.copyTo(target, overwrite = true)
            Uri.fromFile(target)
        }
    }

    fun deleteExportedFile(
        context: Context,
        filename: String,
        category: MediaCategory,
    ) {
        if (filename.isBlank()) return
        val relSubFolder = subFolderFor(category)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val resolver = context.contentResolver
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$relSubFolder/"
                resolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} = ?",
                    arrayOf(filename, relPath),
                )
            }
        } else {
            runCatching {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    relSubFolder,
                )
                val target = File(dir, filename)
                if (target.exists()) target.delete()
            }
        }
    }

    fun openFile(context: Context, filePath: String, mimeType: String?) {
        val file = File(filePath)
        if (!file.exists()) return
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(Intent.createChooser(intent, filename(filePath))) }
    }

    fun shareFile(context: Context, filePath: String, mimeType: String?) {
        val file = File(filePath)
        if (!file.exists()) return
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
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
