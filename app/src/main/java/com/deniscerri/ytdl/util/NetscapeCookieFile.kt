package com.deniscerri.ytdl.util

internal object NetscapeCookieFile {
    fun isValid(content: String): Boolean {
        var hasHeader = false
        var hasCookie = false

        for (line in content.lineSequence()) {
            val trimmed = line.trimEnd('\r')
            if (trimmed.startsWith("# Netscape HTTP Cookie File")) {
                hasHeader = true
                continue
            }
            if (trimmed.isBlank()) continue

            val cookieRow = if (trimmed.startsWith("#HttpOnly_")) {
                trimmed.removePrefix("#HttpOnly_")
            } else if (trimmed.startsWith('#')) {
                continue
            } else {
                trimmed
            }
            val fields = cookieRow.split('\t')
            if (fields.size != 7 ||
                fields[0].isBlank() ||
                fields[2].isBlank() ||
                (!fields[1].equals("TRUE", ignoreCase = true) && !fields[1].equals("FALSE", ignoreCase = true)) ||
                (!fields[3].equals("TRUE", ignoreCase = true) && !fields[3].equals("FALSE", ignoreCase = true)) ||
                fields[4].toLongOrNull() == null ||
                fields[5].isBlank()
            ) {
                return false
            }
            hasCookie = true
        }

        return hasHeader || hasCookie
    }
}
