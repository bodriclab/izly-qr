package fr.izly.qrhelper

import android.content.Context

/** Last known balance of one account. */
data class CachedBalance(val cents: Long, val fetchedAt: Long)

/**
 * Balance cache, kept in its OWN plain prefs file ("izly_balance_cache") so the encrypted
 * accounts file ("izly_accounts") and its master key are never touched. Keys are per account id.
 * No credentials are stored here.
 */
class BalanceStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("izly_balance_cache", Context.MODE_PRIVATE)

    fun get(id: String): CachedBalance? {
        if (!prefs.contains("cents_$id")) return null
        return CachedBalance(prefs.getLong("cents_$id", 0L), prefs.getLong("at_$id", 0L))
    }

    fun put(id: String, cents: Long, at: Long = System.currentTimeMillis()) {
        prefs.edit().putLong("cents_$id", cents).putLong("at_$id", at).remove("authfail_$id").apply()
    }

    /** Set after Izly rejected the credentials: auto-refresh stops for this account (avoid PIN lockout). */
    fun isAuthBlocked(id: String) = prefs.getBoolean("authfail_$id", false)
    fun setAuthBlocked(id: String, blocked: Boolean) {
        prefs.edit().apply { if (blocked) putBoolean("authfail_$id", true) else remove("authfail_$id") }.apply()
    }

    fun remove(id: String) {
        prefs.edit().remove("cents_$id").remove("at_$id").remove("authfail_$id").apply()
    }

    fun all(ids: List<String>): Map<String, CachedBalance> = ids.mapNotNull { id -> get(id)?.let { id to it } }.toMap()

    companion object {
        fun formatEuros(cents: Long): String {
            val neg = cents < 0
            val a = kotlin.math.abs(cents)
            val euros = (a / 100).toString().reversed().chunked(3).joinToString("\u202F").reversed()
            return (if (neg) "-" else "") + euros + "," + (a % 100).toString().padStart(2, '0') + " €"
        }

        fun relative(at: Long, now: Long = System.currentTimeMillis()): String {
            val m = ((now - at).coerceAtLeast(0)) / 60_000
            return when {
                m < 1 -> "à l'instant"
                m < 60 -> "il y a $m min"
                m < 48 * 60 -> "il y a ${m / 60} h"
                else -> "il y a ${m / (24 * 60)} j"
            }
        }
    }
}
