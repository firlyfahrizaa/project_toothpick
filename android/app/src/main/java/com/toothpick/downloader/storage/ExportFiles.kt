package com.toothpick.downloader.storage

import java.io.File
import java.io.IOException

/** Reserve a unique destination atomically on Android 8/9, where MediaStore has no Downloads API. */
internal fun reserveExport(dir: File, filename: String): File {
    require(filename.isNotBlank() && filename != "." && filename != ".." &&
        '/' !in filename && '\\' !in filename)
    val file = File(dir, filename)
    if (file.createNewFile()) return file
    val extension = file.extension.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
    for (i in 1..9999) {
        val next = File(dir, "${filename.removeSuffix(extension)} ($i)$extension")
        if (next.createNewFile()) return next
    }
    throw IOException("No free filename in Downloads")
}
