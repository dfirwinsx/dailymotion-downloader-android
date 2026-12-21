package com.dailymotiondownloader.android.data

import java.net.URI
import java.util.Locale

data class HlsVariant(
    val name: String,
    val width: Int,
    val height: Int,
    val bandwidth: Long,
    val codecs: String,
    val uri: URI,
)

class MediaPlaylist {
    val segments: MutableList<URI> = mutableListOf()

    /** Initialization segment (EXT-X-MAP) for fragmented MP4 streams. */
    var initUri: URI? = null

    var isFragmentedMp4: Boolean = false
    var isEncrypted: Boolean = false
    var encryptionMethod: String? = null
    var isLive: Boolean = false
    var totalDuration: Double = 0.0
}

/** Parsers for HLS master and media playlists (the small subset Dailymotion uses). */
object HlsPlaylist {
    private val attributeRegex = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")
    private val mapUriRegex = Regex("URI=\"([^\"]+)\"")

    fun isMasterPlaylist(text: String): Boolean = text.contains("#EXT-X-STREAM-INF")

    fun parseMaster(text: String, baseUri: URI): List<HlsVariant> {
        val variants = mutableListOf<HlsVariant>()
        val lines = splitLines(text)

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (!line.startsWith("#EXT-X-STREAM-INF:")) {
                i++
                continue
            }

            val attrs = parseAttributes(line.removePrefix("#EXT-X-STREAM-INF:"))

            var j = i + 1
            while (j < lines.size && (lines[j].trim().isEmpty() || lines[j].trimStart().startsWith("#"))) j++
            if (j >= lines.size) break

            val url = lines[j].trim()
            i = j + 1

            val variantUri = resolveUri(baseUri, url) ?: continue

            var width = 0
            var height = 0
            attrs["RESOLUTION"]?.let { resolution ->
                val parts = resolution.split('x', 'X')
                if (parts.size == 2) {
                    width = parts[0].toIntOrNull() ?: 0
                    height = parts[1].toIntOrNull() ?: 0
                }
            }

            val bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
            val name = attrs["NAME"] ?: ""
            val codecs = attrs["CODECS"] ?: ""

            variants.add(HlsVariant(name, width, height, bandwidth, codecs, variantUri))
        }

        return variants
    }

    fun parseMedia(text: String, baseUri: URI): MediaPlaylist {
        val playlist = MediaPlaylist()
        val lines = splitLines(text)

        var pendingDuration = 0.0
        var sawEndList = false

        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#")) {
                when {
                    line.startsWith("#EXTINF:") -> {
                        var value = line.removePrefix("#EXTINF:")
                        val comma = value.indexOf(',')
                        if (comma >= 0) value = value.substring(0, comma)
                        val d = value.toDoubleOrNull()
                        if (d != null && d > 0) pendingDuration = d
                    }

                    line.startsWith("#EXT-X-MAP:") -> {
                        val match = mapUriRegex.find(line)
                        if (match != null) {
                            playlist.initUri = resolveUri(baseUri, match.groupValues[1])
                        }
                        if (line.contains("BYTERANGE", ignoreCase = true)) {
                            throw UnsupportedOperationException("EXT-X-MAP with BYTERANGE is not supported.")
                        }
                        playlist.isFragmentedMp4 = true
                    }

                    line.startsWith("#EXT-X-KEY:") -> {
                        val attrs = parseAttributes(line.removePrefix("#EXT-X-KEY:"))
                        val method = attrs["METHOD"]
                        if (method != null && !method.equals("NONE", ignoreCase = true)) {
                            playlist.isEncrypted = true
                            playlist.encryptionMethod = method
                        }
                    }

                    line.startsWith("#EXT-X-ENDLIST") -> sawEndList = true
                }
                continue
            }

            val segmentUri = resolveUri(baseUri, line)
            if (segmentUri != null) {
                playlist.segments.add(segmentUri)
                playlist.totalDuration += pendingDuration
                pendingDuration = 0.0

                val path = segmentUri.path ?: ""
                if (path.endsWith(".m4s", ignoreCase = true) ||
                    path.endsWith(".mp4", ignoreCase = true) ||
                    path.endsWith(".m4v", ignoreCase = true) ||
                    path.endsWith(".m4a", ignoreCase = true)
                ) {
                    playlist.isFragmentedMp4 = true
                }
            }
        }

        playlist.isLive = !sawEndList
        return playlist
    }

    private fun splitLines(text: String): List<String> =
        text.replace("\r\n", "\n").replace('\r', '\n').split('\n')

    internal fun parseAttributes(input: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (match in attributeRegex.findAll(input)) {
            var value = match.groupValues[2]
            if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length - 1)
            }
            result[match.groupValues[1].uppercase(Locale.ROOT)] = value
        }
        return result
    }

    /** Resolves a playlist reference against its playlist URL. */
    fun resolveUri(baseUri: URI, reference: String): URI? {
        val ref = reference.trim()
        if (ref.isEmpty()) return null
        return try {
            baseUri.resolve(ref)
        } catch (_: IllegalArgumentException) {
            try {
                URI(ref)
            } catch (_: Exception) {
                null
            }
        }
    }
}
