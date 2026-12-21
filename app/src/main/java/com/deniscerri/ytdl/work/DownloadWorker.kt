package com.deniscerri.ytdl.work

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.widget.Toast
import androidx.preference.PreferenceManager
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.afollestad.materialdialogs.utils.MDUtil.getStringArray
import com.deniscerri.ytdl.App
import com.deniscerri.ytdl.MainActivity
import com.deniscerri.ytdl.R
import com.deniscerri.ytdl.core.RuntimeManager
import com.deniscerri.ytdl.core.models.YTDLRequest
import com.deniscerri.ytdl.database.DBManager
import com.deniscerri.ytdl.database.models.DownloadItem
import com.deniscerri.ytdl.database.models.HistoryItem
import com.deniscerri.ytdl.database.models.LogItem
import com.deniscerri.ytdl.database.repository.DownloadRepository
import com.deniscerri.ytdl.database.repository.LogRepository
import com.deniscerri.ytdl.database.repository.ResultRepository
import com.deniscerri.ytdl.util.Extensions.getIDFromYoutubeURL
import com.deniscerri.ytdl.util.Extensions.getMediaDuration
import com.deniscerri.ytdl.util.Extensions.toStringDuration
import com.deniscerri.ytdl.util.FileUtil
import com.deniscerri.ytdl.util.InfoPrefetcher
import com.deniscerri.ytdl.util.extractors.ytdlp.QuickInfoJson
import com.deniscerri.ytdl.util.NotificationUtil
import com.deniscerri.ytdl.util.SubtitleAdjuster
import com.deniscerri.ytdl.util.WorkerEventBus
import com.deniscerri.ytdl.util.extractors.ytdlp.YTDLPUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit


class DownloadWorker(
    private val context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val workNotif = NotificationUtil(App.instance).createDefaultWorkerNotification()

        return ForegroundInfo(
            1000000000,
            workNotif,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }



    @OptIn(ExperimentalStdlibApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @SuppressLint("RestrictedApi")
    override suspend fun doWork(): Result {
        if (isStopped) return Result.Failure()

        // One worker runs the queue at a time. Another one that starts meanwhile (resume, a scheduled
        // start, Wi-Fi coming back) hands its items to the running one instead of giving up, so they
        // aren't left waiting until the app is restarted.
        val myPriority = (inputData.getLongArray("priority_item_ids") ?: longArrayOf()).toList()
        val myContinue = inputData.getBoolean("continue_after_priority_ids", true)
        val handedOver = synchronized(queueLock) {
            val other = queueRunner
            if (other != null && other !== this && !other.isStopped) {
                pendingPriority.addAll(myPriority)
                if (myContinue) pendingContinue = true
                queueKick.value = queueKick.value + 1
                true
            } else {
                queueRunner = this
                false
            }
        }
        if (handedOver) return Result.success()

        try {
            return runQueue()
        } finally {
            val leftOver = synchronized(queueLock) {
                // if another worker runs the queue by now, what was handed over is its own
                if (queueRunner !== this) return@synchronized null
                queueRunner = null
                val ids = pendingPriority.toList()
                val cont = pendingContinue
                pendingPriority.clear()
                pendingContinue = false
                if (ids.isEmpty() && !cont) null else ids to cont
            }
            // handed to this worker just as it was stopped: start them in a new one
            leftOver?.let { (ids, cont) -> runCatching { enqueueQueueRunner(context, ids, cont) } }
        }
    }

    /** True when the queue may stop here; false when another worker just handed over new items. */
    /**
     * Whether the app may download a YouTube video's files itself (see NativeTransfer): not when the
     * user routes downloads through a proxy, IPv4 only, aria2c or a speed limit, which only yt-dlp knows.
     */
    /**
     * Reads the video's links with NewPipe (as the download sheet does) when the item has none.
     * NewPipe asks YouTube the way its own app does, so it often still gets the links when YouTube
     * asks yt-dlp to prove it isn't a bot. True when the item can now use them.
     */
    private fun readLinksWithNewPipe(item: DownloadItem): Boolean {
        val found = java.util.concurrent.atomic.AtomicReference<List<com.deniscerri.ytdl.database.models.Format>?>(null)
        val t = Thread({
            runCatching { com.deniscerri.ytdl.util.extractors.newpipe.NewPipeUtil(context).getFormats(item.url).getOrNull() }
                .getOrNull()?.let { found.set(it) }
        }, "mwyd-newpipe-links")
        t.start()
        runCatching { t.join(NEWPIPE_LINKS_TIMEOUT_MS) }
        val formats = found.get()?.takeIf { it.isNotEmpty() } ?: return false
        val before = item.allFormats
        item.allFormats = formats.toMutableList()
        if (QuickInfoJson.canUse(item)) return true
        item.allFormats = before
        return false
    }

    private fun nativeStartAllowed(): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return prefs.getBoolean("mwyd_native_start", true) &&
            prefs.getString("proxy", "").isNullOrBlank() &&
            !prefs.getBoolean("force_ipv4", false) &&
            !prefs.getBoolean("aria2", false) &&
            prefs.getString("limit_rate", "").isNullOrBlank()
    }

    private fun releaseQueue(): Boolean {
        synchronized(queueLock) {
            if (pendingPriority.isNotEmpty() || pendingContinue) return false
            if (queueRunner === this) queueRunner = null
            return true
        }
    }

    @OptIn(ExperimentalStdlibApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @SuppressLint("RestrictedApi")
    private suspend fun runQueue(): Result {
        setForegroundSafely()

        RuntimeManager.getInstance().init(context)
        runCatching { RuntimeManager.getInstance().assertInit(context) }

        val notificationUtil = NotificationUtil(App.instance)
        val dbManager = DBManager.getInstance(context)
        val dao = dbManager.downloadDao
        val historyDao = dbManager.historyDao
        val commandTemplateDao = dbManager.commandTemplateDao
        val logRepo = LogRepository(dbManager.logDao)
        val resultRepo = ResultRepository(dbManager.resultDao, commandTemplateDao, context)
        val ytdlpUtil = YTDLPUtil(context, commandTemplateDao)
        val handler = Handler(Looper.getMainLooper())
        val alarmScheduler = AlarmScheduler(context)
        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

        // Reset any orphaned Active downloads from a previously killed app process
        val activeDownloadsAtStart = dao.getActiveDownloadsList()
        activeDownloadsAtStart.forEach {
            if (!RuntimeManager.idProcessMap.containsKey(it.id.toString())) {
                it.status = DownloadRepository.Status.Queued.toString()
                dao.update(it)
            } else {
                runningYTDLInstances.add(it.id)
            }
        }

        val priorityItemIDs = Collections.synchronizedList(
            (inputData.getLongArray("priority_item_ids") ?: longArrayOf()).toMutableList()
        )
        var continueAfterPriorityIds = inputData.getBoolean("continue_after_priority_ids", true)
        // Read the queue again whenever another worker hands over items: with the time now (a download
        // scheduled for later may be due) and the handed-over items first.
        val queuedItems = queueKick.flatMapLatest {
            synchronized(queueLock) {
                if (pendingPriority.isNotEmpty()) {
                    val handed = pendingPriority.toList()
                    priorityItemIDs.removeAll(handed)
                    priorityItemIDs.addAll(0, handed)
                    pendingPriority.clear()
                }
                if (pendingContinue) continueAfterPriorityIds = true
                pendingContinue = false
            }
            val time = System.currentTimeMillis() + 6000
            val ids = priorityItemIDs.toList()
            if (ids.isEmpty()) dao.getQueuedScheduledDownloadsUntil(time)
            else dao.getQueuedScheduledDownloadsUntilWithPriority(time, ids)
        }

        // this is needed for observe sources call, so it wont create result items
        // [removed]
        //val createResultItem = inputData.getBoolean("createResultItem", true)

        val confTmp = Configuration(context.resources.configuration)
        val locale = if (Build.VERSION.SDK_INT < 33) {
            sharedPreferences.getString("app_language", "")!!.ifEmpty { Locale.getDefault().language }
        }else{
            Locale.getDefault().language
        }.run {
            split("-")
        }.run {
            if (this.size == 1) Locale(this[0]) else Locale(this[0], this[1])
        }
        confTmp.setLocale(locale)
        val metrics = DisplayMetrics()
        val resources = Resources(context.assets, metrics, confTmp)

        val openQueueIntent = Intent(context, MainActivity::class.java)
        openQueueIntent.setAction(Intent.ACTION_VIEW)
        openQueueIntent.putExtra("destination", "Queue")
        val openDownloadQueue = PendingIntent.getActivity(
            context,
            1000000000,
            openQueueIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        queuedItems.collectLatest { allItems ->
            if (this@DownloadWorker.isStopped) return@collectLatest

            // downloads marked "only on Wi-Fi" wait while the phone is on mobile data
            val onMetered = runCatching { connectivityManager.isActiveNetworkMetered }.getOrDefault(true)
            val waitingForWifi = if (onMetered) allItems.filter { it.videoPreferences.onlyOnWifi } else emptyList()
            val items = if (waitingForWifi.isEmpty()) allItems else allItems.filter { !it.videoPreferences.onlyOnWifi }

            val activeDownloads = dao.getActiveDownloadsList()
            activeDownloads.forEach {
                if (RuntimeManager.idProcessMap.containsKey(it.id.toString())) {
                    runningYTDLInstances.add(it.id)
                }
            }

            val running = synchronized(runningYTDLInstances) { ArrayList(runningYTDLInstances) }
            val useScheduler = sharedPreferences.getBoolean("use_scheduler", false)

            // An item first in line that was paused, cancelled or removed before it started would hold
            // its place forever and nothing after it would start. Drop those.
            priorityItemIDs.toList().forEach { id ->
                if (id in running) return@forEach
                val status = runCatching { dao.checkStatus(id) }.getOrNull()
                if (status != DownloadRepository.Status.Queued && status != DownloadRepository.Status.Scheduled) {
                    priorityItemIDs.remove(id)
                }
            }
            // the ones first in line that can start now (not waiting for Wi-Fi or for a later time)
            val readyPriority = priorityItemIDs.toList().filter { id -> items.any { it.id == id } }

            // stop here: start a Wi-Fi-only worker for what waits on Wi-Fi, unless items were just handed over
            fun stopQueue(): Boolean {
                if (!releaseQueue()) return false
                if (waitingForWifi.isNotEmpty()) {
                    DownloadRepository.startWifiOnlyWorker(context, waitingForWifi.map { it.id })
                }
                WorkManager.getInstance(context).cancelWorkById(this@DownloadWorker.id)
                return true
            }

            if (items.isEmpty() && running.isEmpty()) {
                stopQueue()
                return@collectLatest
            }

            if (useScheduler){
                if (items.none{it.downloadStartTime > 0L} && running.isEmpty() && !alarmScheduler.isDuringTheScheduledTime()) {
                    stopQueue()
                    return@collectLatest
                }
            }

            if (readyPriority.isEmpty() && !continueAfterPriorityIds && running.isEmpty()) {
                stopQueue()
                return@collectLatest
            }

            val concurrentDownloads = (sharedPreferences.getInt("concurrent_downloads", 1) - running.size).coerceAtLeast(0)
            val eligibleDownloads = if (readyPriority.isNotEmpty()) {
                val tmp = readyPriority.take(concurrentDownloads)
                items.filter { it.id !in running && tmp.contains(it.id) }
            }else if (continueAfterPriorityIds) {
                items.take(concurrentDownloads).filter {  it.id !in running }
            } else emptyList()

            eligibleDownloads.forEach{downloadItem ->
                runningYTDLInstances.add(downloadItem.id)
                val notification = notificationUtil.createDownloadServiceNotification(openDownloadQueue, downloadItem.title.ifEmpty { downloadItem.url })
                notificationUtil.notify(downloadItem.id.toInt(), notification)

                CoroutineScope(Dispatchers.IO).launch {
                    try {
                    val logString = StringBuilder()
                    var logItem: LogItem? = null
                    val logDownloads = sharedPreferences.getBoolean("log_downloads", true) && !downloadItem.incognito
                    val startedAt = System.currentTimeMillis()
                    val stepLines = StringBuilder()
                    var quickInfoJson: File? = null
                    // the files the app downloads itself, without waiting for yt-dlp (see NativeTransfer)
                    var nativeParts: List<NativeTransfer.Part> = emptyList()
                    // the links were read with NewPipe in the worker (once per download)
                    var newPipeTried = false
                    val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
                    fun elapsed(): String = String.format(Locale.US, "%.1fs", (System.currentTimeMillis() - startedAt) / 1000.0)
                    val outputLines = StringBuffer()
                    val pendingLog = StringBuilder()
                    val logMutex = kotlinx.coroutines.sync.Mutex()
                    var lastLogFlushAt = 0L
                    // writes what was collected since the last write, in order
                    suspend fun flushLog() {
                        logMutex.lock()
                        try {
                            val chunk = synchronized(pendingLog) { pendingLog.toString().also { pendingLog.setLength(0) } }
                            if (chunk.isNotEmpty() && logDownloads && logItem != null && logItem!!.id > 0L) {
                                logRepo.update(chunk.trimEnd('\n'), logItem!!.id)
                            }
                        } finally {
                            logMutex.unlock()
                        }
                    }
                    // one timestamped line in this video's log, so slow steps can be seen afterwards
                    var launched = false
                    suspend fun step(text: String) {
                        val line = "[${clock.format(Date())}] $text"
                        stepLines.append(line).append('\n')
                        if (logDownloads && logItem != null && logItem!!.id > 0L) {
                            logRepo.update(line, logItem!!.id)
                        }
                        // until yt-dlp prints something, the card shows what is happening
                        if (!launched) WorkerEventBus.post(WorkerProgress(0, text, downloadItem.id, downloadItem.logID))
                    }

                    val writtenPath = downloadItem.format.format_note.contains("-P ")
                    val noCache = writtenPath || (!sharedPreferences.getBoolean("cache_downloads", true) && File(FileUtil.formatPath(downloadItem.downloadPath)).canWrite())
                    val downloadLocation = downloadItem.downloadPath
                    val keepCache = sharedPreferences.getBoolean("keep_cache", false)
                    val cacheDir = FileUtil.getCacheDownloadsPath(context)
                    val tempFileDir = File(cacheDir, downloadItem.id.toString())
                    // the finished video is written here, inside the download folder (see FileUtil.getStageDir)
                    val stageDir = if (noCache) null else FileUtil.getStageDir(context, downloadItem)
                    var request: YTDLRequest? = null
                    var commandString = ""
                    var initialLogDetails = ""

                    val logHeader = downloadLogHeader(downloadItem)

                    runCatching {
                        // Open this video's log right away, so it can be read while the download is still starting
                        WorkerEventBus.clear(downloadItem.id)
                        if (logDownloads) {
                            // the log opened when it was added to the list, if it is still only that
                            val queuedLog = downloadItem.logID?.takeIf { it > 0L }
                                ?.let { id -> runCatching { logRepo.getItem(id) }.getOrNull() }
                                ?.takeIf { l -> !l.content.contains("Command:") }
                            if (queuedLog != null) {
                                logItem = queuedLog
                                val earlier = queuedLog.content.removePrefix(logHeader).trim('\n')
                                if (earlier.isNotEmpty()) stepLines.append(earlier).append('\n')
                            } else {
                                val startLog = LogItem(
                                    0,
                                    downloadItem.title.ifBlank { downloadItem.playlistTitle.ifEmpty { downloadItem.url } },
                                    logHeader,
                                    downloadItem.format,
                                    downloadItem.type,
                                    System.currentTimeMillis(),
                                )
                                startLog.id = logRepo.insert(startLog)
                                logItem = startLog
                                downloadItem.logID = startLog.id
                            }
                            downloadItem.status = DownloadRepository.Status.Active.toString()
                            dao.update(downloadItem)
                        }
                        step(resources.getString(R.string.log_step_started))

                        RuntimeManager.getInstance().assertInit(context)

                        // The sheet already resolved every stream with NewPipe. Hand those links to yt-dlp
                        // so it doesn't repeat the whole extraction before the transfer can start.
                        val hasCachedInfo = downloadItem.playlistURL.isNullOrBlank() && ytdlpUtil.hasFreshInfoJson(downloadItem.url)
                        // No links from the sheet (shared straight to download, or the sheet couldn't read
                        // them): read them with NewPipe first. yt-dlp's own reading is slower and is the one
                        // YouTube more often stops with "confirm you're not a bot".
                        if (!hasCachedInfo && downloadItem.playlistURL.isNullOrBlank() &&
                            !QuickInfoJson.canUse(downloadItem) && QuickInfoJson.eligible(downloadItem)) {
                            newPipeTried = true
                            step(resources.getString(R.string.log_step_newpipe_links))
                            val got = readLinksWithNewPipe(downloadItem)
                            step(resources.getString(if (got) R.string.log_step_newpipe_links_ok else R.string.log_step_newpipe_links_failed, elapsed()))
                        }
                        if (downloadItem.playlistURL.isNullOrBlank()) {
                            // The transfer itself doesn't need yt-dlp, only the finishing does: when the app can
                            // download the files from these links itself, it starts at once (below) and yt-dlp
                            // takes the files when it's ready.
                            val plan = if (nativeStartAllowed()) QuickInfoJson.planNative(
                                downloadItem,
                                sharedPreferences.getString("video_codec", "avc|h264") ?: "",
                                sharedPreferences.getString("audio_language", "") ?: ""
                            ) else null
                            if (plan != null) {
                                val dir = File(tempFileDir, NATIVE_DIR)
                                runCatching { dir.deleteRecursively() }
                                val files = LinkedHashMap<com.deniscerri.ytdl.database.models.Format, File>()
                                plan.forEach { f -> files[f] = QuickInfoJson.nativeFile(dir, f) }
                                quickInfoJson = QuickInfoJson.write(context, downloadItem, files)
                                if (quickInfoJson != null) {
                                    nativeParts = files.map { (f, file) ->
                                        NativeTransfer.Part(f.format_id, f.url!!, QuickInfoJson.sizeOf(f), QuickInfoJson.headersFor(f), file)
                                    }
                                    // the connection to YouTube's server is opened while the rest gets ready
                                    NativeTransfer.warmUp(nativeParts.first().url)
                                }
                            }
                            if (quickInfoJson == null && !hasCachedInfo) quickInfoJson = QuickInfoJson.write(context, downloadItem)
                        }
                        when {
                            nativeParts.isNotEmpty() || (quickInfoJson != null && !hasCachedInfo) -> step(resources.getString(R.string.log_step_quick_info))
                            hasCachedInfo -> step(resources.getString(R.string.log_step_cached_info))
                        }

                        // Without usable links, wait for the extraction the sheet started instead of
                        // starting a second one, so the request below can load its cached info.
                        if (!hasCachedInfo && quickInfoJson == null && downloadItem.playlistURL.isNullOrBlank() && InfoPrefetcher.isRunning(downloadItem.url)) {
                            step(resources.getString(R.string.log_step_waiting_info))
                            notificationUtil.updateDownloadNotification(
                                downloadItem.id.toInt(),
                                resources.getString(R.string.download_reading_info), 0, 0,
                                downloadItem.title.ifEmpty { downloadItem.url },
                                NotificationUtil.DOWNLOAD_SERVICE_CHANNEL_ID
                            )
                            InfoPrefetcher.awaitIfRunning(downloadItem.url)
                            step(resources.getString(R.string.log_step_info_ready, elapsed()))

                            // the user may have paused or cancelled from the notification while we waited
                            when (runCatching { dao.checkStatus(downloadItem.id) }.getOrNull()) {
                                DownloadRepository.Status.Paused -> throw RuntimeManager.CanceledException()
                                DownloadRepository.Status.Cancelled -> throw IllegalStateException("Cancelled")
                                else -> {}
                            }
                        }

                        if (!hasCachedInfo && quickInfoJson == null && !ytdlpUtil.hasFreshInfoJson(downloadItem.url)) {
                            step(resources.getString(R.string.log_step_full_extraction))
                        }

                        val req = ytdlpUtil.buildYTDLRequest(downloadItem, quickInfoJson)
                        request = req

                        // DISABLED BECAUSE YT_DLP CONSIDERS DOWNLOAD FAILURE IF -U PART FAILS, #1043
//                    val updateYTDLP = sharedPreferences.getBoolean("update_ytdlp_while_downloading", false)
//                    if (updateYTDLP) {
//                        request.addOption("-U")
//                    }

                        downloadItem.status = DownloadRepository.Status.Active.toString()

                        tempFileDir.mkdirs()
                        stageDir?.parentFile?.let { hidden ->
                            runCatching {
                                hidden.mkdirs()
                                // keep half-finished videos out of the gallery
                                File(hidden, ".nomedia").let { n -> if (!n.exists()) n.createNewFile() }
                            }
                        }
                        notificationUtil.cancelDownloadNotification(NotificationUtil.DOWNLOAD_RESUME_NOTIFICATION_ID + downloadItem.id.toInt())

                        commandString = ytdlpUtil.parseYTDLRequestString(req)
                        val commandBlock = "Command:\n$commandString \n\n"
                        if (logDownloads && logItem != null && logItem!!.id > 0L) {
                            logRepo.update(commandBlock, logItem!!.id)
                        }
                        step(resources.getString(R.string.log_step_running))
                        initialLogDetails = logHeader + stepLines.toString() + "\n" + commandBlock
                        logString.append(initialLogDetails)
                        if (logItem == null) {
                            logItem = LogItem(
                                0,
                                downloadItem.title.ifBlank { downloadItem.playlistTitle.ifEmpty { downloadItem.url } },
                                logString.toString(),
                                downloadItem.format,
                                downloadItem.type,
                                System.currentTimeMillis(),
                            )
                        }
                        dao.update(downloadItem)
                        var lastProgressLoggedAt = 0L
                        var lastShownProgress = 0

                        // a step found while yt-dlp runs (callback thread)
                        fun noteStep(text: String) {
                            val stepLine = "[${clock.format(Date())}] $text"
                            stepLines.append(stepLine).append('\n')
                            synchronized(pendingLog) { pendingLog.append(stepLine).append('\n') }
                        }

                        // what the card and the notification say while nothing visible happens
                        fun showStage(text: String) {
                            WorkerEventBus.post(WorkerProgress(lastShownProgress, text, downloadItem.id, downloadItem.logID))
                            notificationUtil.updateDownloadNotification(
                                downloadItem.id.toInt(), text, lastShownProgress, 0,
                                downloadItem.title.ifEmpty { downloadItem.url },
                                NotificationUtil.DOWNLOAD_SERVICE_CHANNEL_ID
                            )
                        }

                        // After the download, yt-dlp merges and adds the title, chapters and cover. Say which of
                        // those is running instead of a full bar, and note in the log how long each one took.
                        val ppStage = java.util.concurrent.atomic.AtomicReference<String?>(null)
                        val ppStageAt = java.util.concurrent.atomic.AtomicLong(0L)
                        fun ppStageFor(line: String): String? {
                            val tag = ppTag.find(line)?.groupValues?.get(1) ?: return null
                            val res = when {
                                tag == "Merger" -> R.string.download_stage_merging
                                tag == "Metadata" -> R.string.download_stage_metadata
                                tag == "EmbedThumbnail" || tag == "ThumbnailsConvertor" -> R.string.download_stage_thumbnail
                                tag == "EmbedSubtitle" -> R.string.download_stage_subtitles
                                tag == "ExtractAudio" -> R.string.download_stage_audio
                                tag == "ffmpeg" || tag.startsWith("Fixup") || tag.startsWith("Video") ||
                                    tag == "ModifyChapters" || tag == "SplitChapters" -> R.string.download_stage_converting
                                else -> return null
                            }
                            return resources.getString(res)
                        }
                        fun endPpStage(now: Long) {
                            val stage = ppStage.getAndSet(null) ?: return
                            noteStep(resources.getString(R.string.log_step_pp_took, stage.removeSuffix("…"), seconds1(now - ppStageAt.get())))
                        }

                        // First try: the fast way (warm yt-dlp, links from the sheet, parts in parallel).
                        // If YouTube refuses the links from the sheet, or the run gets stuck, stop it and try
                        // again with links read fresh. That run still finishes the file the fast way; after
                        // a stall it also fetches each file in one piece. If YouTube refuses the fresh links
                        // in parts too, one more try fetches each file in one piece. If the retry gets stuck,
                        // fail with a clear message.
                        var attempt = 0
                        var retryWarm = true
                        var retryNoSplit = false
                        // YouTube asked yt-dlp to prove it isn't a bot: read the video once more with other
                        // player clients, which YouTube often still serves
                        var otherClients: String? = null

                        // Start the transfer now, from the sheet's links; yt-dlp may still need seconds to be ready.
                        val activeWatchdog = java.util.concurrent.atomic.AtomicReference<StallWatchdog?>(null)
                        val nativePct = java.util.concurrent.atomic.AtomicReference(-1f)
                        var nativeTransfer: NativeTransfer? = null
                        var nativeThread: Thread? = null
                        fun stopNative() {
                            nativeTransfer?.cancel()
                            runCatching { nativeThread?.join(3000) }
                        }
                        if (nativeParts.isNotEmpty()) {
                            var lastNativeLogAt = 0L
                            val firstBytes = java.util.concurrent.atomic.AtomicBoolean(false)
                            val nativeTotal = nativeParts.sumOf { it.size }
                            val nt = NativeTransfer(
                                nativeParts,
                                NativeTransfer.CONNECTIONS,
                                onProgress = { doneBytes, totalBytes, bytesPerSecond, grew ->
                                    val pct = if (totalBytes > 0) (doneBytes * 100f / totalBytes).coerceAtMost(100f) else 0f
                                    nativePct.set(pct)
                                    if (grew && firstBytes.compareAndSet(false, true)) {
                                        noteStep(resources.getString(R.string.log_step_native_first_bytes, elapsed()))
                                    }
                                    val line = nativeProgressLine(pct, totalBytes, doneBytes, bytesPerSecond)
                                    activeWatchdog.get()?.onLine(line, grew, pct)
                                    lastShownProgress = pct.toInt()
                                    WorkerEventBus.post(WorkerProgress(pct.toInt(), line, downloadItem.id, downloadItem.logID))
                                    notificationUtil.updateDownloadNotification(
                                        downloadItem.id.toInt(), line, pct.toInt(), 0,
                                        downloadItem.title.ifEmpty { downloadItem.url },
                                        NotificationUtil.DOWNLOAD_SERVICE_CHANNEL_ID
                                    )
                                    val now = System.currentTimeMillis()
                                    if (now - lastNativeLogAt >= 3000 || doneBytes >= totalBytes) {
                                        lastNativeLogAt = now
                                        val stamped = "[${clock.format(Date(now))}] $line"
                                        outputLines.append(stamped).append('\n')
                                        synchronized(pendingLog) { pendingLog.append(stamped).append('\n') }
                                        logString.append("$line\n")
                                    }
                                },
                                onNote = { msg -> noteStep(resources.getString(R.string.log_step_native_conn_refused, msg)) }
                            )
                            nativeTransfer = nt
                            noteStep(resources.getString(R.string.log_step_native_started,
                                nativeParts.joinToString("+") { it.formatId }, NativeTransfer.CONNECTIONS))
                            nativeThread = Thread({
                                val t0 = System.currentTimeMillis()
                                try {
                                    nt.run()
                                    noteStep(resources.getString(R.string.log_step_native_done,
                                        humanBytes(nativeTotal), seconds1(System.currentTimeMillis() - t0)))
                                } catch (e: Throwable) {
                                    noteStep(resources.getString(R.string.log_step_native_failed, e.message ?: e.toString()))
                                }
                                if (logDownloads) CoroutineScope(Dispatchers.IO).launch { flushLog() }
                            }, "mwyd-native").apply { start() }
                        }

                        val response = run {
                            while (true) {
                                val firstOutput = java.util.concurrent.atomic.AtomicBoolean(false)
                                val splitThisRun = !(attempt > 0 && retryNoSplit)
                                val transferStarted = java.util.concurrent.atomic.AtomicBoolean(false)
                                val combinedProgress = CombinedProgress(
                                    downloadItem.allFormats.filter { f -> f.filesize > 0 }.associate { f -> f.format_id to f.filesize }
                                )
                                val stuckFor = java.util.concurrent.atomic.AtomicReference<String?>(null)
                                val stuckPhase = java.util.concurrent.atomic.AtomicReference<StallWatchdog.Phase?>(null)
                                // "HTTP Error 403" again and again while nothing more arrives: the links are refused
                                val refused = java.util.concurrent.atomic.AtomicInteger(0)
                                val gotData = java.util.concurrent.atomic.AtomicBoolean(false)
                                val linksRefused = java.util.concurrent.atomic.AtomicBoolean(false)
                                val botCheck = java.util.concurrent.atomic.AtomicBoolean(false)
                                // when the download last got further (0 = never in this run)
                                val lastGrowthAt = java.util.concurrent.atomic.AtomicLong(0L)
                                var maxProgress = 0f
                                var attemptLaunchedAt = System.currentTimeMillis()
                                val watchdog: StallWatchdog = StallWatchdog(
                                    startSilenceMs = if (attempt == 0) 75_000L else 150_000L,
                                    transferSilenceMs = 90_000L,
                                    onQuiet = { phase, quietMs ->
                                        val wait = StallWatchdog.seconds(quietMs)
                                        showStage(when (phase) {
                                            StallWatchdog.Phase.STARTING -> resources.getString(R.string.download_waiting_answer, wait)
                                            StallWatchdog.Phase.TRANSFER -> resources.getString(R.string.download_no_data, wait)
                                            StallWatchdog.Phase.FINISHING -> ppStage.get()
                                                ?.let { st -> "$st · ${StallWatchdog.seconds(System.currentTimeMillis() - ppStageAt.get())}" }
                                                ?: resources.getString(R.string.download_finishing)
                                        })
                                    },
                                    onStall = { phase, quietMs ->
                                        val wait = StallWatchdog.seconds(quietMs)
                                        stuckFor.set(wait)
                                        stuckPhase.set(phase)
                                        noteStep(resources.getString(
                                            if (phase == StallWatchdog.Phase.STARTING) R.string.log_step_stalled_start else R.string.log_step_stalled_transfer,
                                            wait
                                        ))
                                        RuntimeManager.getInstance().killStuckProcess(downloadItem.id.toString())
                                    }
                                )

                                activeWatchdog.set(watchdog)
                                RuntimeManager.getInstance().destroyProcessById(downloadItem.id.toString())
                                val result = try {
                                    RuntimeManager.getInstance().execute(
                                        request = request!!,
                                        processId = downloadItem.id.toString(),
                                        redirectErrorStream = true,
                                        usingCacheDir = true,
                                        allowWarm = attempt == 0 || retryWarm,
                                        patched = true,
                                        noSplit = !splitThisRun,
                                        onLaunch = { mode, waitedMs ->
                                            if (waitedMs >= 100) {
                                                noteStep(resources.getString(R.string.log_launch_waited, String.format(Locale.US, "%.1fs", waitedMs / 1000.0)))
                                            }
                                            noteStep(resources.getString(when (mode) {
                                                RuntimeManager.LAUNCH_WARM -> R.string.log_launch_warm
                                                RuntimeManager.LAUNCH_UNPACKED -> R.string.log_launch_unpacked
                                                else -> R.string.log_launch_zip
                                            }))
                                            launched = true
                                            attemptLaunchedAt = System.currentTimeMillis()
                                            watchdog.start()
                                        }
                                    ){ rawProgress, _, rawLine ->
                                        // "2: [download] ..." when video and audio come down at the same time
                                        val line = CombinedProgress.splitPart(rawLine).second
                                        if (firstOutput.compareAndSet(false, true)) {
                                            // on a retry: since this try started, not since the whole download did
                                            noteStep(resources.getString(R.string.log_step_first_output,
                                                if (attempt == 0) elapsed() else seconds1(System.currentTimeMillis() - attemptLaunchedAt)))
                                        }
                                        val isProgressLine = line.startsWith("[download]") && line.contains("% of")
                                        if ((isProgressLine || line.startsWith("[download] Destination:")) && transferStarted.compareAndSet(false, true)) {
                                            noteStep(resources.getString(R.string.log_step_transfer_started, elapsed()))
                                        }

                                        // video and audio count as one download from 0 to 100%
                                        val (fedProgress, fedLine) = combinedProgress.feed(rawProgress, rawLine)
                                        // while the app downloads the files itself, yt-dlp's own lines don't move the bar back
                                        val progress = maxOf(fedProgress, nativePct.get())
                                        val lineAt0 = System.currentTimeMillis()
                                        if (isProgressLine && progress > maxProgress) {
                                            maxProgress = progress
                                            lastGrowthAt.set(lineAt0)
                                            gotData.set(true)
                                        }
                                        // Refused parts are retried 50 times each, with waits of up to 20 s: stop as soon
                                        // as it's clear they keep being refused and nothing else is arriving either.
                                        if (line.contains("HTTP Error 403")) {
                                            val n = refused.incrementAndGet()
                                            if (n == 1) noteStep(resources.getString(R.string.log_step_first_refused))
                                            val grewAt = lastGrowthAt.get()
                                            if (n >= REFUSED_LINKS_LIMIT && (grewAt == 0L || lineAt0 - grewAt >= REFUSED_QUIET_MS) &&
                                                linksRefused.compareAndSet(false, true)) {
                                                noteStep(resources.getString(R.string.log_step_links_refused))
                                                RuntimeManager.getInstance().killStuckProcess(downloadItem.id.toString())
                                            }
                                        }
                                        if (BOT_CHECK.containsMatchIn(line)) botCheck.set(true)
                                        watchdog.onLine(line, isProgressLine, progress)
                                        lastShownProgress = progress.toInt()
                                        val lineAt = System.currentTimeMillis()
                                        val stage = ppStageFor(line)
                                        if (stage != null) {
                                            if (stage != ppStage.get()) {
                                                endPpStage(lineAt)
                                                ppStageAt.set(lineAt)
                                                ppStage.set(stage)
                                            }
                                        } else if (isProgressLine) {
                                            endPpStage(lineAt)
                                        }
                                        val shownLine = stage ?: fedLine
                                        WorkerEventBus.post(WorkerProgress(progress.toInt(), shownLine, downloadItem.id, downloadItem.logID))
                                        val title: String = downloadItem.title.ifEmpty { downloadItem.url }
                                        notificationUtil.updateDownloadNotification(
                                            downloadItem.id.toInt(),
                                            shownLine, progress.toInt(), 0, title,
                                            NotificationUtil.DOWNLOAD_SERVICE_CHANNEL_ID
                                        )

                                        // keep every message, but only one progress line every few seconds, each with its time
                                        val now = System.currentTimeMillis()
                                        val keep = !isProgressLine || line.contains("100%") || now - lastProgressLoggedAt >= 3000
                                        if (keep) {
                                            if (isProgressLine) lastProgressLoggedAt = now
                                            val stamped = "[${clock.format(Date(now))}] $line"
                                            outputLines.append(stamped).append('\n')
                                            synchronized(pendingLog) { pendingLog.append(stamped).append('\n') }
                                            logString.append("$line\n")
                                        }
                                        if (logDownloads && now - lastLogFlushAt >= 1000) {
                                            lastLogFlushAt = now
                                            CoroutineScope(Dispatchers.IO).launch { flushLog() }
                                        }
                                    }
                                } catch (e: Throwable) {
                                    // a stopped or failed first run leaves nothing for the app's own transfer to hand over
                                    if (attempt == 0) stopNative()
                                    if (e is RuntimeManager.CanceledException) throw e
                                    val stuck = stuckFor.get()
                                    val refusedLinks = linksRefused.get()
                                    if (botCheck.get() || BOT_CHECK.containsMatchIn(e.message ?: "")) {
                                        // first: the links as NewPipe reads them, which YouTube often still gives
                                        if (!newPipeTried && QuickInfoJson.eligible(downloadItem)) {
                                            newPipeTried = true
                                            noteStep(resources.getString(R.string.log_step_bot_check_newpipe))
                                            val viaNewPipe = if (readLinksWithNewPipe(downloadItem)) QuickInfoJson.write(context, downloadItem) else null
                                            if (viaNewPipe != null) {
                                                attempt++
                                                clearDir(tempFileDir)
                                                stageDir?.let { d -> clearDir(d) }
                                                QuickInfoJson.delete(quickInfoJson)
                                                quickInfoJson = viaNewPipe
                                                val retryRequest = ytdlpUtil.buildYTDLRequest(downloadItem, viaNewPipe)
                                                request = retryRequest
                                                commandString = ytdlpUtil.parseYTDLRequestString(retryRequest)
                                                synchronized(pendingLog) { pendingLog.append("Command:\n$commandString \n\n") }
                                                outputLines.append("\n")
                                                lastShownProgress = 0
                                                showStage(resources.getString(R.string.download_stage_retrying))
                                                if (logDownloads) flushLog()
                                                continue
                                            }
                                            noteStep(resources.getString(R.string.log_step_newpipe_links_failed, elapsed()))
                                        }
                                        if (otherClients != null) {
                                            // other clients were asked too: only the user can change this (network, sign-in)
                                            throw IllegalStateException(resources.getString(R.string.download_youtube_bot_check), e)
                                        }
                                        otherClients = BOT_CHECK_PLAYER_CLIENTS
                                        attempt++
                                        clearDir(tempFileDir)
                                        stageDir?.let { d -> clearDir(d) }
                                        QuickInfoJson.delete(quickInfoJson)
                                        quickInfoJson = null
                                        val retryRequest = ytdlpUtil.buildYTDLRequest(downloadItem, null, otherClients)
                                        request = retryRequest
                                        commandString = ytdlpUtil.parseYTDLRequestString(retryRequest)
                                        noteStep(resources.getString(R.string.log_step_bot_check_retry))
                                        synchronized(pendingLog) { pendingLog.append("Command:\n$commandString \n\n") }
                                        outputLines.append("\n")
                                        lastShownProgress = 0
                                        showStage(resources.getString(R.string.download_stage_retrying))
                                        if (logDownloads) flushLog()
                                        continue
                                    }
                                    if (stuck == null && !refusedLinks) throw e
                                    val canRetry = attempt == 0 || (refusedLinks && splitThisRun)
                                    if (!canRetry) throw IllegalStateException(resources.getString(R.string.download_stalled_error, stuck ?: "403"), e)
                                    // Fresh links (not the ones from the sheet). The always-ready yt-dlp is skipped
                                    // only when it never said anything; after a stall, each file comes in one piece.
                                    retryWarm = !(stuckPhase.get() == StallWatchdog.Phase.STARTING && !firstOutput.get())
                                    // refused twice: the fresh links are fine whole but not in parts
                                    retryNoSplit = !refusedLinks || attempt > 0
                                    attempt++
                                    // what the stopped run left behind (half-downloaded parts) must not end up
                                    // in the download folder
                                    clearDir(tempFileDir)
                                    stageDir?.let { d -> clearDir(d) }
                                    QuickInfoJson.delete(quickInfoJson)
                                    quickInfoJson = null
                                    val retryRequest = ytdlpUtil.buildYTDLRequest(downloadItem, null, otherClients)
                                    request = retryRequest
                                    commandString = ytdlpUtil.parseYTDLRequestString(retryRequest)
                                    noteStep(resources.getString(if (retryNoSplit) R.string.log_step_retry_plain else R.string.log_step_retry_fresh_links))
                                    synchronized(pendingLog) { pendingLog.append("Command:\n$commandString \n\n") }
                                    outputLines.append("\n")
                                    lastShownProgress = 0
                                    showStage(resources.getString(R.string.download_stage_retrying))
                                    if (logDownloads) flushLog()
                                    continue
                                } finally {
                                    watchdog.stop()
                                }
                                endPpStage(System.currentTimeMillis())
                                stopNative()
                                return@run result
                            }
                            throw IllegalStateException("unreachable")
                        }
                        response
                    }.onSuccess {
                        QuickInfoJson.delete(quickInfoJson)
                        resultRepo.updateDownloadItem(downloadItem)?.apply {
                            dao.updateWithoutUpsert(this)
                        }
                        //val wasQuickDownloaded = resultDao.getCountInt() == 0
                        var saveTookMs = -1L
                        runBlocking {
                            var finalPaths = mutableListOf<String>()

                            if (noCache){
                                WorkerEventBus.post(WorkerProgress(100, "Scanning Files", downloadItem.id, downloadItem.logID))
                                val outputSequence = it.out.split("\n")
                                finalPaths =
                                    outputSequence.asSequence()
                                        .filter { it.startsWith("'/storage") }
                                        .map { it.removeSuffix("\n") }
                                        .map { it.removeSurrounding("'", "'") }
                                        .toMutableList()

                                finalPaths.addAll(
                                    outputSequence.asSequence()
                                        .filter { it.startsWith("[SplitChapters]") && it.contains("Destination: ") }
                                        .map { it.split("Destination: ")[1] }
                                        .map { it.removeSuffix("\n") }
                                        .toList()
                                )

                                finalPaths.sortBy { File(it).lastModified() }
                                finalPaths = finalPaths.distinct().toMutableList()
                                FileUtil.scanMedia(finalPaths, context)
                            }else{
                                if (tempFileDir.exists()) {
                                    val trimRange = if (downloadItem.downloadSections.isNotBlank()) {
                                        SubtitleAdjuster.parseTrimRange(downloadItem.downloadSections)
                                    } else null

                                    if (downloadItem.downloadSections.isNotBlank()) {
                                        val mediaExts = listOf("mp4", "mkv", "webm", "m4a", "mp3", "opus", "flac", "aac", "ogg")
                                        tempFileDir.listFiles()?.filter { f -> f.isFile && mediaExts.contains(f.extension.lowercase()) && !f.name.endsWith(".part") && !f.name.startsWith("fixed_") && !f.name.startsWith("embedded_") }?.forEach { mediaFile ->
                                            sanitizeTrimmedMediaFile(mediaFile)
                                        }
                                    }

                                    val rawSubLang = downloadItem.videoPreferences.subsLanguages.trim()
                                    val singleSubLang = rawSubLang.split(",").map { it.trim().removeSuffix(".*") }.filter { it.isNotBlank() }.let { if (it.size == 1) it[0] else null }
                                    if (singleSubLang != null && singleSubLang != "all") {
                                        filterSingleSubtitleFile(tempFileDir, singleSubLang)
                                        stageDir?.takeIf { d -> d.exists() }?.let { d -> filterSingleSubtitleFile(d, singleSubLang) }
                                    }

                                    if (trimRange != null) {
                                        val subExts = listOf("vtt", "srt")
                                        tempFileDir.listFiles()?.filter { f -> f.isFile && subExts.contains(f.extension.lowercase()) }?.forEach { subFile ->
                                            SubtitleAdjuster.adjustSubtitleFile(subFile, trimRange.first, trimRange.second)
                                        }

                                        if (downloadItem.videoPreferences.embedSubs) {
                                            embedSubtitlesIntoMedia(tempFileDir)
                                        }
                                    }
                                }

                                //move file from internal to set download directory
                                val savingText = resources.getString(R.string.download_stage_saving, FileUtil.formatPath(downloadLocation))
                                val saveStartedAt = System.currentTimeMillis()
                                WorkerEventBus.post(WorkerProgress(100, savingText, downloadItem.id, downloadItem.logID))
                                // a big file can take a while to copy; show that it is still going
                                val savingTicker = launch {
                                    while (true) {
                                        delay(2000)
                                        WorkerEventBus.post(WorkerProgress(100, "$savingText · ${StallWatchdog.seconds(System.currentTimeMillis() - saveStartedAt)}", downloadItem.id, downloadItem.logID))
                                    }
                                }
                                try {
                                    finalPaths = withContext(Dispatchers.IO){
                                        FileUtil.moveFile(tempFileDir.absoluteFile,context, downloadLocation, keepCache){ p ->
                                            WorkerEventBus.post(WorkerProgress(p, savingText, downloadItem.id, downloadItem.logID))
                                        }
                                    }.toMutableList()
                                    // the video itself, already on the same storage: a rename
                                    if (stageDir != null && stageDir.exists()) {
                                        finalPaths.addAll(withContext(Dispatchers.IO) {
                                            FileUtil.moveFile(stageDir.absoluteFile, context, downloadLocation, false) { p ->
                                                WorkerEventBus.post(WorkerProgress(p, savingText, downloadItem.id, downloadItem.logID))
                                            }
                                        })
                                        FileUtil.deleteStageDir(stageDir)
                                    }
                                    finalPaths = finalPaths.filter { !it.matches("\\.(description)|(txt)\$".toRegex()) }.toMutableList()
                                    saveTookMs = System.currentTimeMillis() - saveStartedAt
                                }catch (e: Exception){
                                    e.printStackTrace()
                                    if (e.message?.isNotBlank() == true) {
                                        handler.postDelayed({
                                            Toast.makeText(context, e.message, Toast.LENGTH_SHORT).show()
                                        }, 1000)
                                    }

                                } finally {
                                    savingTicker.cancel()
                                }
                            }


                            val nonMediaExtensions = mutableListOf<String>().apply {
                                addAll(context.getStringArray(R.array.thumbnail_containers_values))
                                addAll(context.getStringArray(R.array.sub_formats_values).filter { it.isNotBlank() })
                                add("description")
                                add("txt")
                            }
                            finalPaths = finalPaths.filter { path -> !nonMediaExtensions.any { path.endsWith(it) } }.toMutableList()
                            request?.let { FileUtil.deleteConfigFiles(it) }
                            if (!keepCache && !noCache) {
                                tempFileDir.deleteRecursively()
                            }

                            //put download in history
                            if (!downloadItem.incognito) {
                                if (request?.hasOption("--download-archive") == true && finalPaths.isEmpty()) {
                                    handler.postDelayed({
                                        Toast.makeText(context, resources.getString(R.string.download_already_exists), Toast.LENGTH_LONG).show()
                                    }, 100)
                                }else{
                                    if (finalPaths.isNotEmpty()) {
                                        val unixTime = System.currentTimeMillis() / 1000
                                        finalPaths.first().apply {
                                            val file = File(this)
                                            var duration = downloadItem.duration
                                            val d = file.getMediaDuration(context)
                                            if (d > 0) duration = d.toStringDuration(Locale.US)

                                            downloadItem.format.filesize = file.length()
                                            downloadItem.format.container = file.extension
                                            downloadItem.duration = duration
                                        }

                                        val historyItem = HistoryItem(0,
                                            downloadItem.url,
                                            downloadItem.title.ifEmpty { downloadItem.playlistTitle },
                                            downloadItem.author,
                                            downloadItem.duration,
                                            downloadItem.thumb,
                                            downloadItem.type,
                                            unixTime,
                                            finalPaths,
                                            downloadItem.website,
                                            downloadItem.format,
                                            downloadItem.format.filesize,
                                            downloadItem.id,
                                            commandString,
                                            logItem?.id?.takeIf { logDownloads && it > 0L })
                                        historyDao.insert(historyItem)
                                    }
                                }
                            }

                            withContext(Dispatchers.Main) {
                                notificationUtil.cancelDownloadNotification(downloadItem.id.toInt())
                                notificationUtil.createDownloadFinished(
                                    downloadItem.id, downloadItem.title, downloadItem.type,  if (finalPaths.isEmpty()) null else finalPaths, resources
                                )
                            }

//                            if (wasQuickDownloaded && createResultItem){
//                                runCatching {
//                                    eventBus.post(WorkerProgress(100, "Creating Result Items", downloadItem.id))
//                                    runBlocking {
//                                        infoUtil.getFromYTDL(downloadItem.url).forEach { res ->
//                                            if (res != null) {
//                                                resultDao.insert(res)
//                                            }
//                                        }
//                                    }
//                                }
//                            }

                            dao.delete(downloadItem.id)

                            if (logDownloads && logItem != null && logItem!!.id > 0L){
                                val finish = StringBuilder()
                                if (saveTookMs >= 0) finish.append("[${clock.format(Date())}] ").append(resources.getString(R.string.log_step_saved_took, seconds1(saveTookMs))).append('\n')
                                finalPaths.forEach { p -> finish.append("[${clock.format(Date())}] ").append(resources.getString(R.string.log_step_saved, p)).append('\n') }
                                finish.append("[${clock.format(Date())}] ").append(resources.getString(R.string.log_step_finished, elapsed()))
                                synchronized(pendingLog) { pendingLog.setLength(0) }
                                logMutex.lock()
                                try {
                                    logRepo.update(logHeader + stepLines.toString() + "\n" + "Command:\n$commandString \n\n" + outputLines.toString() + "\n" + finish.toString(), logItem!!.id, true)
                                } finally {
                                    logMutex.unlock()
                                }
                            }
                        }

                    }.onFailure {
                        request?.let { FileUtil.deleteConfigFiles(it) }
                        QuickInfoJson.delete(quickInfoJson)
                        withContext(Dispatchers.Main){
                            notificationUtil.cancelDownloadNotification(downloadItem.id.toInt())
                        }

                        val currentStatus = runCatching { dao.checkStatus(downloadItem.id) }.getOrNull()
                        val isPaused = it is RuntimeManager.CanceledException || currentStatus == DownloadRepository.Status.Paused
                        val isCancelled = currentStatus == DownloadRepository.Status.Cancelled || this@DownloadWorker.isStopped

                        if (isPaused) {
                            runCatching { step(resources.getString(R.string.log_step_paused)) }
                            // Preserving partial files (.part) for resume; keeping status as Paused without error
                            downloadItem.status = DownloadRepository.Status.Paused.toString()
                            runBlocking {
                                dao.update(downloadItem)
                            }
                            return@onFailure
                        }

                        if (isCancelled) {
                            tempFileDir.deleteRecursively()
                            FileUtil.deleteStageDir(stageDir)
                            return@onFailure
                        }

                        if (it.message?.contains("JSONDecodeError") == true ||
                            it.message?.contains("Requested format is not available") == true ||
                            it.message?.contains("HTTP Error 403") == true ||
                            it.message?.contains("Forbidden") == true) {
                            val cachePath = FileUtil.getInfoJsonPath(context)
                            val id = downloadItem.url.getIDFromYoutubeURL() ?: downloadItem.url
                            val infoJsonName = ytdlpUtil.hash(id)
                            File(cachePath).walkBottomUp().filter { f -> f.name.startsWith(infoJsonName) }.forEach { f -> f.delete() }
                        }

                        val activeLog = logItem ?: LogItem(
                            0,
                            downloadItem.title.ifBlank { downloadItem.playlistTitle.ifEmpty { downloadItem.url } },
                            logString.toString(),
                            downloadItem.format,
                            downloadItem.type,
                            System.currentTimeMillis(),
                        )

                        if (logDownloads && activeLog.id > 0L){
                            flushLog()
                            logRepo.update(it.message ?: "", activeLog.id)
                            logRepo.update("[${clock.format(Date())}] " + resources.getString(R.string.log_step_failed, elapsed()), activeLog.id)
                        }else if (logDownloads){
                            logString.append("${it.message ?: it.stackTraceToString()}\n")
                            activeLog.content = logString.toString()
                            val logID = logRepo.insert(activeLog)
                            downloadItem.logID = logID
                        }

                        // Preserving tempFileDir with .part files so user can resume/retry without losing progress

                        Log.e(TAG, context.getString(R.string.failed_download), it)
                        Log.e(TAG, "Download failed. Command: $commandString\nError output: ${it.message}")
                        notificationUtil.cancelDownloadNotification(downloadItem.id.toInt())

                        downloadItem.status = DownloadRepository.Status.Error.toString()
                        runBlocking {
                            dao.update(downloadItem)
                        }

                        notificationUtil.createDownloadErrored(
                            downloadItem.id,
                            downloadItem.title.ifEmpty { downloadItem.url },
                            it.message,
                            downloadItem.logID,
                            resources
                        )

                        WorkerEventBus.post(WorkerProgress(100, it.message ?: it.toString(), downloadItem.id, downloadItem.logID))
                    }
                } finally {
                    runningYTDLInstances.remove(downloadItem.id)
                }
            }
        }

            if (eligibleDownloads.isNotEmpty()){
                eligibleDownloads.forEach {
                    it.status = DownloadRepository.Status.Active.toString()
                    priorityItemIDs.remove(it.id)
                }
                dao.updateMultiple(eligibleDownloads)
            }
        }

        return Result.success()
    }

    private fun sanitizeTrimmedMediaFile(file: File) {
        if (!RuntimeManager.isFfmpegAvailable || !file.exists() || file.length() == 0L) return
        val fixedFile = File(file.parentFile, "fixed_${file.name}")
        val args = listOf(
            "-y",
            "-i", file.absolutePath,
            "-c", "copy",
            "-map", "0",
            "-map_chapters", "-1",
            "-avoid_negative_ts", "make_zero",
            fixedFile.absolutePath
        )
        val success = RuntimeManager.executeFfmpeg(args, 30)
        if (success && fixedFile.exists() && fixedFile.length() > 0) {
            file.delete()
            fixedFile.renameTo(file)
        } else if (fixedFile.exists()) {
            fixedFile.delete()
        }
    }

    private fun embedSubtitlesIntoMedia(tempFileDir: File) {
        if (!RuntimeManager.isFfmpegAvailable) return
        val mediaExts = listOf("mp4", "mkv", "webm", "m4a", "mov")
        val mediaFile = tempFileDir.listFiles()?.firstOrNull { f ->
            f.isFile && mediaExts.contains(f.extension.lowercase()) && !f.name.endsWith(".part") && !f.name.startsWith("fixed_") && !f.name.startsWith("embedded_")
        } ?: return

        val subExts = listOf("vtt", "srt")
        val subFile = tempFileDir.listFiles()?.firstOrNull { f ->
            f.isFile && subExts.contains(f.extension.lowercase()) && !f.name.startsWith("fixed_") && !f.name.startsWith("embedded_")
        } ?: return

        val tempOutput = File(tempFileDir, "embedded_${mediaFile.name}")
        val mediaExt = mediaFile.extension.lowercase()
        val subCodec = when (mediaExt) {
            "mp4", "m4v", "mov" -> "mov_text"
            "webm" -> "webvtt"
            else -> "copy"
        }
        val langCode = subFile.name.substringBeforeLast('.').substringAfterLast('.').ifBlank { "und" }

        val args = listOf(
            "-y",
            "-i", mediaFile.absolutePath,
            "-i", subFile.absolutePath,
            "-c", "copy",
            "-c:s", subCodec,
            "-map", "0:v?",
            "-map", "0:a?",
            "-map", "1:0",
            "-metadata:s:s:0", "language=$langCode",
            tempOutput.absolutePath
        )

        val success = RuntimeManager.executeFfmpeg(args, 60)
        if (success && tempOutput.exists() && tempOutput.length() > 0) {
            mediaFile.delete()
            tempOutput.renameTo(mediaFile)
            subFile.delete()
        } else if (tempOutput.exists()) {
            tempOutput.delete()
        }
    }

    private fun filterSingleSubtitleFile(directory: File, singleSubLang: String) {
        val subExts = listOf("vtt", "srt", "ass", "sub", "lrc")
        val subFiles = directory.listFiles()?.filter { f -> f.isFile && subExts.contains(f.extension.lowercase()) } ?: emptyList()
        if (subFiles.size > 1) {
            val exactMatch = subFiles.firstOrNull { it.name.contains(".$singleSubLang.", ignoreCase = true) }
            val prefixMatch = subFiles.firstOrNull { it.name.contains(".$singleSubLang-", ignoreCase = true) || it.name.contains("_${singleSubLang}_", ignoreCase = true) }
            val chosenSub = exactMatch ?: prefixMatch ?: subFiles.first()
            subFiles.forEach { f ->
                if (f != chosenSub) {
                    f.delete()
                }
            }
        }
    }

    companion object {
        val runningYTDLInstances: MutableSet<Long> = Collections.synchronizedSet(mutableSetOf())
        const val TAG = "DownloadWorker"

        // the worker that runs the queue now, and what other workers handed over to it
        private val queueLock = Any()
        private var queueRunner: DownloadWorker? = null
        private val pendingPriority = LinkedHashSet<Long>()
        private var pendingContinue = false
        private val queueKick = MutableStateFlow(0L)

        private fun enqueueQueueRunner(context: Context, ids: List<Long>, continueAfter: Boolean) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val constraints = Constraints.Builder()
            if (!prefs.getBoolean("metered_networks", true)) constraints.setRequiredNetworkType(NetworkType.UNMETERED)
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .addTag("download")
                .setConstraints(constraints.build())
                .setInputData(
                    Data.Builder()
                        .putLongArray("priority_item_ids", ids.take(20).toLongArray())
                        .putBoolean("continue_after_priority_ids", continueAfter)
                        .build()
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                System.currentTimeMillis().toString(), ExistingWorkPolicy.REPLACE, request
            )
        }
    }

    class WorkerProgress(
        val progress: Int,
        val output: String,
        val downloadItemID: Long,
        val logItemID: Long?
    )

}

// "[Merger] Merging formats into ..." -> Merger
private val ppTag = Regex("^\\[(\\w+)]")

// this many "HTTP Error 403" with nothing arriving (for REFUSED_QUIET_MS, if anything came at all):
// YouTube won't serve these links
private const val REFUSED_LINKS_LIMIT = 8
private const val REFUSED_QUIET_MS = 15_000L

// where the app downloads files itself, inside a download's own working folder
private const val NATIVE_DIR = "mwyd-native"

// how long the worker waits for NewPipe to read a video's links
private const val NEWPIPE_LINKS_TIMEOUT_MS = 25_000L

private fun humanBytes(b: Long): String {
    val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB")
    var v = b.toDouble()
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return String.format(Locale.US, "%.2f%s", v, units[i])
}

/** The same shape as yt-dlp's own progress lines, so the card and the log read them alike. */
private fun nativeProgressLine(pct: Float, total: Long, done: Long, bytesPerSecond: Long): String {
    val eta = if (bytesPerSecond > 0) {
        val s = (total - done).coerceAtLeast(0) / bytesPerSecond
        if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
        else String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
    } else "Unknown"
    return String.format(Locale.US, "[download] %5.1f%% of %s at %s/s ETA %s", pct, humanBytes(total), humanBytes(bytesPerSecond), eta)
}

// "Sign in to confirm you're not a bot" (YouTube writes it with a curly apostrophe)
private val BOT_CHECK = Regex("confirm you.re not a bot", RegexOption.IGNORE_CASE)

// what YouTube often still serves when it asks the default clients to sign in
private const val BOT_CHECK_PLAYER_CLIENTS = "tv_simply,web_embedded,tv,mweb"

/** Empties a download's own working folder (what a stopped run left behind). */
private fun clearDir(dir: java.io.File) {
    runCatching { dir.listFiles()?.forEach { it.deleteRecursively() } }
}

private fun seconds1(ms: Long): String = String.format(Locale.US, "%.1fs", ms / 1000.0)

/** The first lines of a download's log; the same when it is added to the list and when it runs. */
fun downloadLogHeader(item: DownloadItem): String =
    "Title: ${item.title}\n" +
        "URL: ${item.url}\n" +
        "Type: ${item.type}\n" +
        "Format: ${item.format.format_id} ${item.format.format_note}\n\n"
