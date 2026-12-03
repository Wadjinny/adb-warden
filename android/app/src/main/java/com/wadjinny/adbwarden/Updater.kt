package com.wadjinny.adbwarden

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** A published release: the phone app and the computer's MCP server share one version per release. */
data class Release(val version: String, val apkUrl: String?, val pageUrl: String, val checkedAt: Long) {
    fun toJson(): JSONObject = JSONObject().put("version", version).put("apkUrl", apkUrl).put("pageUrl", pageUrl).put("checkedAt", checkedAt)

    companion object {
        fun fromJson(o: JSONObject?): Release? = o?.optString("version")?.takeIf { it.isNotBlank() }?.let {
            Release(it, o.optString("apkUrl").takeIf { u -> u.isNotBlank() && u != "null" }, o.optString("pageUrl"), o.optLong("checkedAt"))
        }

        /** Parses the GitHub "latest release" API answer. */
        fun fromGitHub(body: JSONObject, now: Long): Release? {
            val tag = body.optString("tag_name")
            val version = tag.removePrefix("v")
            if (Versions.parse(version) == null) return null
            val assets = body.optJSONArray("assets")
            val apks = (0 until (assets?.length() ?: 0)).mapNotNull { assets!!.optJSONObject(it) }
                .filter { it.optString("name").endsWith(".apk") }
            val apk = apks.firstOrNull { it.optString("name") == "adb-warden-$version.apk" }
                ?: apks.firstOrNull { it.optString("name") == "adb-warden.apk" } ?: apks.firstOrNull()
            val page = body.optString("html_url").ifBlank { "https://github.com/${Updater.REPO}/releases/tag/$tag" }
            return Release(version, apk?.optString("browser_download_url")?.takeIf { it.isNotBlank() }, page, now)
        }
    }
}

object Versions {
    data class V(val nums: List<Int>, val pre: String)

    fun parse(v: String): V? {
        val m = Regex("""^v?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?(?:\+.*)?$""").find(v.trim()) ?: return null
        val g = m.groupValues
        return V(listOf(g[1].toInt(), g[2].ifEmpty { "0" }.toInt(), g[3].ifEmpty { "0" }.toInt()), g[4])
    }

    /** Negative when a is older than b. A pre-release (1.2.0-dev.3) is older than its release (1.2.0). */
    fun compare(a: String, b: String): Int {
        val pa = parse(a) ?: return 0
        val pb = parse(b) ?: return 0
        for (i in 0..2) if (pa.nums[i] != pb.nums[i]) return pa.nums[i] - pb.nums[i]
        if (pa.pre == pb.pre) return 0
        if (pa.pre.isEmpty()) return 1
        if (pb.pre.isEmpty()) return -1
        val xa = pa.pre.split("."); val xb = pb.pre.split(".")
        for (i in 0 until maxOf(xa.size, xb.size)) {
            val sa = xa.getOrNull(i) ?: return -1
            val sb = xb.getOrNull(i) ?: return 1
            val na = sa.toIntOrNull(); val nb = sb.toIntOrNull()
            if (na != null && nb != null) { if (na != nb) return na - nb; continue }
            if (sa != sb) return sa.compareTo(sb)
        }
        return 0
    }

    /** CI dev builds (0.0.0-dev.N) did not come from a release and are never told to update. */
    fun isDev(v: String): Boolean = parse(v)?.nums?.all { it == 0 } ?: true

    fun isOutdated(current: String?, latest: Release?): Boolean =
        current != null && latest != null && !isDev(current) && compare(current, latest.version) < 0

    /** "adb-warden-proxy/0.2.0" (the auth message's client field) → "0.2.0". */
    fun fromClientId(client: String?): String? =
        client?.substringAfter("adb-warden-proxy/", "")?.takeIf { parse(it) != null }
}

sealed class InstallState {
    data object Idle : InstallState()
    data class Downloading(val version: String, val fraction: Float?) : InstallState()
    data object Installing : InstallState()
    /** Android needs the user to confirm; [confirm] is the system's install prompt. */
    data class NeedsConfirm(val confirm: Intent) : InstallState()
    data object NeedsPermission : InstallState()
    data class Failed(val message: String) : InstallState()
}

/**
 * Checks GitHub for a newer release and installs its APK over this app with PackageInstaller.
 * Android only accepts an update signed with the same key as the installed app, so a tampered or
 * differently signed APK is refused by the system.
 */
class Updater(private val ctx: Context, private val core: Core) {
    val currentVersion: String = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
    }.getOrNull() ?: "0.0.0"

    private val _latest = MutableStateFlow(core.prefs.latestRelease)
    /** Last known latest release (may be the version already installed). */
    val latest: StateFlow<Release?> = _latest.asStateFlow()
    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()
    private val _checkError = MutableStateFlow<String?>(null)
    val checkError: StateFlow<String?> = _checkError.asStateFlow()
    private val _install = MutableStateFlow<InstallState>(InstallState.Idle)
    val install: StateFlow<InstallState> = _install.asStateFlow()
    private var loop: Job? = null
    private var downloadJob: Job? = null

    /** The release to offer, or null when this app is current. */
    fun available(l: Release? = _latest.value): Release? = l?.takeIf { Versions.isOutdated(currentVersion, it) }

    /** Is a computer's MCP server older than the latest release? */
    fun proxyOutdated(proxyVersion: String?): Boolean = Versions.isOutdated(proxyVersion, _latest.value)

    /** Checks now and then every few hours while the process lives. */
    fun startPeriodicChecks() {
        if (loop != null) return
        loop = core.scope.launch {
            while (true) {
                if (System.currentTimeMillis() - (_latest.value?.checkedAt ?: 0) > CHECK_EVERY_MS) check()
                delay(3600_000)
            }
        }
    }

    fun checkNow() { core.scope.launch { check() } }

    private suspend fun check() {
        if (_checking.value) return
        _checking.value = true
        try {
            val body = httpGet(API)
            val r = Release.fromGitHub(JSONObject(body), System.currentTimeMillis()) ?: error("no usable release")
            _latest.value = r
            core.prefs.latestRelease = r
            _checkError.value = null
            val avail = available(r)
            if (avail != null && core.prefs.notifiedVersion != avail.version) {
                core.prefs.notifiedVersion = avail.version
                core.notifier.showUpdateAvailable(avail.version)
                core.log("info", "Update available: ADB Warden ${avail.version} (installed $currentVersion)")
            }
        } catch (e: Exception) {
            _checkError.value = e.message ?: e.javaClass.simpleName
        } finally {
            _checking.value = false
        }
    }

    /** Downloads the release APK and hands it to the system installer. Safe to call again to retry. */
    fun downloadAndInstall() {
        val r = available() ?: return
        val url = r.apkUrl ?: run { _install.value = InstallState.Failed("The release has no APK attached."); return }
        if (downloadJob?.isActive == true) return
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            _install.value = InstallState.NeedsPermission
            return
        }
        downloadJob = core.scope.launch {
            try {
                _install.value = InstallState.Downloading(r.version, null)
                val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val apk = File(dir, "adb-warden-${r.version}.apk")
                download(url, apk) { f -> _install.value = InstallState.Downloading(r.version, f) }
                _install.value = InstallState.Installing
                core.log("info", "Installing update ${r.version}")
                commit(apk)
            } catch (e: Exception) {
                fail("Download failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** Settings screen where the user allows this app to install updates. */
    fun permissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun dismissError() { if (_install.value is InstallState.Failed || _install.value is InstallState.NeedsPermission) _install.value = InstallState.Idle }

    private fun commit(apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            setSize(apk.length())
            // Lets later updates install without a prompt once this app installed itself (Android 12+).
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                s.fsync(out)
            }
            val status = PendingIntent.getBroadcast(
                ctx, id, Intent(ctx, UpdateReceiver::class.java).setAction(ACTION_INSTALL_STATUS),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            s.commit(status.intentSender)
        }
    }

    /** Called by [UpdateReceiver] with the installer's answer. */
    fun onInstallStatus(intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return fail("The installer gave no prompt.")
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                _install.value = InstallState.NeedsConfirm(confirm)
                // Works while the app is in front; otherwise the Home card and the notification offer it.
                runCatching { ctx.startActivity(confirm) }
                core.notifier.showUpdateConfirm(confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // Normally the process is replaced before this arrives.
                _install.value = InstallState.Idle
                core.notifier.cancelUpdate()
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                _install.value = InstallState.Idle
                core.notifier.cancelUpdate()
                core.log("info", "Update cancelled")
            }
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                fail("Android refused the update: it is signed with a different key than this app. " +
                    "This happens with self-built copies; uninstall and install the release APK instead.")
            else -> fail("Install failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"}")
        }
    }

    private fun fail(message: String) {
        _install.value = InstallState.Failed(message)
        core.notifier.cancelUpdate()
        core.log("error", "Update: $message")
    }

    private fun open(url: String): HttpURLConnection {
        var u = URL(url)
        repeat(5) {
            val c = (u.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "adb-warden-app/$currentVersion")
                setRequestProperty("Accept", if (url == API) "application/vnd.github+json" else "application/octet-stream")
            }
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: error("redirect without location")
                c.disconnect()
                u = URL(u, loc)
                if (u.protocol != "https") error("refusing a non-HTTPS download")
                return@repeat
            }
            if (code !in 200..299) { c.disconnect(); error("server answered $code") }
            return c
        }
        error("too many redirects")
    }

    private fun httpGet(url: String): String = open(url).let { c ->
        try { c.inputStream.bufferedReader().readText() } finally { c.disconnect() }
    }

    private fun download(url: String, to: File, progress: (Float?) -> Unit) {
        val c = open(url)
        try {
            val total = c.contentLengthLong.takeIf { it > 0 }
            var done = 0L
            var lastTick = 0L
            c.inputStream.use { input ->
                to.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastTick > 150) { lastTick = now; progress(total?.let { done.toFloat() / it }) }
                    }
                }
            }
            if (total != null && done != total) error("incomplete download ($done of $total bytes)")
        } finally {
            c.disconnect()
        }
    }

    companion object {
        const val REPO = "Wadjinny/adb-warden"
        const val API = "https://api.github.com/repos/$REPO/releases/latest"
        const val CHECK_EVERY_MS = 6 * 3600_000L
        const val ACTION_INSTALL_STATUS = "com.wadjinny.adbwarden.INSTALL_STATUS"
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Updater.ACTION_INSTALL_STATUS) WardenApp.core(context).updater.onInstallStatus(intent)
    }
}
