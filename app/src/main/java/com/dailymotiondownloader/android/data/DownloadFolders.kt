package com.dailymotiondownloader.android.data

/**
 * Chooses the folder that is created for a download.
 *
 * Every download run gets its own folder: a single video (or a single episode) uses the video
 * title, while a batch of episodes uses the series title so all episodes of that run stay
 * together. Files from different downloads therefore never mix. Pure Kotlin so the naming
 * rules can be unit-tested without Android.
 */
object DownloadFolders {
    /** Keeps names well below the 255-byte limit used by most file systems. */
    private const val MaxLength = 80

    private const val Fallback = "Dailymotion"
    private const val InvalidChars = "\\/:*?\"<>|"

    /** Folder base name for one download run. */
    fun baseName(title: String, seriesTitle: String, episodeCount: Int): String {
        val source = if (episodeCount > 1) seriesTitle.ifBlank { title } else title
        return sanitize(source)
    }

    /** Replaces characters file systems reject and trims the name to a safe length. */
    fun sanitize(name: String): String {
        if (name.isBlank()) return Fallback

        val cleaned = buildString(name.length) {
            for (c in name) append(if (c in InvalidChars || c.code < 32) ' ' else c)
        }

        var result = cleaned.split(' ').filter { it.isNotEmpty() }.joinToString(" ")
        result = result.trim().trimEnd('.', ' ')
        if (result.length > MaxLength) result = result.substring(0, MaxLength).trimEnd('.', ' ')
        return result.ifEmpty { Fallback }
    }

    /** Appends " (2)", " (3)" … to [base] until [exists] reports the name is free. */
    fun unique(base: String, exists: (String) -> Boolean): String {
        if (!exists(base)) return base

        var i = 2
        while (true) {
            val candidate = "$base ($i)"
            if (!exists(candidate)) return candidate
            i++
        }
    }
}
