package com.deniscerri.ytdl.util

import com.deniscerri.ytdl.work.DownloadWorker
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap

object WorkerEventBus {
    private val _events = MutableSharedFlow<DownloadWorker.WorkerProgress>(extraBufferCapacity = 1)
    val events = _events.asSharedFlow()

    // the latest state of each running download, so a card drawn again shows it right away
    private val latest = ConcurrentHashMap<Long, DownloadWorker.WorkerProgress>()

    fun post(event: DownloadWorker.WorkerProgress) {
        latest[event.downloadItemID] = event
        _events.tryEmit(event)
    }

    fun last(downloadItemID: Long): DownloadWorker.WorkerProgress? = latest[downloadItemID]

    fun clear(downloadItemID: Long) {
        latest.remove(downloadItemID)
    }
}
