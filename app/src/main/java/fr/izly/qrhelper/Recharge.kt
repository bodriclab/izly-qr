package fr.izly.qrhelper

import android.webkit.CookieManager
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** A session cookie of the portal, ready to be handed to the WebView. Contains the session id, never card data. */
data class PortalCookie(val name: String, val value: String, val path: String, val secure: Boolean, val httpOnly: Boolean, val maxAgeSec: Long?) {
    /** Set-Cookie style string for [CookieManager.setCookie] (host-only cookie: no Domain attribute). */
    fun toSetCookie(): String = buildString {
        append(name).append('=').append(value)
        append("; Path=").append(path.ifEmpty { "/" })
        if (maxAgeSec != null && maxAgeSec > 0) append("; Max-Age=").append(maxAgeSec)
        if (secure) append("; Secure")
        if (httpOnly) append("; HttpOnly")
    }

    companion object {
        fun from(c: Cookie, now: Long = System.currentTimeMillis()): PortalCookie = PortalCookie(
            c.name, c.value, c.path, c.secure, c.httpOnly,
            if (c.persistent) ((c.expiresAt - now) / 1000).coerceAtLeast(1) else null
        )
    }
}

/** Logged-in portal session to load in the WebView. [startUrl] is the top-up page, or the home page as fallback. */
data class PortalSession(val startUrl: String, val homeUrl: String, val cookies: List<PortalCookie>, val rechargePageKnown: Boolean)

/** URL rules of the in-app payment WebView (pure, unit-tested). */
object PortalPolicy {
    /** Card top-up page of the web portal ("Recharger mon compte"), as used by open-source Izly clients. */
    const val RECHARGE_PATH = "/Home/Recharge"

    fun rechargeUrl(base: String) = base.trimEnd('/') + RECHARGE_PATH
    fun homeUrl(base: String) = base.trimEnd('/') + "/"

    /** Only https may be shown: the portal, 3-D Secure pages of any bank, payment processors. Everything else is blocked. */
    fun isAllowed(url: String?): Boolean {
        val u = url?.toHttpUrlOrNull() ?: return false
        return u.isHttps && u.host.isNotEmpty()
    }

    /** about:blank is used internally by WebView during navigation and carries no content. */
    fun isIgnorable(url: String?) = url == "about:blank"
}

/** CookieManager plumbing (main thread). Writes the portal session cookies only; reads nothing from pages. */
object WebCookies {
    private suspend fun awaitAll(n: Int, start: (done: () -> Unit) -> Unit) {
        if (n == 0) return
        suspendCancellableCoroutine<Unit> { cont ->
            val left = AtomicInteger(n)
            start { if (left.decrementAndGet() == 0 && cont.isActive) cont.resume(Unit) }
        }
    }

    suspend fun wipe() {
        val m = CookieManager.getInstance()
        suspendCancellableCoroutine<Unit> { cont -> m.removeAllCookies { if (cont.isActive) cont.resume(Unit) } }
        m.flush()
    }

    /** Replaces every WebView cookie by the portal session cookies of [baseUrl]. */
    suspend fun inject(baseUrl: String, cookies: List<PortalCookie>) {
        wipe()
        val m = CookieManager.getInstance()
        m.setAcceptCookie(true)
        awaitAll(cookies.size) { done -> cookies.forEach { c -> m.setCookie(baseUrl, c.toSetCookie()) { done() } } }
        m.flush()
    }
}
