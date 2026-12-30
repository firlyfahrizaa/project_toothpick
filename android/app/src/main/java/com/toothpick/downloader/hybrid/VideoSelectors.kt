package com.toothpick.downloader.hybrid

/** The quality picker and manifest parser bucket portrait videos by width, landscape by height. */
internal fun videoSelector(
    height: Int?,
    fpsTier: Int = 0,
    preferStandard: Boolean = false,
): String {
    if (height == null) return "bv*+ba/b"
    require(height > 0)
    val dimensions = listOf("height", "width")
    return buildList {
        // Try both orientations at the requested size before accepting a smaller rendition.
        val minSide = height * 85L / 100
        val fps = when {
            fpsTier > 0 -> "[fps>35]"
            preferStandard -> "[fps<=35]"
            else -> ""
        }
        for (dimension in dimensions) {
            val cap = "[$dimension<=$height][height>=$minSide][width>=$minSide]"
            add("bv*$cap$fps+ba")
            add("b$cap$fps")
        }
        for (dimension in dimensions) {
            val cap = "[$dimension<=$height]"
            add("bv*$cap+ba")
            add("b$cap")
        }
    }.joinToString("/")
}

internal fun mutedFormatSelector(selector: String): String = selector.split('/')
    .map { it.substringBefore('+').replaceFirst("bv*", "bv") }
    .distinct().joinToString("/")
