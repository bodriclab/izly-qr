package fr.izly.qrhelper

import android.util.Log
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

open class IzlyException(message: String) : Exception(message)

data class QrResult(val imageBytes: ByteArray, val expiry: String?)

/** Balance read from the portal home page. [cents] is signed (e.g. +8,20 → 820). */
data class BalanceResult(val cents: Long, val raw: String)

/** Result of one login used for balance and/or QR (null = not requested or failed, see the error fields). */
data class SessionResult(val balance: BalanceResult?, val qr: QrResult?, val balanceError: String?, val qrError: String?)

/** Thrown when Izly rejects the identifier / code (so auto-refresh can stop retrying). */
class IzlyAuthException(message: String) : Exception(message)

/**
 * Client for the official web portal mon-espace.izly.fr (no mobile API).
 *
 * Flow mirrors working open-source clients (jeromecst/izly, Robotechnic):
 * 1) GET /Home/Logon → CSRF cookie + form token
 * 2) POST /Home/Logon with NO redirect follow → expect 302 + .ASPXAUTH
 * 3) GET /Home/GenerateQRCode (warm session / antiforgery page)
 * 4) POST /Home/CreateQrCodeImg with nbrOfQrCode=1 → JSON list of data-URI QR images
 *
 * Note: CreateQrCodeImg returns HTTP 500 + JSON {Code:141, ErrorMessage:"Votre session a expiré"}
 * when unauthenticated — that must not be shown as a generic "server down".
 *
 * OkHttp's Cookie.parse can be picky about leading-dot names (.ASPXAUTH); we therefore
 * also force-parse raw Set-Cookie headers into the jar after login.
 */
class IzlyClient(private val baseUrl: String = "https://mon-espace.izly.fr") {

    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()

    private val jar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            mergeCookies(url.host, cookies)
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            cookieStore[url.host]?.toList() ?: emptyList()
    }

    private val baseBuilder = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .cookieJar(jar)

    /** Follows redirects (home / GenerateQRCode / CreateQrCodeImg). */
    private val http = baseBuilder.build()

    /** Login must NOT follow redirects — success is 302 + .ASPXAUTH (jeromecst pattern). */
    private val loginHttp = baseBuilder.followRedirects(false).followSslRedirects(false).build()

    // Desktop Chrome: mobile UA can hit different WAF / portal paths.
    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    @Synchronized
    fun generateQr(username: String, pin: String): QrResult {
        cookieStore.clear()
        try {
            login(username, pin)
            return fetchQr()
        } catch (e: IzlyException) {
            throw e
        } catch (e: IOException) {
            throw IzlyException("Erreur réseau : vérifie ta connexion Internet.")
        }
    }

    /**
     * Log in and read the balance shown on the portal home page (Accueil, GET /).
     * Source: element id="balance" (e.g. "+8,20 €"), same as jeromecst/izly and Izliw.
     */
    @Synchronized
    fun fetchBalance(username: String, pin: String): BalanceResult {
        cookieStore.clear()
        try {
            try {
                login(username, pin)
            } catch (e: IzlyException) {
                if (e.message == BAD_CREDENTIALS) throw IzlyAuthException(e.message ?: BAD_CREDENTIALS)
                throw e
            }
            return readBalance()
        } catch (e: IOException) {
            throw IzlyException("Erreur réseau.")
        }
    }

    /** Reads the balance on the home page; the session must already be logged in. */
    private fun readBalance(): BalanceResult {
        val home = exec(
            http,
            Request.Builder().url("$baseUrl/")
                .header("User-Agent", ua)
                .header("Referer", "$baseUrl/Home/Logon")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .get().build()
        )
        if (home.finalUrl.contains("Logon", ignoreCase = true) ||
            home.finalUrl.contains("SessionExpired", ignoreCase = true)
        ) throw IzlyException("Session expirée.")
        return parseBalance(home.body) ?: throw IzlyException("Solde introuvable sur la page d'accueil.")
    }

    /**
     * ONE login, then balance and/or QR over the same session (v1.5: fewer logins = lower lockout risk).
     * A failure of one part does not hide the other: see [SessionResult.balanceError] / [SessionResult.qrError].
     * @throws IzlyAuthException when Izly rejects the identifier / code
     * @throws IzlyException when the login itself fails (network, portal error…)
     */
    @Synchronized
    fun fetchSession(username: String, pin: String, wantBalance: Boolean = true, wantQr: Boolean = true): SessionResult {
        cookieStore.clear()
        try {
            login(username, pin)
        } catch (e: IzlyException) {
            if (e.message == BAD_CREDENTIALS) throw IzlyAuthException(e.message ?: BAD_CREDENTIALS)
            throw e
        } catch (e: IOException) {
            throw IzlyException("Erreur réseau : vérifie ta connexion Internet.")
        }
        var balance: BalanceResult? = null
        var balanceError: String? = null
        var qr: QrResult? = null
        var qrError: String? = null
        if (wantBalance) {
            try { balance = readBalance() }
            catch (e: IzlyException) { balanceError = e.message ?: "actualisation impossible" }
            catch (e: IOException) { balanceError = "Erreur réseau." }
        }
        if (wantQr) {
            try { qr = fetchQr() }
            catch (e: IzlyException) { qrError = e.message ?: "QR indisponible" }
            catch (e: IOException) { qrError = "Erreur réseau." }
        }
        return SessionResult(balance, qr, balanceError, qrError)
    }

    /** Cookie names currently held for [baseUrl]'s host (never values). */
    internal fun cookieNames(): List<String> =
        cookieStore.values.flatten().map { it.name }.distinct().sorted()

    /** Epoch ms of the last successful login on this instance (0 = none). Lets history reuse a fresh session. */
    @Volatile internal var loginAt = 0L

    internal fun login(username: String, pin: String) {
        loginAt = 0L
        val page = exec(http, Request.Builder().url("$baseUrl/Home/Logon").header("User-Agent", ua).get().build())
        val token = extractToken(page.body)
            ?: throw IzlyException("Page de connexion Izly inattendue (jeton CSRF introuvable).")

        val body = buildLoginForm(token, username, pin)
        val resp = loginHttp.newCall(
            Request.Builder().url("$baseUrl/Home/Logon").post(body)
                .header("User-Agent", ua)
                .header("Referer", "$baseUrl/Home/Logon")
                .header("Origin", baseUrl)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()
        ).execute()

        resp.use { r ->
            // Force-ingest every Set-Cookie (OkHttp may skip leading-dot names like .ASPXAUTH).
            forceStoreRawCookies(r.request.url, r.headers("Set-Cookie"))
            logCookieNames("after-login")

            val loc = r.header("Location").orEmpty()
            val html = r.body?.string().orEmpty()
            logSnippet("login", r.code, html)

            if (html.contains("bloqu", ignoreCase = true)) {
                throw IzlyException("Compte Izly bloqué (trop d'essais). Réinitialise ton code sur izly.fr.")
            }

            // Success: 302/303 away from Logon with auth cookie set.
            val redirectedAway = r.code in listOf(301, 302, 303, 307, 308) &&
                loc.isNotEmpty() && !loc.contains("Logon", ignoreCase = true)

            if (!redirectedAway) {
                // Still on Logon (typically HTTP 200) → bad credentials or CSRF mismatch.
                if (r.code >= 500) {
                    throw IzlyException(parseServerError(html, r.code, stage = "connexion"))
                }
                throw IzlyException(BAD_CREDENTIALS)
            }

            if (!hasAspxAuth()) {
                throw IzlyException("Connexion refusée (cookie de session manquant). Réessaie.")
            }
            loginAt = System.currentTimeMillis()
        }
    }

    /** True when a logged-in session made less than [SESSION_REUSE_MS] ago can be reused. */
    internal fun hasFreshSession(now: Long = System.currentTimeMillis()): Boolean =
        isSessionFresh(loginAt, now) && hasAspxAuth()

    /**
     * Recent operations (payments + top-ups) and the current balance. Called only when the user opens the history.
     * Reuses the logged-in session of a QR / balance sync made moments ago; if the portal says the session is gone
     * it logs in once more and retries. Wrong credentials → [IzlyAuthException].
     */
    @Synchronized
    fun fetchHistory(username: String, pin: String, limit: Int = HistoryParser.MAX_ITEMS): HistoryResult {
        val reused = hasFreshSession()
        try {
            if (!reused) loginForHistory(username, pin)
            return try {
                readHistory(limit)
            } catch (e: IzlyException) {
                if (reused && e.message?.contains("expir", ignoreCase = true) == true) {
                    loginForHistory(username, pin)
                    readHistory(limit)
                } else throw e
            }
        } catch (e: IOException) {
            throw IzlyException("Erreur réseau.")
        }
    }

    /**
     * Logs in (or reuses a session made less than 5 min ago) and returns the cookies for the payment WebView plus the
     * page to open: the portal's top-up page when it answers, else the home page (the user can click "Recharger").
     * Wrong credentials → [IzlyAuthException].
     */
    @Synchronized
    fun openPortalSession(username: String, pin: String): PortalSession {
        val reused = hasFreshSession()
        try {
            if (!reused) loginForHistory(username, pin)
            val known = try { probeRecharge() } catch (e: IzlyException) {
                if (reused && e.message?.contains("expir", ignoreCase = true) == true) {
                    loginForHistory(username, pin)
                    probeRecharge()
                } else throw e
            }
            val start = if (known) PortalPolicy.rechargeUrl(baseUrl) else PortalPolicy.homeUrl(baseUrl)
            return PortalSession(start, PortalPolicy.homeUrl(baseUrl), portalCookies(), known)
        } catch (e: IOException) {
            throw IzlyException("Erreur réseau.")
        }
    }

    /** True if /Home/Recharge answers 200 while logged in; false when unknown/failing; throws when the session is gone. */
    private fun probeRecharge(): Boolean = try {
        val r = exec(
            http,
            Request.Builder().url(PortalPolicy.rechargeUrl(baseUrl))
                .header("User-Agent", ua)
                .header("Referer", "$baseUrl/")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .get().build()
        )
        if (r.finalUrl.contains("Logon", ignoreCase = true) || r.finalUrl.contains("SessionExpired", ignoreCase = true)) {
            throw IzlyException("Session expirée.")
        }
        true
    } catch (e: IzlyException) {
        if (e.message?.contains("expir", ignoreCase = true) == true) throw e
        false
    }

    internal fun portalCookies(): List<PortalCookie> {
        val host = baseUrl.toHttpUrl().host
        val now = System.currentTimeMillis()
        return (cookieStore[host] ?: emptyList<Cookie>()).filter { it.value.isNotEmpty() && it.expiresAt > now }
            .map { PortalCookie.from(it, now) }
    }

    private fun loginForHistory(username: String, pin: String) {
        cookieStore.clear()
        try {
            login(username, pin)
        } catch (e: IzlyException) {
            if (e.message == BAD_CREDENTIALS) throw IzlyAuthException(e.message ?: BAD_CREDENTIALS)
            throw e
        }
    }

    private fun readHistory(limit: Int): HistoryResult {
        fun load(path: String, kind: TxKind): Result<List<Transaction>> = try {
            val r = exec(
                http,
                Request.Builder().url("$baseUrl$path")
                    .header("User-Agent", ua)
                    .header("X-Requested-With", "XMLHttpRequest")
                    .header("Referer", "$baseUrl/")
                    .header("Accept", "text/html, */*; q=0.01")
                    .get().build()
            )
            if (r.finalUrl.contains("Logon", ignoreCase = true) || r.finalUrl.contains("SessionExpired", ignoreCase = true)) {
                throw IzlyException("Session expirée.")
            }
            Result.success(HistoryParser.parse(r.body, kind))
        } catch (e: IzlyException) { Result.failure(e)
        } catch (e: IOException) { Result.failure(IzlyException("Erreur réseau.")) }

        val payments = load("/Home/GetPayments", TxKind.PAYMENT)
        // A gone session must surface now so that the caller can log in again.
        payments.exceptionOrNull()?.let { if (it.message?.contains("expir", ignoreCase = true) == true) throw it }
        val topups = load("/Home/GetTopups", TxKind.TOPUP)
        if (payments.isFailure && topups.isFailure) throw (payments.exceptionOrNull() ?: IzlyException("Historique indisponible."))
        val balance = try { readBalance() } catch (_: IzlyException) { null } catch (_: IOException) { null }
        val items = HistoryParser.merge(listOf(payments.getOrDefault(emptyList()), topups.getOrDefault(emptyList())), limit)
        return HistoryResult(balance, items, partial = payments.isFailure || topups.isFailure)
    }

    internal fun fetchQr(): QrResult {
        // Warm the authenticated session on the QR page (same path as the portal UI).
        runCatching {
            val warm = exec(
                http,
                Request.Builder().url("$baseUrl/Home/GenerateQRCode")
                    .header("User-Agent", ua)
                    .header("Referer", "$baseUrl/")
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .get().build()
            )
            if (warm.finalUrl.contains("Logon", ignoreCase = true) ||
                warm.finalUrl.contains("SessionExpired", ignoreCase = true)
            ) {
                throw IzlyException("Session expirée après connexion, réessaie.")
            }
            logSnippet("generateQrPage", 200, warm.body)
            logCookieNames("after-warmup")
        }.getOrElse { e ->
            if (e is IzlyException) throw e
            // Non-fatal if the warm GET fails for an unexpected reason — still try CreateQrCodeImg.
            try { Log.d(TAG, "GenerateQRCode warm-up skipped: ${e.message}") } catch (_: Throwable) {}
        }

        if (!hasAspxAuth()) {
            throw IzlyException(
                "La connexion n'a pas tenu : cookie .ASPXAUTH absent avant CreateQrCodeImg. " +
                    "Vérifie identifiant / code secret et réessaie."
            )
        }
        logCookieNames("before-CreateQrCodeImg")

        val req = Request.Builder().url("$baseUrl/Home/CreateQrCodeImg")
            .post(FormBody.Builder().add("numberOfQrCodes", "1").build())
            .header("User-Agent", ua)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Referer", "$baseUrl/Home/GenerateQRCode")
            .header("Origin", baseUrl)
            .header("Accept", "application/json, text/javascript, */*; q=0.01")
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .build()

        val result = exec(http, req)
        if (result.finalUrl.contains("Logon", ignoreCase = true)) {
            throw IzlyException(
                "La connexion n'a pas tenu (redirection vers Logon). " +
                    "Le cookie de session n'est pas envoyé correctement — réessaie."
            )
        }
        return parseQr(result.body)
    }

    private fun hasAspxAuth(): Boolean =
        cookieStore.values.flatten().any { it.name.equals(".ASPXAUTH", ignoreCase = true) && it.value.isNotBlank() }

    private fun mergeCookies(host: String, cookies: List<Cookie>) {
        val list = cookieStore.getOrPut(host) { mutableListOf() }
        cookies.forEach { c ->
            list.removeAll { it.name.equals(c.name, ignoreCase = true) }
            // Drop expired / cleared auth cookies (Izly sends .ASPXAUTH= with past expiry)
            if (c.expiresAt < System.currentTimeMillis() || c.value.isEmpty()) return@forEach
            list.add(c)
        }
    }

    /**
     * Manually parse raw Set-Cookie header values and force them into the jar.
     * Needed because OkHttp Cookie.parse can reject names like `.ASPXAUTH`.
     */
    internal fun forceStoreRawCookies(url: HttpUrl, setCookieHeaders: List<String>) {
        val parsed = setCookieHeaders.mapNotNull { raw -> parseSetCookieLenient(url, raw) }
        mergeCookies(url.host, parsed)
        // Also try OkHttp's parser as a second source (domain/path attributes).
        val viaOkHttp = setCookieHeaders.mapNotNull { Cookie.parse(url, it) }
        mergeCookies(url.host, viaOkHttp)
    }

    private fun logCookieNames(label: String) {
        val names = cookieNames().joinToString(",")
        val line = "cookies[$label]=[$names]"
        try {
            Log.d(TAG, line)
        } catch (_: Throwable) {
            System.out.println("IzlyClient: $line")
        }
    }

    private data class ExecResult(val finalUrl: String, val body: String, val code: Int)

    private fun exec(client: OkHttpClient, req: Request): ExecResult =
        client.newCall(req).execute().use { r ->
            // Keep jar in sync on every hop (incl. antiforgery cookies from warm-up).
            forceStoreRawCookies(r.request.url, r.headers("Set-Cookie"))
            val body = r.body?.string().orEmpty()
            logSnippet(req.url.encodedPath, r.code, body)
            if (r.code >= 500) {
                throw IzlyException(parseServerError(body, r.code, stage = stageFor(req.url.encodedPath)))
            }
            if (!r.isSuccessful) {
                throw IzlyException("Réponse Izly inattendue (HTTP ${r.code}).")
            }
            ExecResult(r.request.url.toString(), body, r.code)
        }

    companion object {
        private const val TAG = "IzlyClient"
        /** A session logged in less than this long ago is reused for the history (avoids a second login). */
        const val SESSION_REUSE_MS = 5 * 60_000L

        fun isSessionFresh(loginAt: Long, now: Long, maxAgeMs: Long = SESSION_REUSE_MS): Boolean =
            loginAt > 0L && now >= loginAt && now - loginAt < maxAgeMs

        const val BAD_CREDENTIALS = "Identifiant ou code secret incorrect."

        private val amountRe = Regex("""([+\-−]?)\s*(\d{1,3}(?:[\s\u00A0\u202F.]\d{3})+(?!\d)|\d+)(?:[,.](\d{1,2}))?""")
        private val balanceIdRe = Regex(
            """<[^>]*\bid\s*=\s*["']balance["'][^>]*>([\s\S]{0,400})""", RegexOption.IGNORE_CASE
        )
        private val balanceClassRe = Regex(
            """<[^>]*\bclass\s*=\s*["'][^"']*\bbalance(?:-amount|-value)?(?![\w-])[^"']*["'][^>]*>([\s\S]{0,400})""",
            RegexOption.IGNORE_CASE
        )

        private fun htmlText(fragment: String): String =
            fragment.replace(Regex("<[^>]*>"), " ")
                .replace("&nbsp;", " ").replace("&#160;", " ").replace("&euro;", "€").replace("&#8364;", "€")
                .replace("&#x2B;", "+").replace("&#43;", "+")
                .replace(Regex("\\s+"), " ").trim()

        /** Parse an amount like "+8,20 €", "-1,50", "1 234,56" into signed cents. */
        fun parseAmount(text: String): Long? {
            val t = htmlText(text)
            val m = amountRe.find(t) ?: return null
            if (m.groupValues[2].isEmpty()) return null
            val euros = m.groupValues[2].replace(Regex("[\\s\u00A0\u202F.]"), "").toLongOrNull() ?: return null
            val dec = m.groupValues[3].let { if (it.isEmpty()) 0L else it.padEnd(2, '0').toLong() }
            val cents = euros * 100 + dec
            return if (m.groupValues[1] == "-" || m.groupValues[1] == "−") -cents else cents
        }

        /** Extract the balance from the home page HTML; null if not found. */
        fun parseBalance(html: String): BalanceResult? {
            for (re in listOf(balanceIdRe, balanceClassRe)) {
                for (m in re.findAll(html)) {
                    val inner = m.groupValues[1]
                    val txt = htmlText(inner)
                    if (!txt.any { it.isDigit() }) continue
                    val cents = parseAmount(txt) ?: continue
                    return BalanceResult(cents, amountRe.find(txt)?.value?.trim() ?: txt.take(20))
                }
            }
            return null
        }

        private val tokenRe = Regex(
            """name="__RequestVerificationToken"[^>]*value="([^"]+)"|value="([^"]+)"[^>]*name="__RequestVerificationToken""""
        )

        fun extractToken(html: String): String? =
            tokenRe.find(html)?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }

        fun buildLoginForm(token: String, username: String, pin: String): FormBody {
            require(pin.length == 6 && pin.all { it.isDigit() }) { "Le code secret doit faire 6 chiffres." }
            val u = username.trim()
            // Send both casings: portal HTML uses "Username"; jeromecst / some binders use "UserName".
            return FormBody.Builder()
                .add("__RequestVerificationToken", token)
                .add("ReturnUrl", "")
                .add("Username", u)
                .add("UserName", u)
                .add("Password", pin)
                .build()
        }

        /**
         * Lenient Set-Cookie parser that accepts leading-dot cookie names (.ASPXAUTH)
         * which OkHttp's Cookie.parse may reject.
         */
        fun parseSetCookieLenient(url: HttpUrl, header: String): Cookie? {
            val first = header.substringBefore(';').trim()
            val eq = first.indexOf('=')
            if (eq <= 0) return null
            val name = first.substring(0, eq).trim()
            val value = first.substring(eq + 1).trim()
            if (name.isEmpty()) return null
            // Empty value → treat as delete (skip).
            if (value.isEmpty()) return null

            var secure = false
            var httpOnly = false
            var persistent = false
            var expiresAt = Long.MAX_VALUE
            var path: String? = null
            var domain: String? = null

            header.substringAfter(';', missingDelimiterValue = "")
                .split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { attr ->
                    val aEq = attr.indexOf('=')
                    val aName = (if (aEq >= 0) attr.substring(0, aEq) else attr).trim()
                    val aVal = if (aEq >= 0) attr.substring(aEq + 1).trim() else ""
                    when {
                        aName.equals("Secure", ignoreCase = true) -> secure = true
                        aName.equals("HttpOnly", ignoreCase = true) -> httpOnly = true
                        aName.equals("Path", ignoreCase = true) -> path = aVal.ifEmpty { "/" }
                        aName.equals("Domain", ignoreCase = true) -> domain = aVal.removePrefix(".")
                        aName.equals("Max-Age", ignoreCase = true) -> {
                            val secs = aVal.toLongOrNull() ?: return@forEach
                            if (secs <= 0) {
                                expiresAt = Long.MIN_VALUE
                                persistent = true
                            } else {
                                expiresAt = System.currentTimeMillis() + secs * 1000L
                                persistent = true
                            }
                        }
                        aName.equals("Expires", ignoreCase = true) -> {
                            // Best-effort RFC1123; if unparsable keep as session cookie.
                            val parsed = parseHttpDate(aVal)
                            if (parsed != null) {
                                expiresAt = parsed
                                persistent = true
                            }
                        }
                    }
                }

            if (expiresAt < System.currentTimeMillis()) return null

            val builder = Cookie.Builder()
                .name(name)
                .value(value)
                .path(path ?: "/")
            if (persistent && expiresAt != Long.MAX_VALUE) {
                builder.expiresAt(expiresAt)
            }
            val domainFinal = domain
            if (domainFinal != null && domainFinal.isNotBlank()) {
                // hostOnly when Domain omitted — safer for auth cookies on mon-espace.izly.fr
                try {
                    builder.domain(domainFinal)
                } catch (_: IllegalArgumentException) {
                    builder.hostOnlyDomain(url.host)
                }
            } else {
                builder.hostOnlyDomain(url.host)
            }
            if (secure) builder.secure()
            if (httpOnly) builder.httpOnly()
            return try {
                builder.build()
            } catch (_: Exception) {
                null
            }
        }


        private fun parseHttpDate(value: String): Long? {
            val patterns = arrayOf(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "EEE, dd-MMM-yyyy HH:mm:ss zzz",
                "EEE MMM dd HH:mm:ss yyyy"
            )
            for (p in patterns) {
                try {
                    val fmt = java.text.SimpleDateFormat(p, java.util.Locale.US)
                    fmt.isLenient = false
                    return fmt.parse(value)?.time
                } catch (_: Exception) {}
            }
            return null
        }

        fun parseQr(json: String): QrResult {
            val trimmed = json.trim()
            if (trimmed.equals("SessionExpired", ignoreCase = true)) {
                throw IzlyException("Session Izly expirée. Réessaie.")
            }
            // Current portal: { validityDate, images: [base64 png, ...] }
            try {
                val o = JSONObject(trimmed)
                if (o.has("ErrorMessage") || o.has("Code")) {
                    throw IzlyException(parseServerError(trimmed, 200, stage = "QR"))
                }
                val images = o.optJSONArray("images")
                if (images != null && images.length() > 0) {
                    var b64 = images.getString(0)
                    if (b64.contains("base64,")) b64 = b64.substringAfter("base64,")
                    val bytes = java.util.Base64.getMimeDecoder().decode(b64)
                    val expiry = o.optString("validityDate").takeIf { it.isNotBlank() && it != "null" }
                    return QrResult(bytes, expiry)
                }
            } catch (e: IzlyException) {
                throw e
            } catch (_: Exception) {
                // fall through to legacy shapes
            }
            // Legacy: JSON array of { Src: data-uri }
            val arr = try {
                JSONArray(trimmed)
            } catch (e: Exception) {
                throw IzlyException("Réponse QR illisible (session refusée ?).")
            }
            if (arr.length() == 0) throw IzlyException("Izly n'a renvoyé aucun QR code.")
            val o = arr.getJSONObject(0)
            val src = o.optString("Src").ifEmpty { o.optString("src") }
            val b64 = src.substringAfter("base64,", src)
            if (b64.isEmpty()) throw IzlyException("QR code absent de la réponse.")
            val bytes = java.util.Base64.getMimeDecoder().decode(b64)
            val expiry = listOf("ExpirationDate", "Expiration", "ExpiryDate", "DateExpiration", "Validity", "validityDate")
                .firstNotNullOfOrNull { k -> o.optString(k).takeIf { it.isNotBlank() && it != "null" } }
            return QrResult(bytes, expiry)
        }

        /** Map Izly JSON error envelopes (often returned with HTTP 500) to actionable French text. */
        fun parseServerError(body: String, code: Int, stage: String = ""): String {
            val obj = runCatching { JSONObject(body) }.getOrNull()
            val msg = obj?.optString("ErrorMessage")?.ifBlank { obj.optString("Message") }.orEmpty().trim()
            val errCode = obj?.optInt("Code", -1) ?: -1

            val lower = msg.lowercase()
            // Code 141 = session expired / not authenticated on CreateQrCodeImg
            if (errCode == 141 || (lower.contains("session") && (lower.contains("expir") || lower.contains("expiré")))) {
                return "La connexion n'a pas tenu (session Izly expirée / Code $errCode). " +
                    "Le login n'a pas établi de cookie .ASPXAUTH valide — vérifie identifiant et code secret, puis réessaie."
            }
            return when {
                msg.isNotBlank() && stage == "QR" ->
                    "Échec génération QR : $msg"
                msg.isNotBlank() && stage == "connexion" ->
                    "Échec connexion : $msg"
                msg.isNotBlank() ->
                    "Izly a refusé l'opération : $msg"
                stage == "QR" ->
                    "Génération du QR impossible (HTTP $code). Réessaie dans un instant."
                else ->
                    "Le serveur Izly a renvoyé une erreur (HTTP $code). Réessaie plus tard."
            }
        }

        private fun stageFor(path: String): String = when {
            path.contains("CreateQrCodeImg", ignoreCase = true) -> "QR"
            path.contains("Logon", ignoreCase = true) -> "connexion"
            else -> ""
        }

        private fun logSnippet(label: String, code: Int, body: String) {
            val snippet = body.replace(Regex("""\s+"""), " ").take(180)
            val line = "$label HTTP $code body=${snippet.ifEmpty { "<empty>" }}"
            try {
                Log.d(TAG, line)
            } catch (_: Throwable) {
                // android.util.Log is a stub in JVM unit tests
                System.out.println("IzlyClient: $line")
            }
        }
    }
}
