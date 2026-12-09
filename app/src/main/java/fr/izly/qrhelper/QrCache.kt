package fr.izly.qrhelper

import android.content.Context
import android.util.Base64
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** A pre-generated QR (first image of the portal response) and the instant it stops being valid. */
class CachedQr(val bytes: ByteArray, val rawValidity: String, val validUntil: Long)

/** Pure decision logic (unit-tested): validity parsing, show-vs-regenerate, background prefetch rate limit. */
object QrPolicy {
    /** On tap, a cached QR is shown only if it stays valid for MORE than this. */
    const val MIN_SHOW_MS = 60_000L
    /** Background prefetch is skipped if a cached QR still has more than this left. */
    const val PREFETCH_MIN_VALID_MS = 120_000L
    /** At most one background prefetch per account per interval (persisted). Explicit taps are not limited. */
    const val PREFETCH_INTERVAL_MS = 5 * 60_000L

    /** Izly's validityDate is Paris wall-clock time, whatever the phone's own time zone is. */
    val PARIS: TimeZone = TimeZone.getTimeZone("Europe/Paris")

    /** Parses "dd/MM/yyyy HH:mm:ss" (or without seconds) as Europe/Paris; null if unparsable. */
    fun parseValidity(raw: String?): Long? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return null
        for (pattern in listOf("dd/MM/yyyy HH:mm:ss", "dd/MM/yyyy HH:mm")) {
            val f = SimpleDateFormat(pattern, Locale.ROOT)
            f.timeZone = PARIS
            f.isLenient = false
            val pos = ParsePosition(0)
            val d = f.parse(t, pos)
            if (d != null && pos.index == t.length) return d.time
        }
        return null
    }

    /** True when the cached QR can be displayed immediately. */
    fun canShow(validUntil: Long?, now: Long): Boolean = validUntil != null && validUntil - now > MIN_SHOW_MS

    fun shouldPrefetch(validUntil: Long?, lastPrefetchAt: Long?, authBlocked: Boolean, now: Long): Boolean {
        if (authBlocked) return false
        if (validUntil != null && validUntil - now > PREFETCH_MIN_VALID_MS) return false
        // A clock that jumped backwards (now < last) must not block prefetch forever.
        if (lastPrefetchAt != null && now >= lastPrefetchAt && now - lastPrefetchAt < PREFETCH_INTERVAL_MS) return false
        return true
    }
}

/**
 * QR cache in its OWN private prefs file ("izly_qr_cache"); AccountStore ("izly_accounts") and
 * BalanceStore ("izly_balance_cache") are never touched. Keys are per account id. No credentials here.
 */
class QrStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("izly_qr_cache", Context.MODE_PRIVATE)

    fun get(id: String): CachedQr? {
        val b64 = prefs.getString("png_$id", null) ?: return null
        val until = prefs.getLong("until_$id", 0L)
        if (until <= 0L) return null
        return try {
            CachedQr(Base64.decode(b64, Base64.NO_WRAP), prefs.getString("raw_$id", "") ?: "", until)
        } catch (_: IllegalArgumentException) { null }
    }

    fun put(id: String, bytes: ByteArray, rawValidity: String, validUntil: Long) {
        prefs.edit().putString("png_$id", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .putString("raw_$id", rawValidity).putLong("until_$id", validUntil).apply()
    }

    /** Drops the QR only (used / consumed); keeps the prefetch timestamp so the rate limit holds. */
    fun dropQr(id: String) {
        prefs.edit().remove("png_$id").remove("raw_$id").remove("until_$id").apply()
    }

    fun lastPrefetchAt(id: String): Long? = if (prefs.contains("pf_$id")) prefs.getLong("pf_$id", 0L) else null
    fun markPrefetch(id: String, at: Long = System.currentTimeMillis()) { prefs.edit().putLong("pf_$id", at).apply() }

    /** Account edited or deleted: forget everything about it. */
    fun remove(id: String) {
        prefs.edit().remove("png_$id").remove("raw_$id").remove("until_$id").remove("pf_$id").apply()
    }

    /** Valid-until of every cached QR, for the card indicator. */
    fun validUntilAll(ids: List<String>): Map<String, Long> =
        ids.mapNotNull { id -> prefs.getLong("until_$id", 0L).takeIf { it > 0L && prefs.contains("png_$id") }?.let { id to it } }.toMap()
}
