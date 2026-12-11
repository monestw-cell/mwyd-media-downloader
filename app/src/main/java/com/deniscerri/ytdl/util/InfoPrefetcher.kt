package com.deniscerri.ytdl.util

import android.content.Context
import android.util.Log
import com.deniscerri.ytdl.App
import com.deniscerri.ytdl.core.RuntimeManager
import com.deniscerri.ytdl.database.DBManager
import com.deniscerri.ytdl.util.Extensions.getIDFromYoutubeURL
import com.deniscerri.ytdl.util.Extensions.isYoutubeURL
import com.deniscerri.ytdl.util.extractors.ytdlp.YTDLPUtil
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Starts yt-dlp's info extraction as soon as a link is known (link shared, download sheet opened),
 * while the user is still picking a quality. When Download is tapped the worker waits for this
 * same run instead of starting a second extraction, then loads the cached info json and starts
 * transferring at once.
 */
object InfoPrefetcher {
    private const val TAG = "InfoPrefetcher"
    private val running = ConcurrentHashMap<String, Deferred<Boolean>>()

    private fun keyFor(url: String): String {
        val id = if (url.isYoutubeURL()) url.getIDFromYoutubeURL() ?: url else url
        return id.trim()
    }

    private fun util(context: Context): YTDLPUtil {
        val app = context.applicationContext
        return YTDLPUtil(app, DBManager.getInstance(app).commandTemplateDao)
    }

    /** Fire and forget. Safe to call many times for the same link. */
    @Synchronized
    fun prefetch(context: Context, url: String) {
        if (url.isBlank()) return
        val key = keyFor(url)
        if (running[key]?.isActive == true) return

        val appContext = context.applicationContext
        val deferred = App.applicationScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val ytdlp = util(appContext)
                if (!ytdlp.canPrefetchInfoJson(url)) return@async false
                if (ytdlp.hasFreshInfoJson(url)) return@async true
                RuntimeManager.getInstance().init(appContext)
                val ok = ytdlp.prefetchInfoJson(url, processId = "prefetch_${ytdlp.hash(key)}_${System.nanoTime()}")
                Log.d(TAG, "Prefetched info for $url: $ok")
                ok
            } catch (e: Throwable) {
                Log.w(TAG, "Prefetch failed for $url", e)
                false
            }
        }
        running[key] = deferred
        deferred.invokeOnCompletion { running.remove(key, deferred) }
        deferred.start()
    }

    fun isRunning(url: String): Boolean = running[keyFor(url)]?.isActive == true

    /**
     * If a prefetch for [url] is in flight, wait for it (bounded by [timeoutMs]).
     * Returns immediately when nothing is running.
     */
    suspend fun awaitIfRunning(url: String, timeoutMs: Long = 120_000L) {
        val job = running[keyFor(url)] ?: return
        withTimeoutOrNull(timeoutMs) { runCatching { job.await() } }
    }
}
