package com.deniscerri.ytdl.work

import java.util.Locale

/**
 * yt-dlp downloads a "video+audio" pick as two files and reports each one from 0 to 100%. This turns
 * those lines into one progress from 0 to 100% for the whole download, weighted by the size of each part.
 *
 * The parts come one after the other (plain "[download] ..." lines), or at the same time when the
 * warm yt-dlp fetches them in parallel; then each line starts with the part's number ("1: [download] ...").
 *
 * Lines for a single file pass through unchanged.
 */
class CombinedProgress(private val knownSizes: Map<String, Long>) {
    private val formatsLine = Regex("""Downloading \d+ format\(s\):\s*(\S+)""")
    private val destinationLine = Regex("""^\[download] Destination: .*\.f([\w-]+)\.\w+\s*$""")
    private val progressLine = Regex("""^\[download]\s+(\d+(?:\.\d+)?)% of\s*~?\s*(\d+(?:\.\d+)?)\s*([KMGT]?i?B)(.*)$""")
    private val speedPart = Regex("""at\s+~?\s*(\d+(?:\.\d+)?)\s*([KMGT]?i?B)/s""")

    private var parts: List<String> = emptyList()
    private val partSizes = HashMap<String, Long>()
    private val partPercents = HashMap<String, Float>()
    private val partSpeeds = HashMap<String, Long>()
    private var current = -1
    private var parallel = false
    private var lastPercent = 0f

    /** Returns the progress and the line to show for one line of yt-dlp output. */
    fun feed(progress: Float, rawLine: String): Pair<Float, String> {
        val (partNumber, line) = splitPart(rawLine)
        formatsLine.find(line)?.let { m ->
            parts = m.groupValues[1].split("+").filter { it.isNotBlank() }
            current = -1
            parallel = false
            lastPercent = 0f
            partSizes.clear()
            partPercents.clear()
            partSpeeds.clear()
        }
        if (parts.size < 2) return progress to rawLine

        if (partNumber == null) destinationLine.find(line)?.let { m ->
            val id = m.groupValues[1]
            val index = parts.indexOf(id)
            current = if (index >= 0) index else (current + 1).coerceAtMost(parts.size - 1)
            return lastPercent to line
        }

        val m = progressLine.find(line) ?: return (if (current < 0 && partNumber == null) 0f else lastPercent) to line
        val index = if (partNumber != null) {
            parallel = true
            (partNumber - 1).takeIf { it in parts.indices } ?: return lastPercent to line
        } else {
            if (current < 0) return 0f to line
            // one after the other: every part before this one is done
            for (i in 0 until current) partPercents[parts[i]] = 100f
            current
        }
        val id = parts[index]

        val percent = m.groupValues[1].toFloatOrNull() ?: return lastPercent to line
        val size = toBytes(m.groupValues[2], m.groupValues[3])
        val rest = m.groupValues[4]
        if (size > 0) partSizes[id] = size
        partPercents[id] = percent
        partSpeeds[id] = if (percent >= 100f) 0L else speedPart.find(rest)?.let { toBytes(it.groupValues[1], it.groupValues[2]) } ?: 0L
        if (!parallel) parts.forEach { if (it != id) partSpeeds.remove(it) }

        val sizes = parts.map { partSizes[it] ?: knownSizes[it] ?: 0L }
        val knownTotal = sizes.sum()
        // a part we know nothing about yet counts as a tenth of the rest (usually the audio)
        val unknownGuess = if (knownTotal > 0) knownTotal / 10 else 1L
        val filled = sizes.map { if (it > 0) it else unknownGuess }
        val total = filled.sum().coerceAtLeast(1L)
        val done = parts.indices.sumOf { (filled[it] * ((partPercents[parts[it]] ?: 0f) / 100.0)).toLong() }

        val combined = ((done.toDouble() / total) * 100.0).toFloat().coerceIn(0f, 100f)
        val allDone = parts.all { (partPercents[it] ?: 0f) >= 100f }
        // never jump backwards when a better size estimate arrives
        lastPercent = maxOf(lastPercent, if (allDone) combined else combined.coerceAtMost(99.9f))

        val speed = partSpeeds.values.sum()
        val shownRest = buildRest(rest, total - done, speed)
        val newLine = String.format(Locale.US, "[download] %5.1f%% of %s%s", lastPercent, human(total), shownRest)
        return lastPercent to newLine
    }

    companion object {
        private val partPrefix = Regex("""^(\d+): (\[download].*)$""", RegexOption.DOT_MATCHES_ALL)

        /** "2: [download] ..." -> (2, "[download] ..."); any other line -> (null, line). */
        fun splitPart(line: String): Pair<Int?, String> {
            val m = partPrefix.find(line) ?: return null to line
            return m.groupValues[1].toIntOrNull() to m.groupValues[2]
        }
    }

    private fun buildRest(rest: String, remaining: Long, bytesPerSecond: Long): String {
        if (bytesPerSecond <= 0) {
            val speed = speedPart.find(rest) ?: return rest.replace(Regex("""\s*\(frag.*$"""), "")
            return " ${speed.value}"
        }
        val seconds = (remaining.coerceAtLeast(0L) / bytesPerSecond)
        val eta = if (seconds >= 3600) {
            String.format(Locale.US, "%d:%02d:%02d", seconds / 3600, (seconds % 3600) / 60, seconds % 60)
        } else {
            String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
        }
        return " at ${human(bytesPerSecond)}/s ETA $eta"
    }

    private fun toBytes(number: String, unit: String): Long {
        val n = number.toDoubleOrNull() ?: return 0L
        val mult = when (unit.uppercase(Locale.US)) {
            "KIB" -> 1024.0
            "MIB" -> 1024.0 * 1024
            "GIB" -> 1024.0 * 1024 * 1024
            "TIB" -> 1024.0 * 1024 * 1024 * 1024
            "KB" -> 1000.0
            "MB" -> 1000.0 * 1000
            "GB" -> 1000.0 * 1000 * 1000
            else -> 1.0
        }
        return (n * mult).toLong()
    }

    private fun human(bytes: Long): String {
        val units = listOf("B", "KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble()
        var i = 0
        while (value >= 1024 && i < units.lastIndex) {
            value /= 1024
            i++
        }
        return String.format(Locale.US, "%.2f%s", value, units[i])
    }
}
