package com.toothpick.downloader

import android.app.Application
import com.toothpick.downloader.data.DownloadRepository

class ToothpickApp : Application() {
    lateinit var repository: DownloadRepository
        private set

    override fun onCreate() {
        super.onCreate()
        repository = DownloadRepository(this)
        repository.prewarmYtdlp()
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return "%.1f MB".format(mb)
    return "%.2f GB".format(mb / 1024.0)
}

fun formatSpeed(bps: Long): String = "${formatBytes(bps)}/s"
