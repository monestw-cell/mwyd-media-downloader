package com.deniscerri.ytdl.util.extractors.ytdlp

import android.content.Context
import android.net.Uri
import android.util.Log
import com.deniscerri.ytdl.database.enums.DownloadType
import com.deniscerri.ytdl.database.models.DownloadItem
import com.deniscerri.ytdl.database.models.Format
import com.deniscerri.ytdl.util.Extensions.getIDFromYoutubeURL
import com.deniscerri.ytdl.util.Extensions.isYoutubeURL
import com.deniscerri.ytdl.util.extractors.newpipe.NewPipeDownloaderImpl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Builds a yt-dlp info json from the formats the download sheet already got from NewPipe.
 *
 * Opening the sheet already resolved every YouTube stream (signature and n challenges included),
 * but yt-dlp knew nothing about that, so after tapping Download it redid the whole extraction:
 * start Python, load the page, fetch the player script, solve the challenges in a JS runtime.
 * On a phone that is the long "reading video info" wait.
 *
 * With this file yt-dlp is started with --load-info-json and goes straight to the transfer.
 * If one of these links is refused, yt-dlp itself retries with the page URL (normal extraction),
 * so the worst case is the old behaviour.
 */
object QuickInfoJson {
    private const val TAG = "QuickInfoJson"
    /** Stream links must stay valid for at least this long after we start. */
    private const val MIN_LINK_LIFETIME_S = 15 * 60L
    private const val MAX_FILE_AGE_MS = 1000L * 60 * 60

    /** Name ending of an info json whose files the app downloads itself. */
    const val NATIVE_SUFFIX = "_native.info.json"

    private val muxedItags = setOf("17", "18", "22", "36", "43", "59", "78")

    private fun dir(context: Context) = File(context.cacheDir, "quick_info").apply { mkdirs() }

    /**
     * True when the item can be downloaded straight from the NewPipe links.
     * Anything that needs extra data only yt-dlp's own extraction gives (subtitles, chapters,
     * cut sections, playlists) keeps the normal path.
     */
    fun canUse(item: DownloadItem): Boolean {
        if (!eligible(item)) return false
        val usable = item.allFormats.filter { isUsableUrl(it.url) }
        if (usable.isEmpty()) return false
        if (item.type == DownloadType.video && usable.none { it.vcodec.isNotBlank() && it.vcodec != "none" }) return false
        if (usable.none { isAudioOnly(it) } && usable.none { muxedItags.contains(baseItag(it)) }) return false
        return true
    }

    /** True when the item could use links read by NewPipe, if it had them (see [canUse]). */
    fun eligible(item: DownloadItem): Boolean {
        if (!item.url.isYoutubeURL() || item.url.getIDFromYoutubeURL() == null) return false
        if (!item.playlistURL.isNullOrBlank()) return false
        if (item.type != DownloadType.video && item.type != DownloadType.audio) return false
        if (item.downloadSections.isNotBlank()) return false
        if (item.type == DownloadType.video) {
            val vp = item.videoPreferences
            if (vp.writeSubs || vp.writeAutoSubs || vp.splitByChapters || vp.liveFromStart || vp.waitForVideoMinutes > 0) return false
        } else if (item.audioPreferences.splitByChapters) {
            return false
        }
        return true
    }

    /**
     * The files the app can download itself right away (see NativeTransfer), so the transfer doesn't
     * wait for yt-dlp: the video and the audio yt-dlp would pick from these links, or null when the
     * pick isn't simple enough to make the same way here.
     */
    fun planNative(item: DownloadItem, videoCodecPref: String, audioLanguagePref: String): List<Format>? {
        return runCatching {
            if (!canUse(item)) return null
            val usable = item.allFormats.filter { isUsableUrl(it.url) && sizeOf(it) > 0 }
            val audios = usable.filter { isAudioOnly(it) }
            val language = when (item.type) {
                DownloadType.audio -> item.audioPreferences.audioLanguage
                else -> item.videoPreferences.audioLanguage
            }.ifBlank { audioLanguagePref }

            fun bestAudio(): Format? {
                val byLanguage = if (language.isNotBlank()) audios.filter { it.lang?.startsWith(language) == true } else emptyList()
                return byLanguage.ifEmpty { audios }.maxWithOrNull(
                    compareBy<Format>({ trackRank(it) }, { if (it.acodec.contains("opus")) 1 else 0 }, { rateOf(it) })
                )
            }

            val wanted = item.format.format_id
            when (item.type) {
                DownloadType.audio -> {
                    val exact = audios.firstOrNull { it.format_id == wanted }
                    val pick = exact ?: bestAudio() ?: return null
                    listOf(sameTrackFor(item, pick, item.container)?.takeIf { s -> usable.contains(s) } ?: pick)
                }
                DownloadType.video -> {
                    val prefs = item.videoPreferences
                    if (prefs.audioFormatIDs.size > 1 || prefs.audioFormatIDs.any { it == "wa" }) return null
                    val exact = usable.firstOrNull { it.format_id == wanted }
                    val video: Format = if (exact != null && !isAudioOnly(exact)) {
                        exact
                    } else {
                        val h = genericHeight.find(wanted)?.groupValues?.get(1)?.toIntOrNull()
                            ?: item.format.height?.takeIf { it > 0 && wanted.contains("mwydgeneric") }
                            ?: return null
                        val tokens = videoCodecPref.lowercase().split("|").filter { it.isNotBlank() }
                        val videos = usable.filter { !isAudioOnly(it) && (it.height ?: 0) in 1..h && it.vcodec.isNotBlank() && it.vcodec != "none" }
                        val pool = videos.filter { !isMuxed(it) }.ifEmpty { videos }
                        pool.maxWithOrNull(compareBy<Format>(
                            { it.height ?: 0 },
                            { f -> if (tokens.any { t -> f.vcodec.lowercase().startsWith(t) || f.vcodec.lowercase().contains(t) }) 1 else 0 },
                            { it.fps?.filter { c -> c.isDigit() }?.toIntOrNull() ?: 0 },
                            { rateOf(it) }
                        )) ?: return null
                    }
                    if (isMuxed(video) || prefs.removeAudio) return listOf(video)
                    val chosenAudio = prefs.audioFormatIDs.firstOrNull()?.let { id -> audios.firstOrNull { it.format_id == id } }
                    listOf(video, chosenAudio ?: bestAudio() ?: return null)
                }
                else -> null
            }
        }.getOrNull()
    }

    /**
     * The same audio track in the container the user asked for, when the link list has it: an
     * m4a download made from the opus (webm) file has to be re-encoded, which on a phone takes
     * longer than the download, while the m4a file of the same track only needs copying.
     */
    fun sameTrackFor(item: DownloadItem, f: Format?, container: String): Format? {
        if (f == null) return null
        val wantsM4a = container.equals("m4a", true) || container.equals("aac", true)
        if (!wantsM4a || !isAudioOnly(f) || isAacLike(f)) return f
        val track = f.format_id.substringAfter("-", "")
        val sameTrack = item.allFormats.filter { c ->
            isAudioOnly(c) && isAacLike(c) && !c.url.isNullOrBlank() &&
                c.format_id.substringAfter("-", "") == track &&
                (c.lang.isNullOrBlank() || f.lang.isNullOrBlank() || c.lang == f.lang) &&
                trackRank(c) == trackRank(f)
        }
        return sameTrack.maxByOrNull { rateOf(it) } ?: f
    }

    private fun isAacLike(f: Format) = f.acodec.startsWith("mp4a", true) || f.acodec.contains("aac", true) ||
        f.container.equals("m4a", true) || f.url?.contains("mime=audio%2Fmp4") == true

    private val genericHeight = Regex("^(\\d{3,4})p_mwydgeneric$")

    /** Where the app downloads a format itself (see [planNative]). */
    fun nativeFile(dir: File, f: Format): File =
        File(dir, "${f.format_id.replace(Regex("[^A-Za-z0-9._-]"), "_")}.${extOf(f)}")

    fun sizeOf(f: Format): Long {
        val clen = f.url?.let { runCatching { Uri.parse(it).getQueryParameter("clen")?.toLongOrNull() }.getOrNull() }
        return clen ?: f.filesize
    }

    /** The original audio first, then a track with no label, then a dub, audio description last. */
    private fun trackRank(f: Format): Int {
        val note = f.format_note.lowercase()
        return when {
            note.contains("original") -> 3
            note.contains("descriptive") -> 0
            !f.lang.isNullOrBlank() && f.lang != "None" -> 1
            else -> 2
        }
    }

    private fun rateOf(f: Format) = f.tbr?.filter { it.isDigit() || it == '.' }?.toDoubleOrNull() ?: 0.0

    private fun isMuxed(f: Format) = muxedItags.contains(baseItag(f)) || f.vcodec.contains(",") ||
        (f.vcodec.isNotBlank() && f.vcodec != "none" && f.acodec.isNotBlank() && f.acodec != "none")

    private fun extOf(f: Format): String = toYtdlpFormat(f)?.optString("ext")?.ifBlank { null } ?: "mp4"

    /** Writes the info json and returns it, or null when it can't be used for this item. */
    fun write(context: Context, item: DownloadItem, native: Map<Format, File>? = null): File? {
        return runCatching {
            if (!canUse(item)) return null
            val id = item.url.getIDFromYoutubeURL() ?: return null
            val formats = JSONArray()
            if (native != null) {
                // only the files the app downloads itself: yt-dlp picks these and takes them when ready
                native.forEach { (f, file) ->
                    toYtdlpFormat(f)?.let { j ->
                        j.put("protocol", "mwyd_local")
                        j.put("mwyd_local", file.absolutePath)
                        j.put("filesize", sizeOf(f))
                        j.remove("filesize_approx")
                        j.remove("downloader_options")
                        formats.put(j)
                    }
                }
            } else item.allFormats.filter { isUsableUrl(it.url) }.forEach { f ->
                toYtdlpFormat(f)?.let { formats.put(it) }
            }
            if (formats.length() == 0) return null

            val watchUrl = "https://www.youtube.com/watch?v=$id"
            val json = JSONObject().apply {
                put("id", id)
                put("display_id", id)
                put("title", item.title.ifBlank { id })
                put("fulltitle", item.title.ifBlank { id })
                if (item.author.isNotBlank()) {
                    put("uploader", item.author)
                    put("channel", item.author)
                }
                parseDuration(item.duration)?.let { put("duration", it) }
                if (item.thumb.isNotBlank()) {
                    put("thumbnail", item.thumb)
                    put("thumbnails", JSONArray().put(JSONObject().put("url", item.thumb).put("id", "0")))
                }
                put("webpage_url", watchUrl)
                put("original_url", item.url)
                put("webpage_url_basename", "watch")
                put("webpage_url_domain", "youtube.com")
                put("extractor", "youtube")
                put("extractor_key", "Youtube")
                put("_type", "video")
                put("epoch", System.currentTimeMillis() / 1000)
                put("formats", formats)
            }

            val suffix = if (native != null) NATIVE_SUFFIX else ".info.json"
            val file = File(dir(context), "${id}_${System.currentTimeMillis()}$suffix")
            file.writeText(json.toString())
            cleanup(context, keep = file)
            file
        }.onFailure { Log.w(TAG, "Could not build quick info json", it) }.getOrNull()
    }

    fun delete(file: File?) {
        runCatching { file?.delete() }
    }

    private fun cleanup(context: Context, keep: File) {
        dir(context).listFiles()?.forEach {
            if (it != keep && System.currentTimeMillis() - it.lastModified() > MAX_FILE_AGE_MS) it.delete()
        }
    }

    private fun baseItag(f: Format) = f.format_id.split("-")[0]

    private fun isAudioOnly(f: Format): Boolean =
        (f.vcodec.isBlank() || f.vcodec == "none") && f.acodec.isNotBlank() && f.acodec != "none"

    private fun isUsableUrl(url: String?): Boolean {
        if (url.isNullOrBlank() || !url.startsWith("https://")) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        if (uri.host?.endsWith("googlevideo.com") != true) return false
        // manifests and SABR links can't be fetched as plain files
        if (url.contains("/manifest/") || uri.getQueryParameter("sabr") == "1") return false
        val expire = uri.getQueryParameter("expire")?.toLongOrNull() ?: return false
        return expire - System.currentTimeMillis() / 1000 > MIN_LINK_LIFETIME_S
    }

    private fun toYtdlpFormat(f: Format): JSONObject? {
        val url = f.url ?: return null
        val uri = Uri.parse(url)
        val mime = uri.getQueryParameter("mime")?.lowercase() ?: ""
        val itag = baseItag(f)

        val isMuxed = muxedItags.contains(itag) || f.vcodec.contains(",")
        val audioOnly = !isMuxed && (mime.startsWith("audio/") || isAudioOnly(f))

        var vcodec = f.vcodec.takeIf { it.isNotBlank() && it != "none" }
        var acodec = f.acodec.takeIf { it.isNotBlank() && it != "none" }
        if (isMuxed && vcodec?.contains(",") == true) {
            val parts = vcodec.split(",").map { it.trim() }
            vcodec = parts.getOrNull(0)
            acodec = parts.getOrNull(1) ?: acodec
        }

        val ext = when {
            mime.endsWith("/webm") -> "webm"
            mime == "audio/mp4" -> "m4a"
            mime == "video/mp4" -> "mp4"
            mime.endsWith("/3gpp") -> "3gp"
            audioOnly && f.container.contains("webm", true) -> "webm"
            audioOnly -> "m4a"
            f.container.contains("webm", true) -> "webm"
            else -> "mp4"
        }

        val tbr = f.tbr?.filter { it.isDigit() || it == '.' }?.toDoubleOrNull()?.takeIf { it > 0 }
        val clen = uri.getQueryParameter("clen")?.toLongOrNull()

        return JSONObject().apply {
            put("format_id", f.format_id)
            put("url", url)
            put("protocol", "https")
            put("ext", ext)
            if (audioOnly) {
                put("vcodec", "none")
                put("acodec", acodec ?: if (ext == "webm") "opus" else "mp4a.40.2")
                tbr?.let { put("abr", it); put("tbr", it) }
                f.asr?.toIntOrNull()?.let { put("asr", it) }
                put("audio_ext", ext)
                put("video_ext", "none")
                put("resolution", "audio only")
            } else {
                put("vcodec", vcodec ?: if (ext == "webm") "vp9" else "avc1")
                put("acodec", if (isMuxed) (acodec ?: "mp4a.40.2") else "none")
                f.width?.takeIf { it > 0 }?.let { put("width", it) }
                f.height?.takeIf { it > 0 }?.let { put("height", it) }
                f.fps?.filter { it.isDigit() }?.toIntOrNull()?.takeIf { it > 0 }?.let { put("fps", it) }
                tbr?.let { put("tbr", it); if (!isMuxed) put("vbr", it) }
                put("video_ext", ext)
                put("audio_ext", if (isMuxed) ext else "none")
            }
            if (clen != null && clen > 0) put("filesize", clen)
            else if (f.filesize > 0) put("filesize_approx", f.filesize)
            f.lang?.takeIf { it.isNotBlank() && it != "None" }?.let { put("language", it) }
            // Same ranking yt-dlp gives YouTube's own tracks: the original audio first, dubs
            // after it, audio description last. Without it, the last listed track (a dub) wins.
            if (audioOnly || isMuxed) {
                val note = f.format_note
                when {
                    note.contains("original", true) -> put("language_preference", 10)
                    note.contains("descriptive", true) -> put("language_preference", -10)
                    !f.lang.isNullOrBlank() -> put("language_preference", -1)
                }
            }
            if (f.format_note.isNotBlank()) put("format_note", f.format_note)
            put("http_headers", JSONObject().apply {
                put("User-Agent", userAgentFor(uri.getQueryParameter("c")))
                put("Accept", "*/*")
                put("Accept-Language", "en-us,en;q=0.5")
                put("Sec-Fetch-Mode", "navigate")
            })
            // googlevideo slows down long single requests; fetch in 10 MB pieces like yt-dlp does
            put("downloader_options", JSONObject().put("http_chunk_size", 10485760))
        }
    }

    /** The headers yt-dlp would send for this link (see [toYtdlpFormat]). */
    fun headersFor(f: Format): Map<String, String> {
        val client = f.url?.let { runCatching { Uri.parse(it).getQueryParameter("c") }.getOrNull() }
        return linkedMapOf(
            "User-Agent" to userAgentFor(client),
            "Accept" to "*/*",
            "Accept-Language" to "en-us,en;q=0.5",
        )
    }

    /** The client that requested the stream is written in the link; reuse a matching user agent. */
    private fun userAgentFor(client: String?): String {
        val c = client?.uppercase() ?: ""
        return when {
            c == "ANDROID_VR" -> "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
            c.startsWith("ANDROID") -> "com.google.android.youtube/19.28.35 (Linux; U; Android 15; GB) gzip"
            c.startsWith("IOS") -> "com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)"
            else -> NewPipeDownloaderImpl.DEFAULT_USER_AGENT
        }
    }

    private fun parseDuration(text: String): Int? {
        val parts = text.trim().split(":").map { it.toIntOrNull() ?: return null }
        if (parts.isEmpty()) return null
        return parts.fold(0) { acc, p -> acc * 60 + p }.takeIf { it > 0 }
    }
}
