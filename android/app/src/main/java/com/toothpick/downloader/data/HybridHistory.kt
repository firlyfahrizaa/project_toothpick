package com.toothpick.downloader.data

import android.util.AtomicFile
import uniffi.toothpick_core.DownloadItem
import uniffi.toothpick_core.DownloadStatus
import uniffi.toothpick_core.MediaCategory
import java.io.File
import java.io.FileNotFoundException
import java.util.Properties

/** One IO collector owns this file. Never persist source URLs, raw engine errors or request data. */
internal class HybridHistory(private val directory: File) {
    private val file = AtomicFile(File(directory, "history.properties"))

    fun load(): List<DownloadItem> {
        val records = Properties()
        try {
            file.openRead().use { records.load(it) }
        } catch (_: FileNotFoundException) {
            return emptyList()
        }
        return decodeHistory(records, directory)
    }

    fun save(items: List<DownloadItem>) {
        val output = file.startWrite()
        try {
            encodeHistory(items).store(output, null)
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }
}

internal fun encodeHistory(items: List<DownloadItem>) = Properties().apply {
    for (item in items) {
        val id = item.id
        setProperty("$id.name", item.filename)
        setProperty("$id.category", item.category.name)
        item.mimeType?.let { setProperty("$id.mime", it) }
        setProperty("$id.status", item.status.name)
        setProperty("$id.bytes", item.downloadedBytes.toString())
        item.totalBytes?.let { setProperty("$id.total", it.toString()) }
        setProperty("$id.created", item.createdAtMs.toString())
        setProperty("$id.updated", item.updatedAtMs.toString())
    }
}

private val jobKey = Regex("(ytdlp|livephoto)_[0-9a-f-]{36}\\.name")

internal fun decodeHistory(records: Properties, directory: File): List<DownloadItem> =
    records.stringPropertyNames().filter(jobKey::matches).mapNotNull { key ->
        // A malformed row should not prevent recovery of the remaining library.
        runCatching {
            val id = key.removeSuffix(".name")
            val dir = File(directory, id)
            val name = records.getProperty(key)
            val saved = DownloadStatus.valueOf(records.getProperty("$id.status"))
            val completed = saved == DownloadStatus.COMPLETED
            if (completed) require(name.isNotBlank() && name != "." && name != ".." &&
                '/' !in name && '\\' !in name)
            val path = if (completed) File(dir, name) else dir
            val status = when {
                completed && path.isFile -> DownloadStatus.COMPLETED
                saved == DownloadStatus.CANCELLED -> DownloadStatus.CANCELLED
                else -> DownloadStatus.FAILED
            }
            DownloadItem(
                id = id, url = "", filename = name, mimeType = records.getProperty("$id.mime"),
                category = MediaCategory.valueOf(records.getProperty("$id.category")),
                savePath = path.absolutePath, status = status,
                downloadedBytes = records.getProperty("$id.bytes").toULong(),
                totalBytes = records.getProperty("$id.total")?.toULongOrNull(),
                speedBps = 0uL, activeSegments = 0u,
                errorMessage = when {
                    status != DownloadStatus.FAILED -> null
                    completed -> "Local file missing. Check Downloads."
                    else -> "Download did not finish. Check the link again to restart."
                },
                createdAtMs = records.getProperty("$id.created").toLong(),
                updatedAtMs = records.getProperty("$id.updated").toLong(),
            )
        }.getOrNull()
    }
