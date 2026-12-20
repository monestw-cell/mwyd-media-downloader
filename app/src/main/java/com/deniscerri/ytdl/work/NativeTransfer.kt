package com.deniscerri.ytdl.work

import android.net.Uri
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Downloads the files of a YouTube download straight from the links the download sheet already has,
 * without waiting for yt-dlp. yt-dlp (a Python program) can take seconds to be ready, above all right
 * after the app was opened; the transfer doesn't need it, only the finishing steps (merge, title,
 * cover) do. So the transfer starts at once here, and yt-dlp gets ready meanwhile and takes the
 * finished files.
 *
 * Every file is split between several connections. A connection that finishes its part takes half of
 * the biggest part still left, so all connections stay busy until the end. Each request asks for at
 * most [MAX_REQUEST] bytes: YouTube slows a connection down to playback speed when one request asks
 * for more. A connection far slower than the others is opened again.
 */
class NativeTransfer(
    private val parts: List<Part>,
    private val connections: Int,
    private val onProgress: (done: Long, total: Long, bytesPerSecond: Long, grew: Boolean) -> Unit,
    private val onNote: (String) -> Unit,
) {
    class Part(val formatId: String, val url: String, val size: Long, val headers: Map<String, String>, val file: File) {
        val doneMarker get() = File(file.path + ".done")
        val failedMarker get() = File(file.path + ".failed")
    }

    class Refused(message: String) : IOException(message)

    private class Seg(val part: Int, var pos: Long, var end: Long) {
        var active = false
        val remaining get() = end - pos
    }

    private val lock = Object()
    private val segs = mutableListOf<Seg>()
    private val channels = arrayOfNulls<FileChannel>(parts.size)
    private val files = arrayOfNulls<RandomAccessFile>(parts.size)
    private val written = LongArray(parts.size)
    private val total = parts.sumOf { it.size }
    private val done = AtomicLong(0)
    private val lastDataAt = AtomicLong(System.currentTimeMillis())
    /** when bytes last arrived (0 = none yet) */
    private val lastBytesAt = AtomicLong(0)
    private val cancelled = AtomicBoolean(false)
    private val failure = AtomicReference<Throwable?>(null)
    private val calls = java.util.Collections.synchronizedSet(HashSet<Call>())
    private val refusals = AtomicLong(0)
    private var running = 0
    private val bestRate = AtomicLong(0)

    fun cancel() {
        cancelled.set(true)
        synchronized(calls) { calls.forEach { runCatching { it.cancel() } } }
    }

    /** Blocks until every file is downloaded; throws when it can't be (the caller falls back to yt-dlp). */
    fun run() {
        parts.forEach { p ->
            p.doneMarker.delete()
            p.failedMarker.delete()
            p.file.parentFile?.mkdirs()
        }
        try {
            parts.forEachIndexed { i, p ->
                val raf = RandomAccessFile(p.file, "rw")
                raf.setLength(p.size)
                files[i] = raf
                channels[i] = raf.channel
            }
            plan()
            val workers = segs.size.coerceAtMost(connections).coerceAtLeast(1)
            val finished = CountDownLatch(workers)
            synchronized(lock) { running = workers }
            repeat(workers) { n ->
                Thread({
                    try {
                        work()
                    } catch (e: Throwable) {
                        if (!cancelled.get()) failure.compareAndSet(null, e)
                        cancel()
                    } finally {
                        synchronized(lock) { running-- }
                        finished.countDown()
                    }
                }, "mwyd-native-$n").start()
            }
            var lastDone = 0L
            var lastTick = System.currentTimeMillis()
            var rate = 0.0
            while (!finished.await(500, TimeUnit.MILLISECONDS)) {
                val now = System.currentTimeMillis()
                val d = done.get()
                val inst = (d - lastDone) * 1000.0 / (now - lastTick).coerceAtLeast(1)
                rate = if (rate == 0.0) inst else rate * 0.7 + inst * 0.3
                onProgress(d, total, rate.toLong(), d > lastDone)
                lastDone = d
                lastTick = now
                if (now - lastDataAt.get() > STALL_MS) {
                    failure.compareAndSet(null, IOException("no data for ${STALL_MS / 1000}s"))
                    cancel()
                }
            }
            failure.get()?.let { throw it }
            if (cancelled.get()) throw IOException("cancelled")
            synchronized(lock) {
                if (segs.any { it.remaining > 0 }) throw IOException("parts left undownloaded")
            }
            onProgress(total, total, rate.toLong(), true)
        } catch (e: Throwable) {
            closeFiles()
            parts.forEach { p ->
                runCatching { p.file.delete() }
                runCatching { p.failedMarker.createNewFile() }
            }
            throw e
        }
        closeFiles()
        parts.forEach { runCatching { it.doneMarker.createNewFile() } }
    }

    private fun closeFiles() {
        channels.forEach { runCatching { it?.force(false) } }
        files.forEach { runCatching { it?.close() } }
    }

    /** The first split: connections shared by the files by their size, each file cut into equal parts. */
    private fun plan() {
        parts.forEachIndexed { i, p ->
            val share = (connections * p.size.toDouble() / total.coerceAtLeast(1)).toInt().coerceAtLeast(1)
            val n = share.toLong().coerceAtMost((p.size / MIN_PART).coerceAtLeast(1)).toInt()
            val step = p.size / n
            for (k in 0 until n) {
                val start = k * step
                val end = if (k == n - 1) p.size else (k + 1) * step
                segs.add(Seg(i, start, end))
            }
        }
    }

    /** A part for a free connection: one nobody works on, else half of the biggest one still left. */
    private fun claim(): Seg? = synchronized(lock) {
        segs.firstOrNull { !it.active && it.remaining > 0 }?.let { it.active = true; return it }
        val biggest = segs.filter { it.active && it.remaining > 0 }.maxByOrNull { it.remaining } ?: return null
        val min = if (done.get() > total * 9 / 10) TAIL_SPLIT else MIN_SPLIT
        if (biggest.remaining < min * 2) return null
        val mid = biggest.pos + biggest.remaining / 2
        val taken = Seg(biggest.part, mid, biggest.end).apply { active = true }
        biggest.end = mid
        segs.add(taken)
        taken
    }

    private fun work() {
        while (!cancelled.get()) {
            val seg = claim() ?: return
            var errors = 0
            while (!cancelled.get()) {
                val (pos, end) = synchronized(lock) { seg.pos to seg.end }
                if (pos >= end) break
                try {
                    fetch(seg, pos, minOf(end, pos + MAX_REQUEST) - 1)
                    errors = 0
                } catch (e: Refused) {
                    // refused while the other connections still bring data: one connection too many.
                    // This one leaves its part to the others.
                    val bytesAt = lastBytesAt.get()
                    val othersFlowing = bytesAt > 0 && System.currentTimeMillis() - bytesAt < OTHERS_WATCH_MS
                    val last = synchronized(lock) { running <= 1 }
                    if (othersFlowing && !last) {
                        synchronized(lock) { seg.active = false }
                        onNote(e.message ?: "HTTP 403")
                        return
                    }
                    if (refusals.incrementAndGet() >= REFUSALS_TO_FAIL) throw e
                    Thread.sleep(400)
                } catch (e: SlowConnection) {
                    // opened again at once, from where it was
                } catch (e: IOException) {
                    if (cancelled.get()) return
                    errors++
                    if (errors > MAX_ERRORS) throw e
                    Thread.sleep(minOf(250L shl errors, 4000L))
                }
            }
            synchronized(lock) { seg.active = false }
        }
    }

    private class SlowConnection : IOException("slow connection")

    private fun fetch(seg: Seg, from: Long, to: Long) {
        val p = parts[seg.part]
        val url = Uri.parse(p.url).buildUpon().appendQueryParameter("range", "$from-$to").build().toString()
        val req = Request.Builder().url(url).apply { p.headers.forEach { (k, v) -> header(k, v) } }.get().build()
        val call = client.newCall(req)
        calls.add(call)
        if (cancelled.get()) call.cancel()
        try {
            call.execute().use { resp ->
                if (resp.code == 403 || resp.code == 401 || resp.code == 410) {
                    throw Refused("HTTP Error ${resp.code}: Forbidden (${p.formatId}, $from-$to)")
                }
                if (!resp.isSuccessful) throw IOException("HTTP Error ${resp.code}")
                val body = resp.body
                val input = body.byteStream()
                val buf = ByteArray(BUFFER)
                val channel = channels[seg.part]!!
                var windowStart = System.currentTimeMillis()
                var windowBytes = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    // Only this connection moves seg.pos; another one may only take the second half of
                    // what is left, which never reaches into the next BUFFER bytes (BUFFER <= TAIL_SPLIT).
                    val (take, at) = synchronized(lock) {
                        val room = seg.end - seg.pos
                        (if (room <= 0) 0 else minOf(room, n.toLong()).toInt()) to seg.pos
                    }
                    if (take <= 0) return
                    var off = 0
                    val bb = ByteBuffer.wrap(buf, 0, take)
                    while (bb.hasRemaining()) off += channel.write(bb, at + off)
                    synchronized(lock) {
                        seg.pos += take
                        written[seg.part] += take
                    }
                    done.addAndGet(take.toLong())
                    val now = System.currentTimeMillis()
                    lastDataAt.set(now)
                    lastBytesAt.set(now)
                    if (take < n) return // the rest of this request now belongs to another connection
                    windowBytes += take
                    if (now - windowStart >= SLOW_WINDOW_MS) {
                        val rate = windowBytes * 1000 / (now - windowStart)
                        bestRate.accumulateAndGet(rate) { a, b -> maxOf(a, b) }
                        val others = synchronized(lock) { running } > 1
                        if (others && rate < SLOW_BYTES_PER_SEC && rate < bestRate.get() / SLOW_SHARE &&
                            synchronized(lock) { seg.remaining } > MIN_SPLIT) {
                            throw SlowConnection()
                        }
                        windowStart = now
                        windowBytes = 0
                    }
                    if (cancelled.get()) return
                }
            }
        } finally {
            calls.remove(call)
        }
    }

    companion object {
        /** Connections for one download (video and audio together). */
        const val CONNECTIONS = 12
        private const val MAX_REQUEST = 10L * 1024 * 1024
        private const val MIN_PART = 1L * 1024 * 1024
        private const val MIN_SPLIT = 256L * 1024
        private const val TAIL_SPLIT = 64L * 1024
        private const val BUFFER = 64 * 1024
        private const val STALL_MS = 30_000L
        private const val OTHERS_WATCH_MS = 2_000L
        private const val REFUSALS_TO_FAIL = 6L
        private const val MAX_ERRORS = 6
        private const val SLOW_WINDOW_MS = 8_000L
        private const val SLOW_BYTES_PER_SEC = 48L * 1024
        private const val SLOW_SHARE = 6L

        /** Separate TCP connections (HTTP/1.1): over HTTP/2 they would all share one, as slow as one. */
        val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(32, 2, TimeUnit.MINUTES))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        /** Opens connections to YouTube's servers ahead, so the first parts don't wait for TLS. */
        fun warmUp(url: String) {
            runCatching {
                val host = Uri.parse(url).host ?: return
                Thread {
                    runCatching {
                        client.newCall(Request.Builder().url("https://$host/generate_204").head().build()).execute().close()
                    }
                }.start()
            }
        }
    }
}
