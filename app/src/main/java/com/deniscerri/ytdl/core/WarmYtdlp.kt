package com.deniscerri.ytdl.core

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream

/**
 * Keeps one Python process with yt-dlp already loaded (assets/mwyd_warm.py).
 * Starting python and importing yt-dlp costs seconds on a phone; with this, each download is a fork of
 * a process that has done all of that already, so yt-dlp starts working right away.
 * Anything that goes wrong here falls back to the normal way of running yt-dlp.
 */
object WarmYtdlp {
    private const val TAG = "WarmYtdlp"
    private const val SCRIPT = "mwyd_warm.py"

    private val lock = Object()
    private var server: Process? = null
    @Volatile private var readySignature: String? = null
    @Volatile private var readyEntry: String? = null
    // what the running server was started for, so a second start while it loads doesn't restart it
    private var serverKey: String? = null
    private var socketFile: File? = null
    private var scriptFile: File? = null

    /** Copies the server script out of the app once, so python can run it. */
    fun prepare(context: Context, workDir: File) {
        synchronized(lock) {
            if (!workDir.exists()) workDir.mkdirs()
            socketFile = File(workDir, "warm.sock")
            val target = File(workDir, SCRIPT)
            runCatching {
                val bytes = context.assets.open(SCRIPT).use { it.readBytes() }
                if (!target.isFile || !target.readBytes().contentEquals(bytes)) target.writeBytes(bytes)
                scriptFile = target
            }.onFailure { Log.w(TAG, "could not copy $SCRIPT", it) }
        }
    }

    fun isReadyFor(signature: String): Boolean =
        readySignature == signature && server != null && socketFile?.exists() == true

    /** The server was started and is still loading yt-dlp. */
    fun isStarting(): Boolean = server != null && readySignature == null

    /** Waits up to [timeoutMs] for the server to say READY for this yt-dlp. */
    fun awaitReady(signature: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (!isReadyFor(signature) && server != null) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
        }
        return isReadyFor(signature)
    }

    /**
     * Starts a process at normal priority. Linux hands the priority of the thread that starts a process
     * on to it, and the app starts python from low-priority background threads; yt-dlp would then run
     * slowly behind everything else on the phone.
     */
    fun startAtNormalPriority(pb: ProcessBuilder): Process {
        val tid = android.os.Process.myTid()
        val before = runCatching { android.os.Process.getThreadPriority(tid) }.getOrNull()
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT) }
        try {
            return pb.start()
        } finally {
            if (before != null) runCatching { android.os.Process.setThreadPriority(before) }
        }
    }

    /** The script itself, which can also run one download without the server ("--once"). */
    fun script(): File? = scriptFile

    /** Where the running server loaded yt-dlp from (the unpacked folder or the zip). */
    fun loadedFrom(): String? = readyEntry

    /**
     * Starts (or restarts) the server for this yt-dlp. Returns at once; the server says READY when it has
     * loaded everything.
     */
    fun start(python: File, entry: File, signature: String, ffmpeg: String?, env: (ProcessBuilder) -> Unit) {
        synchronized(lock) {
            val script = scriptFile ?: return
            val sock = socketFile ?: return
            val key = entry.absolutePath + "|" + signature
            if (server != null && serverKey == key) return
            stopLocked()
            val pb = ProcessBuilder(
                python.absolutePath, "-u", script.absolutePath, entry.absolutePath, sock.absolutePath, ffmpeg ?: ""
            ).redirectErrorStream(true)
            env(pb)
            val process = try {
                startAtNormalPriority(pb)
            } catch (e: Exception) {
                Log.w(TAG, "could not start warm yt-dlp", e)
                return
            }
            server = process
            serverKey = key
            Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.trim() == "READY") {
                                synchronized(lock) {
                                    if (server === process) {
                                        readySignature = signature
                                        readyEntry = entry.absolutePath
                                    }
                                    lock.notifyAll()
                                }
                                Log.i(TAG, "warm yt-dlp ready from ${entry.name}")
                            } else {
                                Log.d(TAG, line)
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    synchronized(lock) {
                        if (server === process) {
                            server = null
                            readySignature = null
                            readyEntry = null
                        }
                        lock.notifyAll()
                    }
                }
            }.apply {
                name = "ytdlp-warm"
                isDaemon = true
                start()
            }
        }
    }

    fun stop() = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        server?.let { runCatching { it.destroy() } }
        server = null
        readySignature = null
        readyEntry = null
        lock.notifyAll()
    }

    /**
     * Runs yt-dlp with these arguments in a fork of the warm server. Returns null when that is not
     * possible right now, so the caller runs yt-dlp the normal way.
     */
    fun launch(args: List<String>, mergeErrors: Boolean, noSplit: Boolean = false): Process? {
        val sock = socketFile ?: return null
        if (server == null || readySignature == null) return null
        val opened = mutableListOf<FileDescriptor>()
        val socket = LocalSocket()
        return try {
            val outPipe: Array<FileDescriptor> = Os.pipe()
            opened.addAll(outPipe)
            val errPipe: Array<FileDescriptor>? = if (mergeErrors) null else Os.pipe()
            errPipe?.let { opened.addAll(it) }
            socket.connect(LocalSocketAddress(sock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            socket.soTimeout = 5000
            val request = JSONObject().put("args", JSONArray(args)).apply {
                if (noSplit) put("nosplit", true)
            }.toString() + "\n"
            val sendFds: Array<FileDescriptor> = if (errPipe != null) arrayOf(outPipe[1], errPipe[1]) else arrayOf(outPipe[1])
            socket.setFileDescriptorsForSend(sendFds)
            socket.outputStream.write(request.toByteArray(Charsets.UTF_8))
            socket.outputStream.flush()
            socket.setFileDescriptorsForSend(null)
            // the fork has its own copies now; ours must close so the pipes end when yt-dlp ends
            sendFds.forEach { closeQuietly(it); opened.remove(it) }
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            val hello = reader.readLine() ?: throw IllegalStateException("no answer from warm yt-dlp")
            val pid = hello.removePrefix("PID ").trim().toIntOrNull()
                ?: throw IllegalStateException("unexpected answer from warm yt-dlp: $hello")
            socket.soTimeout = 0
            WarmProcess(pid, socket, reader, FileInputStream(outPipe[0]), errPipe?.let { FileInputStream(it[0]) })
        } catch (e: Exception) {
            Log.w(TAG, "warm launch failed, running yt-dlp normally", e)
            runCatching { socket.close() }
            opened.forEach { closeQuietly(it) }
            null
        }
    }

    private fun closeQuietly(fd: FileDescriptor) {
        try {
            if (fd.valid()) Os.close(fd)
        } catch (_: Exception) {
        }
    }

    /** A yt-dlp run inside a fork of the warm server, shaped like a normal Process for the rest of the app. */
    class WarmProcess(
        @JvmField val pid: Int,
        private val control: LocalSocket,
        private val controlReader: BufferedReader,
        private val out: InputStream,
        err: InputStream?,
    ) : Process() {
        private val err: InputStream = err ?: ByteArrayInputStream(ByteArray(0))
        @Volatile private var exit: Int? = null

        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) {}
        }

        override fun getInputStream(): InputStream = out
        override fun getErrorStream(): InputStream = err

        override fun waitFor(): Int {
            synchronized(this) {
                exit?.let { return it }
                var code: Int? = null
                try {
                    while (true) {
                        val line = controlReader.readLine() ?: break
                        if (line.startsWith("EXIT ")) {
                            code = line.removePrefix("EXIT ").trim().toIntOrNull()
                            break
                        }
                    }
                } catch (_: Exception) {
                }
                val result = code ?: 137 // closed without an exit code: it was killed
                exit = result
                runCatching { control.close() }
                runCatching { out.close() }
                runCatching { err.close() }
                return result
            }
        }

        override fun exitValue(): Int = exit ?: throw IllegalThreadStateException("still running")

        override fun destroy() {
            runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
            runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        }
    }
}
