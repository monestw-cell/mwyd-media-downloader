package com.deniscerri.ytdl.work

/**
 * Watches one yt-dlp run and notices when it stops moving.
 *
 * - Before the transfer starts, yt-dlp prints a line for every step it takes. A long silence there
 *   means it is stuck (a connection that never answers, a process that never really started).
 * - During the transfer, every bit of data that arrives prints a progress line. A long silence there
 *   means no data is coming.
 * - Once the file is complete, merging and embedding can run for minutes without a word on a phone,
 *   so that part is never treated as stuck.
 *
 * [onQuiet] is called every few seconds while it is quiet, so the user can see what it is waiting for.
 * [onStall] is called once, when it has been quiet for too long.
 */
class StallWatchdog(
    private val startSilenceMs: Long,
    private val transferSilenceMs: Long,
    private val onQuiet: (phase: Phase, quietMs: Long) -> Unit,
    private val onStall: (phase: Phase, quietMs: Long) -> Unit,
) {
    enum class Phase { STARTING, TRANSFER, FINISHING }

    @Volatile var phase = Phase.STARTING
        private set
    @Volatile private var lastLineAt = 0L
    @Volatile private var lastProgressAt = 0L
    @Volatile private var running = false
    @Volatile var fired = false
        private set
    private var thread: Thread? = null

    private val finishingLine = Regex(
        """^\[(Merger|ffmpeg|Fixup\w*|Embed\w*|Metadata\w*|ExtractAudio|Video\w+|SponsorBlock|ModifyChapters|SplitChapters|MoveFiles|ThumbnailsConvertor)]"""
    )

    fun start() {
        synchronized(this) {
            if (running) return
            val now = System.currentTimeMillis()
            lastLineAt = now
            lastProgressAt = now
            running = true
            thread = Thread {
                while (running) {
                    try {
                        Thread.sleep(TICK_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (!running || fired) break
                    check(System.currentTimeMillis())
                }
            }.apply {
                name = "download-watchdog"
                isDaemon = true
                start()
            }
        }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    /** Every line yt-dlp prints. [isProgress] for "[download] x% of ..." lines. */
    fun onLine(line: String, isProgress: Boolean, percent: Float) {
        val now = System.currentTimeMillis()
        lastLineAt = now
        when {
            isProgress -> {
                lastProgressAt = now
                phase = if (percent >= 100f) Phase.FINISHING else Phase.TRANSFER
            }
            // the next file of a playlist, or the second part after the first one
            line.startsWith("[download] Destination:") -> {
                lastProgressAt = now
                phase = Phase.TRANSFER
            }
            phase == Phase.TRANSFER && finishingLine.containsMatchIn(line) -> phase = Phase.FINISHING
        }
    }

    private fun check(now: Long) {
        when (phase) {
            Phase.STARTING -> {
                val quiet = now - lastLineAt
                if (quiet >= startSilenceMs) fire(Phase.STARTING, quiet)
                else if (quiet >= SHOW_AFTER_MS) onQuiet(Phase.STARTING, quiet)
            }
            Phase.TRANSFER -> {
                val quiet = now - lastProgressAt
                if (quiet >= transferSilenceMs) fire(Phase.TRANSFER, quiet)
                else if (quiet >= SHOW_AFTER_MS) onQuiet(Phase.TRANSFER, quiet)
            }
            Phase.FINISHING -> {
                val quiet = now - lastLineAt
                if (quiet >= SHOW_AFTER_MS) onQuiet(Phase.FINISHING, quiet)
            }
        }
    }

    private fun fire(phase: Phase, quiet: Long) {
        if (fired) return
        fired = true
        running = false
        runCatching { onStall(phase, quiet) }
    }

    companion object {
        private const val TICK_MS = 2_000L
        private const val SHOW_AFTER_MS = 8_000L

        fun seconds(ms: Long): String = "${ms / 1000}s"
    }
}
