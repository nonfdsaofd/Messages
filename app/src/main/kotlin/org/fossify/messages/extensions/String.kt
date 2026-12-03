@file:Suppress("TooManyFunctions")

package org.fossify.messages.extensions

fun String.getExtensionFromMimeType(): String {
    return when (lowercase()) {
        "image/png" -> ".png"
        "image/apng" -> ".apng"
        "image/webp" -> ".webp"
        "image/svg+xml" -> ".svg"
        "image/gif" -> ".gif"
        else -> ".jpg"
    }
}

fun String.isImageMimeType(): Boolean {
    return lowercase().startsWith("image")
}

fun String.isGifMimeType(): Boolean {
    return lowercase().endsWith("gif")
}

fun String.isVideoMimeType(): Boolean {
    return lowercase().startsWith("video")
}

fun String.isVCardMimeType(): Boolean {
    val lowercase = lowercase()
    return lowercase.endsWith("x-vcard") || lowercase.endsWith("vcard")
}

fun String.isAudioMimeType(): Boolean {
    return lowercase().startsWith("audio")
}

fun String.isCalendarMimeType(): Boolean {
    return lowercase().endsWith("calendar")
}

fun String.isPdfMimeType(): Boolean {
    return lowercase().endsWith("pdf")
}

fun String.isZipMimeType(): Boolean {
    return lowercase().endsWith("zip")
}

fun String.isPlainTextMimeType(): Boolean {
    return lowercase() == "text/plain"
}

/** Escapes SQL LIKE metacharacters so user input is matched literally. */
fun String.escapeSqlLikeWildcards(): String {
    return replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}

/** Repairs UTF-8 text that was mistakenly decoded as ISO-8859-1 (common in Android Threads.SNIPPET for MMS). */
fun String.fixUtf8Mojibake(): String {
    if (isEmpty()) return this
    var hasHighLatin1 = false
    for (ch in this) {
        val code = ch.code
        if (code > 0xFF) return this
        if (code >= 0x80) hasHighLatin1 = true
    }
    if (!hasHighLatin1) return this
    return try {
        val bytes = toByteArray(Charsets.ISO_8859_1)
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
        this
    }
}
