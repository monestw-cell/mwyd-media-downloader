package com.deniscerri.ytdl.ui.downloadcard

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.deniscerri.ytdl.R
import com.deniscerri.ytdl.database.models.DownloadItem
import com.deniscerri.ytdl.database.models.ResultItem
import com.deniscerri.ytdl.database.viewmodel.DownloadViewModel
import com.deniscerri.ytdl.database.viewmodel.ResultViewModel
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.deniscerri.ytdl.database.models.DownloadType

/**
 * MWYD Studio sheet for a whole playlist: what is in it, video or audio, one quality for
 * every video, and one button that adds them all to the queue.
 *
 * The host listens for [RESULT_KEY]; [ACTION_ADVANCED] means "open the per-video sheet".
 */
class PlaylistDownloadSheet : BottomSheetDialogFragment() {

    private lateinit var downloadViewModel: DownloadViewModel
    private lateinit var resultViewModel: ResultViewModel

    private var items: List<ResultItem> = emptyList()
    private var isAudio = false
    private var selectedHeight = BEST_HEIGHT
    private var selectedAudioContainer = "mp3"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        downloadViewModel = ViewModelProvider(requireActivity())[DownloadViewModel::class.java]
        resultViewModel = ViewModelProvider(requireActivity())[ResultViewModel::class.java]
        isAudio = arguments?.getBoolean(ARG_AUDIO, false) == true
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.playlist_download_sheet, container, false)
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val title = view.findViewById<TextView>(R.id.playlist_sheet_title)
        val count = view.findViewById<TextView>(R.id.playlist_sheet_count)
        val duration = view.findViewById<TextView>(R.id.playlist_sheet_duration)
        val size = view.findViewById<TextView>(R.id.playlist_sheet_size)
        val typeGroup = view.findViewById<MaterialButtonToggleGroup>(R.id.playlist_sheet_type_group)
        val chips = view.findViewById<ChipGroup>(R.id.playlist_sheet_quality_chips)
        val downloadBtn = view.findViewById<MaterialButton>(R.id.playlist_sheet_download)
        val advancedBtn = view.findViewById<MaterialButton>(R.id.playlist_sheet_advanced)

        downloadBtn.isEnabled = false
        count.text = "…"
        duration.text = "…"
        size.text = "…"

        typeGroup.check(if (isAudio) R.id.playlist_sheet_type_audio else R.id.playlist_sheet_type_video)

        fun refreshSummary() {
            val totalSec = items.sumOf { parseDurationSeconds(it.duration) }
            count.text = items.size.toString()
            duration.text = formatDuration(totalSec)
            size.text = if (totalSec > 0) "~" + formatBytes(estimateBytes(totalSec)) else getString(R.string.playlist_sheet_unknown)
            downloadBtn.text = getString(R.string.playlist_sheet_download_n, items.size)
            downloadBtn.isEnabled = items.isNotEmpty()
        }

        fun buildChips() {
            chips.removeAllViews()
            val options: List<Pair<String, Any>> = if (isAudio) {
                listOf("MP3" to "mp3", "M4A" to "m4a")
            } else {
                listOf(
                    getString(R.string.playlist_sheet_best) to BEST_HEIGHT,
                    "1080p" to 1080,
                    "720p" to 720,
                    "480p" to 480,
                    "360p" to 360
                )
            }
            options.forEach { (label, value) ->
                val chip = layoutInflater.inflate(R.layout.filter_chip, chips, false) as Chip
                chip.text = label
                chip.isCheckable = true
                chip.id = View.generateViewId()
                chip.isChecked = if (isAudio) value == selectedAudioContainer else value == selectedHeight
                chip.setOnClickListener {
                    if (isAudio) selectedAudioContainer = value as String else selectedHeight = value as Int
                    refreshSummary()
                }
                chips.addView(chip)
            }
        }

        typeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            isAudio = checkedId == R.id.playlist_sheet_type_audio
            buildChips()
            refreshSummary()
        }

        buildChips()

        lifecycleScope.launch {
            items = withContext(Dispatchers.IO) {
                resultViewModel.getAllIds().mapNotNull { resultViewModel.getByID(it) }
            }
            title.text = items.firstOrNull()?.playlistTitle?.takeIf { it.isNotBlank() && it != "MWYD_SEARCH" }
                ?: getString(R.string.playlist_sheet_tag)
            refreshSummary()
        }

        downloadBtn.setOnClickListener {
            if (items.isEmpty()) return@setOnClickListener
            downloadBtn.isEnabled = false
            val chosen = items.toList()
            val audio = isAudio
            val height = selectedHeight
            val audioContainer = selectedAudioContainer
            val appContext = requireContext().applicationContext
            lifecycleScope.launch {
                val queued = withContext(Dispatchers.IO) {
                    val downloads = chosen.mapIndexed { index, res ->
                        buildDownload(res, audio, height, audioContainer).apply { rowNumber = index + 1 }
                    }
                    downloadViewModel.queueDownloads(downloads)
                    downloads.size
                }
                Toast.makeText(appContext, appContext.getString(R.string.playlist_sheet_queued, queued), Toast.LENGTH_SHORT).show()
                dismissAllowingStateLoss()
            }
        }

        advancedBtn.setOnClickListener {
            setFragmentResult(RESULT_KEY, bundleOf(RESULT_ACTION to ACTION_ADVANCED))
            dismissAllowingStateLoss()
        }
    }

    private fun buildDownload(res: ResultItem, audio: Boolean, height: Int, audioContainer: String): DownloadItem {
        val type = if (audio) DownloadType.audio else DownloadType.video
        val item = downloadViewModel.createDownloadItemFromResult(result = res, givenType = type)
        item.type = type
        item.videoPreferences.embedThumbnail = true
        item.audioPreferences.embedThumb = true
        if (audio) {
            item.container = audioContainer
            // Best audio track; MP3 at its highest VBR quality, like the quick sheet.
            item.format = item.format.copy(format_id = "ba", container = audioContainer)
            if (audioContainer == "mp3" && item.audioPreferences.bitrate.isBlank()) {
                item.audioPreferences.bitrate = "0"
            }
        } else {
            val videoContainer = PreferenceManager.getDefaultSharedPreferences(requireContext())
                .getString("video_format", "mp4")?.ifBlank { "mp4" } ?: "mp4"
            item.container = videoContainer
            // Same "up to this height" pick the quick sheet uses, so each video gets the
            // closest quality it actually has.
            item.format = item.format.copy(
                format_id = "${height}p_mwydgeneric",
                container = videoContainer,
                _height = height.toString()
            )
        }
        return item
    }

    private fun estimateBytes(totalSec: Long): Long {
        val kbps = if (isAudio) {
            if (selectedAudioContainer == "mp3") 245L else 130L
        } else {
            when (selectedHeight) {
                BEST_HEIGHT -> 4000L + 128L // most playlists top out at 1080p
                1080 -> 4000L + 128L
                720 -> 2200L + 128L
                480 -> 1000L + 128L
                else -> 600L + 128L
            }
        }
        return kbps * 1000L / 8L * totalSec
    }

    private fun parseDurationSeconds(duration: String): Long {
        if (duration.isBlank()) return 0L
        val parts = duration.split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            1 -> parts[0]
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0L
        }
    }

    private fun formatDuration(totalSec: Long): String {
        if (totalSec <= 0) return getString(R.string.playlist_sheet_unknown)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, totalSec % 60)
        else String.format("%d:%02d", m, totalSec % 60)
    }

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        val gb = mb / 1024.0
        return if (gb >= 1) String.format("%.1f GB", gb) else String.format("%.0f MB", mb)
    }

    companion object {
        const val TAG = "playlistDownloadSheet"
        const val RESULT_KEY = "playlist_download_sheet"
        const val RESULT_ACTION = "action"
        const val ACTION_ADVANCED = "advanced"
        private const val ARG_AUDIO = "audio"
        private const val BEST_HEIGHT = 4320

        fun newInstance(audio: Boolean = false) = PlaylistDownloadSheet().apply {
            arguments = bundleOf(ARG_AUDIO to audio)
        }
    }
}
