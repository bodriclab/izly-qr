package fr.izly.qrhelper

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Latest GitHub release, as far as the updater cares. */
data class ReleaseInfo(
    val tag: String,
    val name: String,
    val body: String,
    val htmlUrl: String,
    val apkUrl: String?,
    val apkSize: Long,
)

/**
 * In-app updater backed by the public GitHub releases of [REPO].
 * Pure helpers (version comparison, JSON parsing, network fetch) live in the companion object so
 * they can be unit-tested on the JVM. Uses its own SharedPreferences file ("izly_update"):
 * the account store (izly_accounts) and balance store are never touched.
 */
class Updater(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("izly_update", Context.MODE_PRIVATE)

    fun shouldAutoCheck(now: Long = System.currentTimeMillis()): Boolean =
        now - prefs.getLong(KEY_LAST_CHECK, 0L) !in 0 until CHECK_INTERVAL_MS

    fun markChecked(now: Long = System.currentTimeMillis()) { prefs.edit().putLong(KEY_LAST_CHECK, now).apply() }

    fun isIgnored(tag: String) = prefs.getString(KEY_IGNORED, null)?.equals(tag, ignoreCase = true) == true
    fun ignore(tag: String) { prefs.edit().putString(KEY_IGNORED, tag).apply() }

    /** Set while the user is in the "unknown sources" settings screen, so we can resume the install. */
    var pendingInstallPath: String?
        get() = prefs.getString(KEY_PENDING, null)
        set(v) { prefs.edit().apply { if (v == null) remove(KEY_PENDING) else putString(KEY_PENDING, v) }.apply() }

    sealed interface Check {
        data class Available(val release: ReleaseInfo) : Check
        object UpToDate : Check
        object Failed : Check
    }

    /** Blocking. [manual] = user tapped "Vérifier": ignored versions are offered again. */
    fun check(manual: Boolean): Check {
        val r = fetchLatest(httpClient()) ?: run { if (!manual) markChecked(); return Check.Failed }
        markChecked()
        if (!isNewer(r.tag, BuildConfig.VERSION_NAME)) return Check.UpToDate
        if (!manual && isIgnored(r.tag)) return Check.UpToDate
        return Check.Available(r)
    }

    /** Blocking. Downloads the APK into cache/updates/IzlyQR.apk; [onProgress] gets 0f..1f (or -1f if size unknown). */
    fun download(r: ReleaseInfo, onProgress: (Float) -> Unit): File {
        val url = r.apkUrl ?: throw IOException("no apk asset")
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val part = File(dir, "$ASSET_NAME.part")
        val out = File(dir, ASSET_NAME)
        val client = httpClient().newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT)
            .header("Accept", "application/octet-stream").build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("empty body")
            val total = body.contentLength().takeIf { it > 0 } ?: r.apkSize.takeIf { it > 0 } ?: -1L
            var done = 0L
            var lastReported = -1
            body.byteStream().use { input ->
                part.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        o.write(buf, 0, n); done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastReported) { lastReported = pct; onProgress((done.toFloat() / total).coerceIn(0f, 1f)) }
                        } else onProgress(-1f)
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("incomplete download")
        }
        if (!part.renameTo(out)) throw IOException("rename failed")
        return out
    }

    fun canInstall(): Boolean = ctx.packageManager.canRequestPackageInstalls()

    fun unknownSourcesIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))

    /** Hands the APK to the system package installer. Throws if no activity can handle it. */
    fun launchInstaller(apk: File) {
        val uri = FileProvider.getUriForFile(ctx, AUTHORITY, apk)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }

    fun openInBrowser(url: String) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) { }
    }

    companion object {
        const val REPO = "bodriclab/izly-qr"
        const val LATEST_URL = "https://api.github.com/repos/$REPO/releases/latest"
        const val RELEASES_PAGE = "https://github.com/$REPO/releases/latest"
        const val ASSET_NAME = "IzlyQR.apk"
        const val APK_MIME = "application/vnd.android.package-archive"
        const val AUTHORITY = "fr.izly.qrhelper.files"
        const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        val USER_AGENT = "IzlyQR-Android/${BuildConfig.VERSION_NAME} (+https://github.com/$REPO)"
        private const val KEY_LAST_CHECK = "last_check"
        private const val KEY_IGNORED = "ignored_tag"
        private const val KEY_PENDING = "pending_install"

        fun httpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true).followSslRedirects(true).build()

        /** "v1.4", "V1.4.2", "1.4-beta" → [1,4], [1,4,2], [1,4]; null if no leading number. */
        fun parseVersion(s: String?): List<Int>? {
            if (s == null) return null
            val m = Regex("""^\s*[vV]?\s*(\d+(?:\.\d+)*)""").find(s) ?: return null
            return m.groupValues[1].split('.').map { it.toIntOrNull() ?: return null }
        }

        /** Numeric, segment-wise comparison; missing segments count as 0 (v1.4 == v1.4.0). */
        fun compareVersions(a: List<Int>, b: List<Int>): Int {
            for (i in 0 until maxOf(a.size, b.size)) {
                val c = (a.getOrElse(i) { 0 }).compareTo(b.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            return 0
        }

        fun isNewer(remoteTag: String?, installed: String?): Boolean {
            val r = parseVersion(remoteTag) ?: return false
            val l = parseVersion(installed) ?: return true
            return compareVersions(r, l) > 0
        }

        /** Parses GitHub's /releases/latest JSON. Returns null for drafts/prereleases/garbage. */
        fun parseRelease(json: String): ReleaseInfo? = try {
            val o = JSONObject(json)
            val tag = o.optString("tag_name", "")
            if (tag.isBlank() || o.optBoolean("draft") || o.optBoolean("prerelease")) null
            else {
                val assets = o.optJSONArray("assets")
                var url: String? = null; var size = 0L
                if (assets != null) for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    if (a.optString("name").equals(ASSET_NAME, ignoreCase = true)) {
                        url = a.optString("browser_download_url").takeIf { it.startsWith("https://") }
                        size = a.optLong("size", 0L)
                        break
                    }
                }
                ReleaseInfo(
                    tag = tag,
                    name = o.optString("name", "").takeUnless { it == "null" } ?: "",
                    body = (if (o.isNull("body")) "" else o.optString("body", "")).trim(),
                    htmlUrl = o.optString("html_url", "").takeIf { it.startsWith("https://") } ?: RELEASES_PAGE,
                    apkUrl = url,
                    apkSize = size,
                )
            }
        } catch (_: Exception) { null }

        /** GET /releases/latest. Any network error, non-2xx (404 = no release yet) or bad JSON → null. */
        fun fetchLatest(client: OkHttpClient, url: String = LATEST_URL): ReleaseInfo? = try {
            client.newCall(Request.Builder().url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28").build()).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()?.let(::parseRelease)
            }
        } catch (_: Exception) { null }

        /** Changelog for the dialog: light Markdown cleanup + truncation. */
        fun changelog(body: String, max: Int = 600): String {
            val clean = body.replace("\r\n", "\n")
                .lines().joinToString("\n") { it.replace(Regex("""^\s{0,3}#{1,6}\s*"""), "").replace(Regex("""^\s*[*-]\s+"""), "• ") }
                .replace("**", "").replace(Regex("""\n{3,}"""), "\n\n").trim()
            if (clean.isEmpty()) return "Une nouvelle version est disponible."
            return if (clean.length <= max) clean else clean.take(max).trimEnd() + "…"
        }
    }
}
