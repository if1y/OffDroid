package com.offdroid.core.util

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object FileNames {
    private const val MAX_BYTES = 120
    private val illegal = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]")

    fun sanitize(raw: String): String {
        var name = raw.substringAfterLast('/').substringAfterLast('\\')
        name = illegal.replace(name, "_").trim().trim('.')
        if (name.isEmpty() || name == "." || name == "..") return "download"

        var (base, ext) = splitExtension(name)
        base = base.trim().trimEnd('.', ' ')
        if (base.isEmpty()) base = "download"

        val extBytes = ext.toByteArray(Charsets.UTF_8).size
        val allowedBase = (MAX_BYTES - extBytes).coerceAtLeast(16)
        base = truncateUtf8(base, allowedBase).trimEnd('.', ' ')
        if (base.isEmpty()) base = "download"
        return base + ext
    }

    fun fromUrl(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return "download"
        val segment = parsed.pathSegments.lastOrNull { it.isNotEmpty() } ?: return "download"
        return sanitize(segment)
    }

    fun uniqueName(desired: String, existing: Collection<String>): String {
        val clean = sanitize(desired)
        val taken = existing.mapTo(HashSet()) { it.lowercase() }
        if (clean.lowercase() !in taken) return clean

        val (base, ext) = splitExtension(clean)
        for (i in 1..9999) {
            val candidate = "$base ($i)$ext"
            if (candidate.lowercase() !in taken) return candidate
        }
        return "$base-${System.currentTimeMillis()}$ext"
    }

    private fun splitExtension(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || name.length - dot > 17) return name to ""
        val ext = name.substring(dot)
        if (ext.any { it == ' ' || it == '.' && ext.length == 1 }) return name to ""
        return name.substring(0, dot) to ext
    }

    private fun truncateUtf8(value: String, maxBytes: Int): String {
        val out = StringBuilder()
        var used = 0
        var i = 0
        while (i < value.length) {
            val codePoint = value.codePointAt(i)
            val piece = String(Character.toChars(codePoint))
            val bytes = piece.toByteArray(Charsets.UTF_8).size
            if (used + bytes > maxBytes) break
            out.append(piece)
            used += bytes
            i += Character.charCount(codePoint)
        }
        return out.toString()
    }
}
