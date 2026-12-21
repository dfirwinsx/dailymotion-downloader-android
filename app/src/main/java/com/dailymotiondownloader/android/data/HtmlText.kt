package com.dailymotiondownloader.android.data

/** Decodes the HTML entities Dailymotion uses in titles and descriptions (pure Kotlin, unit-testable). */
internal object HtmlText {
    private val named = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "nbsp" to "\u00A0", "ndash" to "–", "mdash" to "—", "hellip" to "…",
        "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”",
        "laquo" to "«", "raquo" to "»", "copy" to "©", "reg" to "®", "trade" to "™",
        "eacute" to "é", "egrave" to "è", "ecirc" to "ê", "agrave" to "à", "acirc" to "â",
        "ccedil" to "ç", "uuml" to "ü", "ouml" to "ö", "auml" to "ä", "ntilde" to "ñ",
        "iexcl" to "¡", "iquest" to "¿", "deg" to "°", "middot" to "·", "bull" to "•",
        "times" to "×", "divide" to "÷", "euro" to "€", "pound" to "£", "yen" to "¥",
        "cent" to "¢", "sect" to "§", "para" to "¶", "frac12" to "½", "frac14" to "¼",
        "frac34" to "¾", "sup2" to "²", "sup3" to "³", "micro" to "µ", "plusmn" to "±",
        "hearts" to "♥", "rarr" to "→", "larr" to "←", "uarr" to "↑", "darr" to "↓",
        "harr" to "↔", "ensp" to "\u2002", "emsp" to "\u2003", "thinsp" to "\u2009",
        "zwnj" to "\u200C", "zwj" to "\u200D", "shy" to "\u00AD",
    )

    private val entityRegex = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[A-Za-z][A-Za-z0-9]+);")

    fun decode(input: String): String {
        if (!input.contains('&')) return input
        return entityRegex.replace(input) { match ->
            val body = match.groupValues[1]
            if (body.startsWith("#x") || body.startsWith("#X")) {
                val cp = body.substring(2).toIntOrNull(16)
                codePointToString(cp) ?: match.value
            } else if (body.startsWith("#")) {
                val cp = body.substring(1).toIntOrNull()
                codePointToString(cp) ?: match.value
            } else {
                named[body.lowercase()] ?: match.value
            }
        }
    }

    private fun codePointToString(codePoint: Int?): String? {
        if (codePoint == null || codePoint <= 0 || codePoint > 0x10FFFF || codePoint in 0xD800..0xDFFF) return null
        return String(Character.toChars(codePoint))
    }
}
