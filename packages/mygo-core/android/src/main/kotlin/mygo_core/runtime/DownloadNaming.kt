package mygo_core.runtime

import java.io.ByteArrayOutputStream
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** File names and folder labels for downloads (pure JVM). */
object DownloadNaming {
    const val DEFAULT_DIR_LABEL = "Music/AsukaMujica"
    const val MAX_BASE_CHARS = 120

    /** UTF-8 bytes a base name may take: 255-byte file-name limits leave room for " (999).flac". */
    const val MAX_BASE_BYTES = 200

    private const val FORBIDDEN = "/\\:*?\"<>|"
    private val WHITESPACE = Regex("""\s+""")

    /**
     * One path segment safe on every Android filesystem and SAF provider:
     * path separators, `: * ? " < > |` and control characters become spaces,
     * whitespace collapses, leading/trailing dots and spaces are trimmed, and
     * the result is capped at [maxChars] characters and [MAX_BASE_BYTES]
     * UTF-8 bytes (never splitting a surrogate pair). May be empty.
     */
    fun sanitizeSegment(raw: String, maxChars: Int = MAX_BASE_CHARS): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            sb.append(if (ch in FORBIDDEN || ch.isISOControl() || ch == ' ' || ch == ' ') ' ' else ch)
        }
        return cap(trimDotsAndSpaces(WHITESPACE.replace(sb, " ")), maxChars)
    }

    /** "<artist> - <title>", "<title>", else the sanitized fallbackId, else "track"; capped. */
    fun baseName(artist: String, title: String, fallbackId: String): String {
        val a = sanitizeSegment(artist)
        val t = sanitizeSegment(title)
        val name = when {
            t.isNotEmpty() && a.isNotEmpty() -> "$a - $t"
            t.isNotEmpty() -> t
            else -> sanitizeSegment(fallbackId).ifEmpty { "track" }
        }
        return cap(name, MAX_BASE_CHARS).ifEmpty { "track" }
    }

    /** "$base.$ext", else "$base (1).$ext", "$base (2).$ext"... not in existingLowerNames (case-insensitive). */
    fun deduplicateFileName(base: String, ext: String, existingLowerNames: Set<String>): String {
        val suffix = if (ext.isEmpty()) "" else ".$ext"
        val first = "$base$suffix"
        if (first.lowercase() !in existingLowerNames) return first
        for (i in 1..9_999) {
            val candidate = "$base ($i)$suffix"
            if (candidate.lowercase() !in existingLowerNames) return candidate
        }
        return "$base ${UUID.randomUUID().toString().take(8)}$suffix"
    }

    /**
     * A readable label of a SAF tree URI from its `/tree/<docId>` segment:
     * `primary:Music/MySongs` -> `Music/MySongs`, `primary:` -> `Internal Storage`,
     * `1234-5678:Music/HiRes` -> `1234-5678/Music/HiRes` (percent-decoded as UTF-8).
     */
    fun formatTreeUriLabel(treeUriString: String): String {
        val marker = treeUriString.indexOf("/tree/")
        val encoded = if (marker >= 0) {
            treeUriString.substring(marker + 6).substringBefore('/').substringBefore('?').substringBefore('#')
        } else {
            treeUriString.trimEnd('/').substringAfterLast('/')
        }
        val docId = percentDecode(encoded).trim()
        if (docId.isEmpty()) return "Selected folder"
        val colon = docId.indexOf(':')
        val label = if (colon < 0) {
            docId.trim('/')
        } else {
            val volume = docId.substring(0, colon)
            val path = docId.substring(colon + 1).trim('/')
            when {
                volume.equals("primary", ignoreCase = true) -> path.ifEmpty { "Internal Storage" }
                volume.equals("raw", ignoreCase = true) ->
                    path.removePrefix("storage/emulated/0").trim('/').ifEmpty { "Internal Storage" }
                volume.equals("home", ignoreCase = true) -> if (path.isEmpty()) "Documents" else "Documents/$path"
                path.isEmpty() -> volume
                else -> "$volume/$path"
            }
        }
        return label.replace(Regex("""[\u0000-\u001f\u007f]+"""), " ").trim().ifEmpty { "Selected folder" }
    }

    /** RFC 3986 percent-decoding as UTF-8 ('+' stays '+'); a malformed escape is kept literally. */
    fun percentDecode(s: String): String {
        if ('%' !in s) return s
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val width = if (Character.isHighSurrogate(c) && i + 1 < s.length) 2 else 1
            out.write(s.substring(i, i + width).toByteArray(Charsets.UTF_8))
            i += width
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun trimDotsAndSpaces(s: String): String = s.trim { it == '.' || it.isWhitespace() }

    private fun cap(s: String, maxChars: Int): String {
        var end = minOf(s.length, maxChars)
        if (end < s.length && end > 0 && Character.isHighSurrogate(s[end - 1])) end--
        var out = s.substring(0, end)
        while (out.toByteArray(Charsets.UTF_8).size > MAX_BASE_BYTES) {
            var cut = out.length - 1
            if (cut > 0 && Character.isLowSurrogate(out[cut]) && Character.isHighSurrogate(out[cut - 1])) cut--
            out = out.substring(0, cut)
        }
        return trimDotsAndSpaces(out)
    }
}

/** A downloaded file's true extension and MIME type (pure JVM). */
object AudioFormatSniffer {
    data class AudioFormat(val ext: String, val mimeType: String)

    /** How many leading bytes [detect] looks at. */
    const val HEAD_BYTES = 32

    val FLAC = AudioFormat("flac", "audio/flac")
    val MP3 = AudioFormat("mp3", "audio/mpeg")
    val AAC = AudioFormat("aac", "audio/aac")
    val M4A = AudioFormat("m4a", "audio/mp4")
    val OGG = AudioFormat("ogg", "audio/ogg")
    val WAV = AudioFormat("wav", "audio/wav")
    val WEBM = AudioFormat("webm", "audio/webm")

    /**
     * The format of a body: its magic bytes first, then the plugin's
     * stream.type, the response Content-Type (parameters ignored), the URL
     * path's extension; MP3 when nothing says.
     */
    fun detect(streamType: String, contentType: String, url: String, head: ByteArray, headLen: Int): AudioFormat =
        fromMagic(head, minOf(headLen, head.size))
            ?: fromName(streamType)
            ?: fromContentType(contentType)
            ?: fromUrl(url)
            ?: MP3

    fun fromMagic(h: ByteArray, n: Int): AudioFormat? {
        fun at(off: Int, s: String): Boolean =
            n >= off + s.length && s.indices.all { h[off + it] == s[it].code.toByte() }
        fun u(i: Int) = h[i].toInt() and 0xFF
        return when {
            at(0, "fLaC") -> FLAC
            at(0, "ID3") -> MP3
            at(4, "ftyp") -> M4A
            at(0, "OggS") -> OGG
            at(0, "RIFF") && at(8, "WAVE") -> WAV
            n >= 4 && u(0) == 0x1A && u(1) == 0x45 && u(2) == 0xDF && u(3) == 0xA3 -> WEBM
            // ADTS (layer bits 00, reserved in MPEG audio) before the MPEG audio frame sync.
            n >= 2 && u(0) == 0xFF && (u(1) and 0xF6) == 0xF0 -> AAC
            n >= 2 && u(0) == 0xFF && (u(1) and 0xE0) == 0xE0 -> MP3
            else -> null
        }
    }

    private fun fromName(type: String): AudioFormat? = when (type.trim().lowercase().removePrefix(".")) {
        "flac" -> FLAC
        "mp3", "mpeg" -> MP3
        "aac", "m4a", "mp4" -> M4A
        "ogg", "opus", "oga" -> OGG
        "wav", "wave" -> WAV
        "webm", "weba" -> WEBM
        else -> null
    }

    private fun fromContentType(contentType: String): AudioFormat? =
        when (contentType.substringBefore(';').trim().lowercase()) {
            "audio/flac", "audio/x-flac" -> FLAC
            "audio/mpeg", "audio/mp3", "audio/mpeg3", "audio/x-mpeg", "audio/x-mp3" -> MP3
            "audio/mp4", "audio/x-m4a", "audio/m4a", "audio/aac", "audio/aacp", "audio/x-aac", "video/mp4" -> M4A
            "audio/ogg", "application/ogg", "audio/opus", "audio/x-ogg" -> OGG
            "audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave" -> WAV
            "audio/webm", "video/webm" -> WEBM
            else -> null
        }

    private fun fromUrl(url: String): AudioFormat? {
        val path = url.toHttpUrlOrNull()?.encodedPath ?: url.substringBefore('#').substringBefore('?')
        val last = path.substringAfterLast('/')
        if ('.' !in last) return null
        return fromName(last.substringAfterLast('.'))
    }
}
