package com.deniscerri.ytdl.core

import android.content.Context
import android.os.Build
import com.deniscerri.ytdl.R
import com.deniscerri.ytdl.core.models.ExecuteException
import com.deniscerri.ytdl.core.models.ExecuteResponse
import com.deniscerri.ytdl.core.models.YTDLRequest
import com.deniscerri.ytdl.core.packages.Aria2c
import com.deniscerri.ytdl.core.packages.Deno
import com.deniscerri.ytdl.core.packages.FFmpeg
import com.deniscerri.ytdl.core.packages.NodeJS
import com.deniscerri.ytdl.core.packages.PackageBase
import com.deniscerri.ytdl.core.packages.Python
import com.deniscerri.ytdl.core.packages.QuickJS
import com.deniscerri.ytdl.core.stream.StreamGobbler
import com.deniscerri.ytdl.core.stream.StreamProcessExtractor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.commons.io.FileUtils
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile

object RuntimeManager {
    val idProcessMap = Collections.synchronizedMap(HashMap<String, Process>())
    lateinit var pythonLocation: PackageBase.PackageLocation
    lateinit var ffmpegLocation: PackageBase.PackageLocation
    lateinit var aria2Location: PackageBase.PackageLocation
    lateinit var nodeLocation : PackageBase.PackageLocation
    lateinit var denoLocation : PackageBase.PackageLocation
    lateinit var quickJsLocation : PackageBase.PackageLocation
    var ytdlpPath: File? = null

    @Volatile
    var initialized = false
        private set

    private var initLatch = CountDownLatch(1)
    private val initLock = Any()

    private var updateLatch = CountDownLatch(1)
    private val updateLock = Any()

    const val BASENAME = "mwyd"
    const val ytdlpDirName = "yt-dlp"
    const val ytdlpBin = "yt-dlp"

    private var ENV_LD_LIBRARY_PATH: String? = null
    private var PATH: String? = null
    private var ENV_SSL_CERT_FILE: String? = null
    private var OPEN_SSL_CONF: String? = null
    private var ENV_PYTHONHOME: String? = null
    private var TMPDIR: String = ""

    val isFfmpegAvailable: Boolean
        get() = ::ffmpegLocation.isInitialized && ffmpegLocation.isAvailable
    val isNodeAvailable: Boolean
        get() = ::nodeLocation.isInitialized && nodeLocation.isAvailable
    val isDenoAvailable: Boolean
        get() = ::denoLocation.isInitialized && denoLocation.isAvailable
    val isQuickJsAvailable: Boolean
        get() = ::quickJsLocation.isInitialized && quickJsLocation.isAvailable
    val isAria2Available: Boolean
        get() = ::aria2Location.isInitialized && aria2Location.isAvailable
    val isPythonAvailable: Boolean
        get() = ::pythonLocation.isInitialized && pythonLocation.isAvailable

    val envLdLibraryPath: String?
        get() = ENV_LD_LIBRARY_PATH

    fun executeFfmpeg(args: List<String>, timeoutSeconds: Long = 60): Boolean {
        if (!isFfmpegAvailable) return false
        val ffmpegBin = ffmpegLocation.executable.absolutePath
        val pb = ProcessBuilder(listOf(ffmpegBin) + args)
        pb.redirectErrorStream(true)
        ENV_LD_LIBRARY_PATH?.let { pb.environment()["LD_LIBRARY_PATH"] = it }
        PATH?.let { pb.environment()["PATH"] = it }
        return try {
            val proc = pb.start()
            proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            proc.exitValue() == 0
        } catch (e: Exception) {
            false
        }
    }

    fun init(appContext: Context) {
        if (initialized) return

        synchronized(initLock) {
            if (initialized) return
            val baseDir = File(appContext.noBackupFilesDir, BASENAME).apply { if (!exists()) mkdir() }

            val python = Python.getInstance()
            val ffmpeg = FFmpeg.getInstance()
            val aria2c = Aria2c.getInstance()
            val nodeJS = NodeJS.getInstance()
            val quickJS = QuickJS.getInstance()
            val deno = Deno.getInstance()

            python.init(appContext)
            ffmpeg.init(appContext)
            aria2c.init(appContext)
            nodeJS.init(appContext)
            quickJS.init(appContext)
            deno.init(appContext)

            //find location of libraries either from bundled or downloaded paths
            pythonLocation = python.location
            ffmpegLocation = ffmpeg.location
            aria2Location = aria2c.location
            nodeLocation = nodeJS.location
            denoLocation = deno.location
            quickJsLocation = quickJS.location

            val ytdlpDir = File(baseDir, ytdlpDirName)
            ytdlpPath = File(ytdlpDir, ytdlpBin)
            initYTDLP(appContext, ytdlpDir)
            WarmYtdlp.prepare(appContext, baseDir)

            val locations = listOf(
                pythonLocation,
                ffmpegLocation,
                aria2Location,
                nodeLocation,
                quickJsLocation,
                denoLocation,
            )

            val ldPaths = mutableListOf<String>()
            locations.forEach {
                val usrLib = File(it.ldDir, "usr/lib")
                if (usrLib.exists()) {
                    ldPaths.add(usrLib.absolutePath)
                } else if (it.ldDir.exists()) {
                    ldPaths.add(it.ldDir.absolutePath)
                }
            }
            ldPaths.add(appContext.applicationInfo.nativeLibraryDir)
            ENV_LD_LIBRARY_PATH = ldPaths.distinct().joinToString(":")

            val binPaths = locations.filter { it.binDir.exists() }.map { it.binDir.absolutePath }.toMutableList()
            binPaths.add(System.getenv("PATH") ?: "/system/bin")
            PATH = binPaths.distinct().joinToString(":")

            ENV_SSL_CERT_FILE = if (pythonLocation.isDownloaded) {
                File(pythonLocation.ldDir.parentFile, "usr/etc/tls/cert.pem").absolutePath
            } else {
                pythonLocation.ldDir.absolutePath + "/usr/etc/tls/cert.pem"
            }

            OPEN_SSL_CONF = ""
            if (nodeLocation.ldDir.exists()) {
                OPEN_SSL_CONF = if (nodeLocation.isDownloaded) {
                    File(nodeLocation.ldDir.parentFile, "usr/etc/tls/openssl.cnf").absolutePath
                } else {
                    nodeLocation.ldDir.absolutePath + "/usr/etc/tls/openssl.cnf"
                }
            }

            ENV_PYTHONHOME = if (pythonLocation.isDownloaded) {
                pythonLocation.ldDir.absolutePath + "/usr"
            } else {
                pythonLocation.ldDir.absolutePath + "/usr"
            }
            TMPDIR = appContext.cacheDir.absolutePath

            initialized = true
            initLatch.countDown()
            updateLatch.countDown()

            runCatching { cleanOldUnpackedYtdlp(ytdlpDir, ytdlpPath!!) }
            prepareUnpackedYtdlpAsync()
        }
    }

    fun reInit(context: Context) {
        synchronized(initLock) {
            initialized = false
            initLatch = CountDownLatch(1)
            init(context)
        }

    }

    fun assertInit(context: Context? = null) {
        if (!initialized) {
            val ctx = context ?: runCatching { com.deniscerri.ytdl.App.instance }.getOrNull()
            if (ctx != null) {
                init(ctx.applicationContext)
            }
        }
        val success = initLatch.await(60, TimeUnit.SECONDS)
        if (!success || !initialized) {
            throw IllegalStateException("Instance not initialized")
        }
    }

    fun assertNoUpdate() {
        val completed = updateLatch.await(2, TimeUnit.MINUTES)
        if (!completed) {
            throw IllegalStateException("Update timed out or failed to complete")
        }
    }

    private fun applyPythonEnvironment(processBuilder: ProcessBuilder) {
        processBuilder.environment().apply {
            this["LD_LIBRARY_PATH"] = ENV_LD_LIBRARY_PATH
            if (OPEN_SSL_CONF != "") {
                this["OPENSSL_CONF"] = OPEN_SSL_CONF
            }
            this["SSL_CERT_FILE"] = ENV_SSL_CERT_FILE
            this["PATH"] = PATH
            this["PYTHONHOME"] = ENV_PYTHONHOME
            this["HOME"] = ENV_PYTHONHOME
            this["TMPDIR"] = TMPDIR
            // lines reach the app (and the log) the moment yt-dlp prints them
            this["PYTHONUNBUFFERED"] = "1"
            remove("PYTHONDONTWRITEBYTECODE")
        }
    }

    /*
     * yt-dlp ships as a zip app. Python can't keep compiled bytecode for modules imported from a zip,
     * so every single run recompiled yt-dlp's core (YoutubeDL, utils, extractor index...) from source.
     * On a phone that is most of the seconds before the first line of output.
     * We unpack it once per yt-dlp version into a folder and compile it in the background; Python then
     * loads the cached bytecode and starts several times faster. Until that is ready, the zip is used.
     */
    private const val UNPACKED_PREFIX = "unpacked_"
    private const val SOURCE_MARKER = ".source"
    private const val COMPILED_MARKER = ".compiled"
    @Volatile private var unpackedYtdlpDir: File? = null
    @Volatile private var preparingUnpacked = false

    private fun ytdlpSignature(binary: File) = "${binary.length()}_${binary.lastModified()}"

    /** What python is pointed at: the unpacked folder when it matches the current yt-dlp, else the zip app. */
    private fun ytdlpEntryPoint(): File {
        val binary = ytdlpPath!!
        val dir = unpackedYtdlpDir
        if (dir != null && File(dir, "__main__.py").isFile &&
            runCatching { File(dir, SOURCE_MARKER).readText() }.getOrNull() == ytdlpSignature(binary)) {
            return dir
        }
        prepareUnpackedYtdlpAsync()
        return binary
    }

    private fun prepareUnpackedYtdlpAsync() {
        synchronized(this) {
            if (preparingUnpacked) return
            preparingUnpacked = true
        }
        Thread {
            try {
                prepareUnpackedYtdlp()
            } catch (e: Throwable) {
                android.util.Log.w("RuntimeManager", "Could not unpack yt-dlp, using the zip app", e)
                ytdlpPath?.let { startWarm(it) }
            } finally {
                preparingUnpacked = false
            }
        }.apply {
            name = "ytdlp-unpack"
            // unpacking is quick and the first download waits for it, so it runs at normal priority
            priority = Thread.NORM_PRIORITY
            isDaemon = true
            start()
        }
    }

    private fun prepareUnpackedYtdlp() {
        val binary = ytdlpPath ?: return
        if (!binary.isFile || binary.length() == 0L) return
        val parent = binary.parentFile ?: return
        val signature = ytdlpSignature(binary)
        val target = File(parent, UNPACKED_PREFIX + signature)

        val alreadyUnpacked = File(target, "__main__.py").isFile &&
                runCatching { File(target, SOURCE_MARKER).readText() }.getOrNull() == signature
        if (!alreadyUnpacked) {
            val tmp = File(parent, "unpacking_tmp")
            tmp.deleteRecursively()
            tmp.mkdirs()
            val root = tmp.canonicalPath + File.separator
            java.util.zip.ZipFile(binary).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val out = File(tmp, entry.name)
                    if (!out.canonicalPath.startsWith(root)) continue
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
                    }
                }
            }
            if (!File(tmp, "__main__.py").isFile) throw IOException("yt-dlp zip app has no __main__.py")
            File(tmp, SOURCE_MARKER).writeText(signature)
            target.deleteRecursively()
            if (!tmp.renameTo(target)) throw IOException("could not move unpacked yt-dlp into place")
        }
        unpackedYtdlpDir = target
        // keep a python with yt-dlp loaded from here on, so downloads don't pay for start-up
        startWarm(target)

        // compile everything once, so even the first download after an update starts fast
        if (!File(target, COMPILED_MARKER).exists() && ::pythonLocation.isInitialized) {
            // compiling is background work: run it (and the python it starts) at the lowest priority
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LOWEST) }
            val pb = ProcessBuilder(
                pythonLocation.executable.absolutePath, "-m", "compileall", "-q", "-j", "1", target.absolutePath
            ).redirectErrorStream(true)
            applyPythonEnvironment(pb)
            val process = pb.start()
            process.inputStream.use { it.readBytes() }
            if (process.waitFor() == 0) {
                File(target, COMPILED_MARKER).writeText("ok")
            }
        }
    }

    private fun startWarm(entry: File) {
        val binary = ytdlpPath ?: return
        if (!::pythonLocation.isInitialized) return
        WarmYtdlp.start(
            python = pythonLocation.executable,
            entry = entry,
            signature = ytdlpSignature(binary),
            ffmpeg = if (isFfmpegAvailable) ffmpegLocation.executable.absolutePath else null,
            env = ::applyPythonEnvironment
        )
    }

    /**
     * Gets yt-dlp ready in the background as early as possible: when the app opens, a link is shared
     * or the quality sheet opens. Returns at once; safe to call often.
     */
    fun warmUp(context: Context) {
        val appContext = context.applicationContext
        Thread {
            runCatching {
                init(appContext)
                ensureWarm()
            }
        }.apply {
            name = "ytdlp-warmup"
            isDaemon = true
            start()
        }
    }

    /** Makes sure the warm yt-dlp is running for the current yt-dlp, without waiting for it. */
    private fun ensureWarm() {
        val binary = ytdlpPath ?: return
        if (WarmYtdlp.isReadyFor(ytdlpSignature(binary))) return
        val entry = ytdlpEntryPoint()
        if (entry != binary) startWarm(entry)
    }

    /** How a run was started, as passed to onLaunch. */
    const val LAUNCH_WARM = "warm"
    const val LAUNCH_UNPACKED = "unpacked"
    const val LAUNCH_ZIP = "zip"

    /** How long a download waits for the always-ready yt-dlp before starting its own python. */
    private const val WARM_WAIT_MS = 20_000L

    /** Old unpacked versions are only removed at start-up, when no yt-dlp process can be using them. */
    private fun cleanOldUnpackedYtdlp(ytdlpDir: File, binary: File) {
        val keep = UNPACKED_PREFIX + ytdlpSignature(binary)
        ytdlpDir.listFiles()?.forEach {
            if (it.isDirectory && ((it.name.startsWith(UNPACKED_PREFIX) && it.name != keep) || it.name == "unpacking_tmp")) {
                it.deleteRecursively()
            }
        }
    }

    @Throws(ExecuteException::class)
    fun initYTDLP(appContext: Context, ytdlpDir: File) {
        if (!ytdlpDir.exists()) ytdlpDir.mkdirs()
        val ytdlpBinary = File(ytdlpDir, ytdlpBin)
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
        val lastBundledSize = prefs.getLong("bundled_ytdlp_raw_size", 0L)
        try {
            val rawFd = appContext.resources.openRawResourceFd(R.raw.ytdlp)
            val currentRawLength = rawFd?.length ?: 0L
            rawFd?.close()

            val needsUpdate = !ytdlpBinary.exists() || ytdlpBinary.length() == 0L || (currentRawLength > 0L && currentRawLength != lastBundledSize)
            if (needsUpdate) {
                val inputStream = appContext.resources.openRawResource(R.raw.ytdlp)
                FileUtils.copyInputStreamToFile(inputStream, ytdlpBinary)
                if (currentRawLength > 0L) {
                    prefs.edit().putLong("bundled_ytdlp_raw_size", currentRawLength).apply()
                }
            }
        } catch (e: Exception) {
            if (!ytdlpBinary.exists() || ytdlpBinary.length() == 0L) {
                try {
                    val inputStream = appContext.resources.openRawResource(R.raw.ytdlp)
                    FileUtils.copyInputStreamToFile(inputStream, ytdlpBinary)
                } catch (ex: Exception) {
                    FileUtils.deleteQuietly(ytdlpDir)
                    throw ExecuteException("failed to initialize", ex)
                }
            }
        }
    }

    fun destroyProcessById(id: String): Boolean {
        if (idProcessMap.containsKey(id)) {
            val p = idProcessMap[id]
            var alive = true

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                alive = p?.isAlive == true
            }
            if (alive && p != null) {
                val pid = getProcessPid(p)
                if (pid > 0) {
                    destroyChildProcesses(pid)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    p.destroyForcibly()
                } else {
                    p.destroy()
                }
                idProcessMap.remove(id)
                return true
            }
            idProcessMap.remove(id)
        }
        return false
    }

    /**
     * Stops a run that got stuck, but keeps it registered, so [execute] reports it as a failed run
     * (which the caller can retry) and not as a pause or cancel by the user.
     */
    fun killStuckProcess(id: String) {
        val p = idProcessMap[id] ?: return
        if (p is WarmYtdlp.WarmProcess) {
            p.destroy()
            return
        }
        val pid = getProcessPid(p)
        if (pid > 0) destroyChildProcesses(pid)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) p.destroyForcibly() else p.destroy()
    }

    private fun getProcessPid(p: Process): Int {
        return try {
            val field = p.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            field.getInt(p)
        } catch (e: Exception) {
            -1
        }
    }

    private fun destroyChildProcesses(pid: Int) : Boolean {
        if (pid <= 0) return false
        return try {
            val command = "pkill -9 -P $pid; kill -9 -$pid; kill -9 $pid"
            val processBuilder = ProcessBuilder("/system/bin/sh", "-c", command)
            val process = processBuilder.start()
            process.waitFor()
            true
        } catch (e: Exception) {
            false
        }
    }

    class CanceledException : Exception()

    fun execute(
        request: YTDLRequest,
        processId: String? = null,
        redirectErrorStream: Boolean = false,
        usingCacheDir: Boolean = false,
        onLaunch: ((String, Long) -> Unit)? = null,
        allowWarm: Boolean = true,
        // a download: run it through the MWYD script even when the warm server isn't up, so it gets the
        // same faster finishing (and, unless noSplit, the parallel parts)
        patched: Boolean = false,
        noSplit: Boolean = false,
        callback: ((Float, Long, String) -> Unit)? = null
    ) : ExecuteResponse {
        assertInit()
        assertNoUpdate()

        if (processId != null && idProcessMap.containsKey(processId)) {
            throw ExecuteException("Process ID already exists")
        }

        if (isFfmpegAvailable) {
            request.addOption("--ffmpeg-location", ffmpegLocation.executable.absolutePath)
        }

        if (isNodeAvailable) {
            request.addOption("--js-runtimes", "node:${nodeLocation.executable.absolutePath}")
        }

        if (isDenoAvailable) {
            request.addOption("--js-runtimes", "deno:${denoLocation.executable.absolutePath}")
        }

        if (isQuickJsAvailable) {
            request.addOption("--js-runtimes", "quickjs:${quickJsLocation.executable.absolutePath}")
        }

        if (request.buildCommand().contains("libaria2c.so")) {
            request.addOption(
                    "--external-downloader-args",
                    "aria2c:--ca-certificate=$ENV_SSL_CERT_FILE"
                )
        }

        if (!usingCacheDir) {
            request.addOption("--no-cache-dir")
        }

        val startTime = System.currentTimeMillis()
        val args = request.buildCommand()
        // self-updates must rewrite the zip app itself, never the unpacked copy
        val selfUpdate = args.any { it == "-U" || it == "--update" || it == "--update-to" }

        var waitedMs = 0L
        val warm = if (selfUpdate || !allowWarm) null else {
            val signature = ytdlpSignature(ytdlpPath!!)
            if (!WarmYtdlp.isReadyFor(signature)) {
                runCatching { ensureWarm() }
                // The always-ready yt-dlp is on its way (the app was just opened or updated). A second
                // python started next to it takes about as long and slows both down, so wait for it.
                val waitStart = System.currentTimeMillis()
                val deadline = waitStart + WARM_WAIT_MS
                while (!WarmYtdlp.isReadyFor(signature) && (WarmYtdlp.isStarting() || preparingUnpacked)) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) break
                    WarmYtdlp.awaitReady(signature, minOf(250L, left))
                }
                waitedMs = System.currentTimeMillis() - waitStart
            }
            if (WarmYtdlp.isReadyFor(signature)) WarmYtdlp.launch(args, redirectErrorStream, noSplit) else null
        }

        val entryPoint = if (selfUpdate) ytdlpPath!! else ytdlpEntryPoint()
        val script = if (patched && !selfUpdate) WarmYtdlp.script()?.takeIf { it.isFile } else null
        val fullCommand = if (script != null) {
            listOf(pythonLocation.executable.absolutePath, "-u", script.absolutePath, entryPoint.absolutePath, "--once") +
                (if (noSplit) listOf("--mwyd-no-split") else emptyList()) + args
        } else {
            mutableListOf<String>(pythonLocation.executable.absolutePath, entryPoint.absolutePath) + args
        }

        val processBuilder = ProcessBuilder(fullCommand).redirectErrorStream(redirectErrorStream)
        applyPythonEnvironment(processBuilder)

        val outBuffer = StringBuffer()
        val errBuffer = StringBuffer()

        val process = try {
            (warm ?: WarmYtdlp.startAtNormalPriority(processBuilder)).also {
                if (processId != null) idProcessMap[processId] = it
            }
        } catch (e: IOException) {
            throw ExecuteException(e)
        }
        runCatching {
            onLaunch?.invoke(
                when {
                    warm != null -> LAUNCH_WARM
                    entryPoint.isDirectory -> LAUNCH_UNPACKED
                    else -> LAUNCH_ZIP
                },
                waitedMs
            )
        }

        return try {
            val stdOutProcessor = StreamProcessExtractor(outBuffer, process.inputStream, callback)
            val stdErrProcessor = StreamGobbler(errBuffer, process.errorStream)

            stdOutProcessor.join()
            stdErrProcessor.join()

            val exitCode = process.waitFor()
            val out = outBuffer.toString()
            val err = errBuffer.toString()

            val successCodes = listOf(
                0, //Everything is successful
            )

            if (!successCodes.contains(exitCode)) {
                // Check if process was manually killed (removed from map)
                if (processId != null && !idProcessMap.containsKey(processId)) throw CanceledException()
                val errorMsg = if (err.isNotBlank()) err else out
                throw ExecuteException(errorMsg)
            }

            ExecuteResponse(fullCommand, exitCode, System.currentTimeMillis() - startTime, out, err)
        } catch (e: InterruptedException) {
            process.destroy()
            throw e
        } finally {
            if (processId != null) idProcessMap.remove(processId)
        }
    }

    @Synchronized
    @Throws(ExecuteException::class)
    fun updateYTDL(
        appContext: Context,
        updateChannel: UpdateChannel = UpdateChannel.STABLE
    ): UpdateStatus? {
        assertInit()

        synchronized(updateLock) {
            if (updateLatch.count >= 0) {
                updateLatch = CountDownLatch(1)
            }
        }

        return try {
            YTDLUpdater.update(appContext, updateChannel)
        } catch (e: IOException) {
            throw ExecuteException("failed to update youtube-dl", e)
        } finally {
            synchronized(updateLock) {
                updateLatch.countDown()
            }
        }
    }

    fun version(appContext: Context?): String? {
        return YTDLUpdater.version(appContext)
    }

    fun versionName(appContext: Context?): String? {
        return YTDLUpdater.versionName(appContext)
    }

    enum class UpdateStatus {
        DONE, ALREADY_UP_TO_DATE
    }

    open class UpdateChannel(val apiUrl: String) {
        object STABLE : UpdateChannel("https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest")
        object NIGHTLY :
            UpdateChannel("https://api.github.com/repos/yt-dlp/yt-dlp-nightly-builds/releases/latest")
        object MASTER :
            UpdateChannel("https://api.github.com/repos/yt-dlp/yt-dlp-master-builds/releases/latest")

        companion object {
            @JvmField
            val _STABLE: STABLE = STABLE

            @JvmField
            val _NIGHTLY: NIGHTLY = NIGHTLY

            @JvmField
            val _MASTER: MASTER = MASTER
        }
    }

    @JvmStatic
    fun getInstance() = this
}