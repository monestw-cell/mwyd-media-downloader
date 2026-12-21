package com.deniscerri.ytdl.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.preference.PreferenceManager
import com.deniscerri.ytdl.BuildConfig
import com.deniscerri.ytdl.R
import com.deniscerri.ytdl.core.RuntimeManager
import com.deniscerri.ytdl.core.models.YTDLRequest
import com.deniscerri.ytdl.core.packages.PackageBase.Companion.sharedClient
import com.deniscerri.ytdl.database.models.GithubRelease
import com.deniscerri.ytdl.database.models.GithubReleaseAsset
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.cancellation.CancellationException


class UpdateUtil(var context: Context) {
    private val tag = "UpdateUtil"
    private val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    private val channelMap = mapOf(
        Pair<String, RuntimeManager.UpdateChannel>("stable", RuntimeManager.UpdateChannel.STABLE),
        Pair<String, RuntimeManager.UpdateChannel>("nightly", RuntimeManager.UpdateChannel.NIGHTLY),
        Pair<String, RuntimeManager.UpdateChannel>("master", RuntimeManager.UpdateChannel.MASTER)
    )

    /** "v1.8.9.10" -> [1, 8, 9, 10]; "-beta" and anything after a dash is left out. */
    private fun versionParts(v: String): List<Int> =
        v.trim().removePrefix("v").substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }

    /** Below 0 when [a] is older than [b], 0 when they're the same version, above 0 when newer. */
    fun compareVersions(a: String, b: String): Int {
        val x = versionParts(a)
        val y = versionParts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    /**
     * The newest MWYD release on GitHub when it is newer than this app, else a failure that says
     * why (no connection, or already the latest). A version the user chose to ignore counts as
     * the latest, unless [ignoreSkipped] (the user asked to check).
     */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun tryGetNewVersion(ignoreSkipped: Boolean = false) : Result<GithubRelease> {
        try {
            val skippedVersions = sharedPreferences.getString("skip_updates", "")?.split(",")?.distinct()?.toMutableList() ?: mutableListOf()
            val res = getGithubReleases()

            if (res.isEmpty()){
                return Result.failure(Error(context.getString(R.string.network_error)))
            }

            val currentVersion = BuildConfig.VERSION_NAME
            val useBeta = sharedPreferences.getBoolean("update_beta", false)
            val candidates = if (useBeta) res else res.filter { !it.tag_name.contains("beta", true) }
            val newest = candidates.maxWithOrNull { a, b -> compareVersions(a.tag_name, b.tag_name) }
                ?: return Result.failure(Error(context.getString(R.string.you_are_in_latest_version)))
            if (assetFor(newest) == null) return Result.failure(Error(context.getString(R.string.you_are_in_latest_version)))

            val cmp = compareVersions(newest.tag_name, currentVersion)
            // a beta user who turned betas off may go back to the same stable version
            val isNewer = cmp > 0 || (cmp == 0 && currentVersion.contains("beta", true) && !newest.tag_name.contains("beta", true))
            if (!isNewer || (!ignoreSkipped && skippedVersions.contains(newest.tag_name))) {
                return Result.failure(Error(context.getString(R.string.you_are_in_latest_version)))
            }
            return Result.success(newest)
        }catch (e: Exception){
            e.printStackTrace()
            return Result.failure(e)
        }
    }

    /** MWYD's releases on GitHub, newest first (empty when they can't be read). */
    fun getGithubReleases(): List<GithubRelease> {
        return runCatching {
            val request = Request.Builder()
                .url("https://api.github.com/repos/$RELEASES_REPO/releases?per_page=20")
                .header("Accept", "application/vnd.github+json")
                .build()
            sharedClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList<GithubRelease>()
                val type = object : TypeToken<List<GithubRelease>>() {}.type
                Gson().fromJson<List<GithubRelease>>(resp.body.string(), type) ?: emptyList()
            }
        }.onFailure { Log.w(tag, "Could not read the releases", it) }.getOrDefault(emptyList())
    }

    /**
     * The APK of [release] for this phone: the same kind this app was installed as (modern
     * arm64-v8a or old armeabi-v7a), so an older phone keeps getting the build that runs on it.
     */
    fun assetFor(release: GithubRelease): GithubReleaseAsset? {
        val apks = release.assets.filter { it.name.endsWith(".apk", true) }
        val installed = when (context.applicationInfo.nativeLibraryDir?.substringAfterLast("/")) {
            "arm64" -> "arm64-v8a"
            "arm" -> "armeabi-v7a"
            "x86_64" -> "x86_64"
            "x86" -> "x86"
            else -> null
        }
        val wanted = listOfNotNull(installed) + Build.SUPPORTED_ABIS.toList()
        for (abi in wanted) apks.firstOrNull { it.name.contains(abi) }?.let { return it }
        return apks.singleOrNull()
    }

    /**
     * Whether [apk] is signed with the same key as the installed app. Android only installs an
     * update over the app when it is; null when it can't be told.
     */
    @Suppress("DEPRECATION")
    fun signedLikeThisApp(apk: File): Boolean? = runCatching {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return@runCatching null
        archive.applicationInfo?.let { it.sourceDir = apk.absolutePath; it.publicSourceDir = apk.absolutePath }
        val installed = pm.getPackageInfo(context.packageName, flags)
        fun keys(p: PackageInfo): Set<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                p.signingInfo?.let { si ->
                    (if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory)
                }?.map { it.toCharsString() }?.toSet() ?: emptySet()
            } else {
                p.signatures?.map { it.toCharsString() }?.toSet() ?: emptySet()
            }
        val a = keys(archive)
        val b = keys(installed)
        if (a.isEmpty() || b.isEmpty()) null else a.any { it in b }
    }.getOrNull()

    data class YTDLPUpdateResponse (
        val status: YTDLPUpdateStatus,
        val message: String = ""
    )

    enum class YTDLPUpdateStatus {
        DONE, ALREADY_UP_TO_DATE, PROCESSING, ERROR
    }

    suspend fun updateYTDL(c: String? = null) : YTDLPUpdateResponse =
        withContext(Dispatchers.IO){
            val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
            if (updatingYTDL) {
                YTDLPUpdateResponse(YTDLPUpdateStatus.PROCESSING)
            }

            updatingYTDL = true

            val channel = if (c.isNullOrBlank()) sharedPreferences.getString("ytdlp_source", "nightly") else c

            when(channel) {
                "stable", "nightly", "master" -> {
                    val res = RuntimeManager.getInstance().updateYTDL(context, channelMap[channel]!!)
                    if (res != RuntimeManager.UpdateStatus.DONE) {
                        YTDLPUpdateResponse(YTDLPUpdateStatus.ALREADY_UP_TO_DATE)
                    }else {
                        val version = RuntimeManager.getInstance().version(context)
                        YTDLPUpdateResponse(YTDLPUpdateStatus.DONE, "Updated yt-dlp to ${channel}@${version}")
                    }
                }
                else -> {
                    val request = YTDLRequest(emptyList())
                    request.addOption("--update-to", "$channel")

                    val res = RuntimeManager.getInstance().execute(request)
                    val out = res.out.lines().last { it.isNotBlank() }

                    if (out.contains("ERROR")) YTDLPUpdateResponse(YTDLPUpdateStatus.ERROR, out)
                    if (out.contains("yt-dlp is up to date")) YTDLPUpdateResponse(YTDLPUpdateStatus.ALREADY_UP_TO_DATE, out)
                    else YTDLPUpdateResponse(YTDLPUpdateStatus.DONE, out)
                }
            }


    }

    @SuppressLint("Range", "UnspecifiedRegisterReceiverFlag")
    suspend fun downloadReleaseApk(release: GithubRelease, onProgress: (Long) -> Unit) : Result<File> {
        return withContext(Dispatchers.IO) {
            try {
                val releaseVersion = assetFor(release)
                    ?: return@withContext Result.failure(Throwable(context.getString(R.string.update_no_apk_for_phone)))
                File(FileUtil.getDefaultApksPath()).mkdirs()
                val tempApk = File(FileUtil.getDefaultApksPath(), "${releaseVersion.browser_download_url.split("/").last()}")

                //download
                val request = Request.Builder()
                    .url(releaseVersion.browser_download_url)
                    .build()

                val response = sharedClient.newCall(request).execute()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Throwable(response.body.string()))
                }

                val body = response.body
                val totalBytes = body.contentLength().takeIf { it > 0 } ?: releaseVersion.size.coerceAtLeast(1)
                var bytesDownloaded = 0L

                body.byteStream().use { inputStream ->
                    tempApk.outputStream().use { outputStream ->
                        val buffer = ByteArray(8192) // 8KB buffer
                        var bytesRead: Int

                        while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                            if (!isActive) throw CancellationException("Download cancelled by user")

                            outputStream.write(buffer, 0, bytesRead)
                            bytesDownloaded += bytesRead

                            // Calculate percentage
                            val progress = ((bytesDownloaded * 100) / totalBytes)
                            onProgress(progress)
                        }
                    }
                }

                Result.success(tempApk)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    companion object {
        /** Where MWYD's releases (and their APKs) are published. */
        const val RELEASES_REPO = "monestw-cell/mwyd-media-downloader"
        var updatingYTDL = false
        var updatingApp = false
    }
}