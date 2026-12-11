package pk.nisar.solarmaster.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ReleaseInfo(val build: Int, val name: String, val notes: String, val url: String, val sha256: String?, val size: Long)

sealed class UpdateState {
    object Idle : UpdateState()
    object Checking : UpdateState()
    object UpToDate : UpdateState()
    data class Available(val rel: ReleaseInfo) : UpdateState()
    data class Downloading(val rel: ReleaseInfo, val progress: Float) : UpdateState()
    data class Ready(val rel: ReleaseInfo, val file: File) : UpdateState()
    data class Failed(val message: String) : UpdateState()
}

/**
 * In-app update from the GitHub releases of this project. These calls go to GitHub, not to the
 * solar provider, so they never count against the provider's request limit.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/nisar87/Inverter_Management/releases/latest"
    val state = MutableStateFlow<UpdateState>(UpdateState.Idle)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    fun installedBuild(ctx: Context): Int = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
    } catch (e: Exception) { 0 }

    /** Adds the owner's read-only token when one is saved. It is only ever sent to GitHub. */
    private fun auth(b: Request.Builder): Request.Builder = b.apply { if (Store.ghToken.isNotEmpty()) header("Authorization", "Bearer ${Store.ghToken}") }

    private fun dir(ctx: Context) = File(ctx.cacheDir, "update").apply { mkdirs() }

    /** Removes a downloaded installer that is no longer needed (called at start-up). */
    fun cleanup(ctx: Context) {
        try { dir(ctx).listFiles()?.forEach { it.delete() } } catch (e: Exception) { }
    }

    suspend fun check(ctx: Context, manual: Boolean = true) = withContext(Dispatchers.IO) {
        if (state.value is UpdateState.Downloading) return@withContext
        if (manual) state.value = UpdateState.Checking
        try {
            val req = auth(Request.Builder().url(LATEST).header("Accept", "application/vnd.github+json")).build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw Exception("GitHub answered ${r.code}")
                val o = JSONObject(r.body?.string() ?: "{}")
                val build = UpdateLogic.parseBuild(o.optString("tag_name")) ?: throw Exception("Unknown release version")
                val assets = o.optJSONArray("assets")
                var url = ""; var size = 0L
                if (assets != null) for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    // With a token (private repository) the file is fetched through the API address; otherwise the public one.
                    if (a.optString("name").endsWith(".apk")) { url = if (Store.ghToken.isNotEmpty()) a.optString("url") else a.optString("browser_download_url"); size = a.optLong("size"); break }
                }
                Store.quiet("update_checked", System.currentTimeMillis())
                if (UpdateLogic.isNewer(build, installedBuild(ctx)) && url.isNotEmpty()) {
                    val notes = o.optString("body")
                    val rel = ReleaseInfo(build, o.optString("name", "Solar Master"), notes, url, UpdateLogic.parseSha(notes), size)
                    state.value = UpdateState.Available(rel)
                    Store.quiet("update_available", build.toString())
                } else {
                    state.value = UpdateState.UpToDate
                    Store.quiet("update_available", "")
                }
            }
        } catch (e: Exception) {
            pk.nisar.solarmaster.core.Diag.warn(pk.nisar.solarmaster.core.DiagCat.UPDATE, "check.failed", error = e)
            if (manual) state.value = UpdateState.Failed(e.message ?: "Could not check for updates")
        }
    }

    /** Checks once a day without bothering the user when nothing is new. */
    suspend fun autoCheck(ctx: Context) {
        // M04 recovery: while the installed build is crash-looping, look for the corrected release every hour instead of daily.
        val every = if (DiagnosticsRepository.crashLooping(installedBuild(ctx))) 3600_000L else 24 * 3600_000L
        if (System.currentTimeMillis() - Store.l("update_checked", 0) > every) check(ctx, manual = false)
    }

    suspend fun download(ctx: Context, rel: ReleaseInfo) = withContext(Dispatchers.IO) {
        state.value = UpdateState.Downloading(rel, 0f)
        try {
            cleanup(ctx)
            if (rel.sha256 == null) throw Exception("This release has no checksum, so it is not installed.")
            val out = File(dir(ctx), "SolarMaster-1.0.${rel.build}.apk")
            val md = MessageDigest.getInstance("SHA-256")
            client.newCall(auth(Request.Builder().url(rel.url).header("Accept", "application/octet-stream")).build()).execute().use { r ->
                if (!r.isSuccessful) throw Exception("Download failed (${r.code})")
                val body = r.body ?: throw Exception("Empty download")
                val total = if (body.contentLength() > 0) body.contentLength() else rel.size
                var done = 0L
                body.byteStream().use { input ->
                    out.outputStream().use { os ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            os.write(buf, 0, n); md.update(buf, 0, n); done += n
                            if (total > 0) state.value = UpdateState.Downloading(rel, (done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            val sha = md.digest().joinToString("") { "%02x".format(it) }
            if (rel.sha256 != null && rel.sha256 != sha) {
                out.delete()
                throw Exception("The downloaded file does not match its checksum. It was deleted.")
            }
            // IMP-10: the checksum only shows the download is intact. Authenticity: the file must be this app, a newer build, and
            // signed by exactly the certificate the installed app is signed with; anything else is deleted before it is offered.
            signerProblem(ctx, out, rel.build)?.let { out.delete(); throw Exception(it) }
            state.value = UpdateState.Ready(rel, out)
        } catch (e: Exception) {
            pk.nisar.solarmaster.core.Diag.warn(pk.nisar.solarmaster.core.DiagCat.UPDATE, "download.failed", error = e)
            state.value = UpdateState.Failed(e.message ?: "Download failed")
        }
    }

    @Suppress("DEPRECATION")
    private fun signers(info: android.content.pm.PackageInfo?): Set<String> {
        val raw = if (android.os.Build.VERSION.SDK_INT >= 28) info?.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
            else info?.signatures
        return raw.orEmpty().map { java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }.toSet()
    }

    /** Null when [file] is this app, a newer build, signed by the installed app's certificate; otherwise why not. */
    @Suppress("DEPRECATION")
    fun signerProblem(ctx: Context, file: File, expectedBuild: Int): String? {
        val pm = ctx.packageManager
        val flags = if (android.os.Build.VERSION.SDK_INT >= 28) android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES else android.content.pm.PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(file.path, flags) ?: return "The downloaded file is not an app package. It was deleted."
        if (archive.packageName != ctx.packageName) return "The downloaded file is a different app. It was deleted."
        val code = if (android.os.Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        if (code != expectedBuild.toLong() || code <= installedBuild(ctx)) return "The downloaded file is not the expected newer build. It was deleted."
        val mine = signers(pm.getPackageInfo(ctx.packageName, flags))
        val theirs = signers(archive)
        if (mine.isEmpty() || theirs.isEmpty() || !theirs.all { it in mine }) return "The downloaded file is not signed by this app's publisher. It was deleted."   // every signer of the new file must be one this app already trusts
        return null
    }

    fun canInstall(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    /** Opens Android's page where the user allows installs from this app (one-time approval). */
    fun openInstallPermission(ctx: Context) {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Hands the APK to Android's installer. The user taps Install. */
    fun install(ctx: Context, file: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        ctx.startActivity(Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
