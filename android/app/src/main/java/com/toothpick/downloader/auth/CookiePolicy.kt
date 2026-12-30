package com.toothpick.downloader.auth

import java.net.URI

/** Only send account cookies to HTTPS destinations within the stored cookie scope. */
internal fun scopedCookieHeader(
    netscape: String,
    url: String,
    nowSeconds: Long = System.currentTimeMillis() / 1000,
): String? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true)) return null
    val host = uri.host?.lowercase() ?: return null
    val path = uri.rawPath.orEmpty().ifEmpty { "/" }
    return netscape.lineSequence().mapNotNull { row ->
        val line = row.removePrefix("#HttpOnly_")
        if (line.startsWith('#')) return@mapNotNull null
        val fields = line.split('\t')
        if (fields.size != 7) return@mapNotNull null
        val domain = fields[0].removePrefix(".").lowercase()
        if (domain.isBlank() || (host != domain &&
                !(fields[1].equals("TRUE", true) && host.endsWith(".$domain")))) return@mapNotNull null
        val scope = fields[2]
        if (!scope.startsWith('/') || (path != scope &&
                !path.startsWith(if (scope.endsWith('/')) scope else "$scope/"))) return@mapNotNull null
        val expires = fields[4].toLongOrNull() ?: return@mapNotNull null
        if (expires != 0L && expires <= nowSeconds) return@mapNotNull null
        val name = fields[5]
        val value = fields[6]
        if (name.isBlank() || '=' in name || (name + value).any { it.isISOControl() || it == ';' }) {
            return@mapNotNull null
        }
        scope.length to "$name=$value"
    }.sortedByDescending { it.first }.joinToString("; ") { it.second }.ifEmpty { null }
}
