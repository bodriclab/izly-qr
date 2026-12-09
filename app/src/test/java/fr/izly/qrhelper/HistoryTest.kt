package fr.izly.qrhelper

import android.content.SharedPreferences
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class HistoryTest {
    private fun ms(iso: String) = Instant.parse(iso).toEpochMilli()

    // Shape used by the portal fragments, as read by Izliw / izlyclient (dart): li.list-group-item with
    // p.operation-type, p.oeration-date (sic), p.operation-amount and a .badge status.
    private val paymentsHtml = """
        <ul class="list-group">
          <li class="list-group-item">
            <div class="row">
              <div class="col"><p class="operation-type">Paiement - RU Mouffetard</p>
                <p class="oeration-date">09/12/2026 12:15</p></div>
              <div class="col"><p class="operation-amount">-3,30 &euro;</p>
                <span class="badge badge-success"> Succès </span></div>
            </div>
          </li>
          <li class="list-group-item">
            <div class="row">
              <div class="col"><p class="operation-type">Paiement - Cafétéria</p>
                <p class="oeration-date">08/12/2026 08:05</p></div>
              <div class="col"><p class="operation-amount">1,20</p>
                <span class="badge badge-danger"> Échec </span></div>
            </div>
          </li>
        </ul>""".trimIndent()

    private val topupsHtml = """
        <ul><li class="list-group-item some-other">
          <p class="operation-type">Rechargement - Carte bancaire</p>
          <p class="oeration-date">01/12/2026 18:40</p>
          <p class="operation-amount">+20,00 €</p><span class="badge badge-success">Succès</span>
        </li></ul>""".trimIndent()

    @Test fun parsesPaymentsFragment() {
        val r = HistoryParser.parse(paymentsHtml, TxKind.PAYMENT)
        assertEquals(2, r.size)
        assertEquals("Paiement - RU Mouffetard", r[0].label)
        assertEquals(-330L, r[0].cents)
        assertEquals("Succès", r[0].status)
        assertEquals(ms("2026-12-09T11:15:00Z"), r[0].at) // Paris winter time = UTC+1
        assertEquals(-120L, r[1].cents)                    // unsigned amount in the payments list = payment
        assertEquals("Échec", r[1].status)
    }

    @Test fun parsesTopupsFragmentAsPositive() {
        val r = HistoryParser.parse(topupsHtml, TxKind.TOPUP)
        assertEquals(1, r.size)
        assertEquals(2000L, r[0].cents)
        assertEquals("Rechargement - Carte bancaire", r[0].label)
    }

    @Test fun signRules() {
        assertEquals(-150L, HistoryParser.signed("1,50", TxKind.PAYMENT))
        assertEquals(-150L, HistoryParser.signed("-1,50 €", TxKind.PAYMENT))
        assertEquals(150L, HistoryParser.signed("+1,50 €", TxKind.PAYMENT)) // refund
        assertEquals(150L, HistoryParser.signed("1,50", TxKind.TOPUP))
        assertEquals(-150L, HistoryParser.signed("−1,50 €", TxKind.TOPUP)) // unicode minus
        assertEquals(123456L, HistoryParser.signed("1 234,56 €", TxKind.TOPUP))
        assertNull(HistoryParser.signed("n/a", TxKind.PAYMENT))
    }

    @Test fun dateParsingIsParisTime() {
        assertEquals(ms("2026-07-15T10:00:00Z"), HistoryParser.parseDate("15/07/2026 12:00"))
        assertEquals(ms("2026-07-15T10:00:30Z"), HistoryParser.parseDate("le 15/07/2026 à 12:00:30"))
        assertEquals(ms("2026-12-08T23:00:00Z"), HistoryParser.parseDate("09/12/2026"))
        assertNull(HistoryParser.parseDate("31/02/2026 10:00"))
        assertNull(HistoryParser.parseDate("hier"))
    }

    @Test fun fallsBackToTableRows() {
        val html = """<table><tr><th>Date</th><th>Libellé</th><th>Montant</th></tr>
            <tr><td>09/12/2026 12:15</td><td>RU Censier</td><td>-3,30 €</td></tr>
            <tr><td>08/12/2026 12:10</td><td>Laverie</td><td>2,00 €</td></tr></table>"""
        val r = HistoryParser.parse(html, TxKind.PAYMENT)
        assertEquals(2, r.size)
        assertEquals("RU Censier", r[0].label)
        assertEquals(-330L, r[0].cents)
    }

    @Test fun fallsBackToPlainTextScan() {
        val html = """<div><span>09/12/2026 12:15</span><span>RU Censier</span><b>-3,30 €</b></div>
            <div><span>01/12/2026 18:40</span><span>Rechargement</span><b>+20,00 €</b></div>"""
        val r = HistoryParser.parse(html, TxKind.PAYMENT)
        assertEquals(2, r.size)
        assertEquals("RU Censier", r[0].label); assertEquals(-330L, r[0].cents)
        assertEquals("Rechargement", r[1].label); assertEquals(2000L, r[1].cents) // explicit + = positive
    }

    @Test fun parsesJsonShapes() {
        val json = """[{"Date":"09/12/2026 12:15","Label":"RU","Amount":"-3,30"},
            {"date":"2026-12-01T18:40:00","title":"Recharge","amount":20.0,"status":"Succès"}]"""
        val r = HistoryParser.parse(json, TxKind.TOPUP)
        assertEquals(2, r.size)
        assertEquals(-330L, r[0].cents)
        assertEquals(ms("2026-12-01T17:40:00Z"), r[1].at)
        assertEquals(2000L, r[1].cents)
        val wrapped = HistoryParser.parse("""{"Operations":[{"Date":"09/12/2026 12:15","Label":"X","Amount":"1,00"}]}""", TxKind.PAYMENT)
        assertEquals(-100L, wrapped[0].cents)
    }

    @Test fun emptyAnswerIsNotAnError() {
        assertTrue(HistoryParser.parse("", TxKind.PAYMENT).isEmpty())
        assertTrue(HistoryParser.parse("[]", TxKind.PAYMENT).isEmpty())
        assertTrue(HistoryParser.parse("<p>Aucune opération.</p>", TxKind.PAYMENT).isEmpty())
    }

    @Test fun unreadableOrExpiredThrows() {
        assertTrue(runCatching { HistoryParser.parse("<html><body><h1>Maintenance</h1></body></html>", TxKind.PAYMENT) }.exceptionOrNull() is IzlyException)
        val e = runCatching { HistoryParser.parse("SessionExpired", TxKind.PAYMENT) }.exceptionOrNull()
        assertTrue(e!!.message!!.contains("expir", ignoreCase = true))
        assertTrue(runCatching { HistoryParser.parse("""{"Code":141,"ErrorMessage":"Votre session a expiré"}""", TxKind.PAYMENT) }.exceptionOrNull() is IzlyException)
    }

    @Test fun mergeSortsNewestFirstDedupesAndCaps() {
        val a = Transaction(1000, "A", -100, null)
        val b = Transaction(3000, "B", 500, null)
        val c = Transaction(2000, "C", -200, null)
        assertEquals(listOf(b, c, a), HistoryParser.merge(listOf(listOf(a, c), listOf(b, a))))
        val many = (1..80).map { Transaction(it.toLong(), "T$it", -it.toLong(), null) }
        val m = HistoryParser.merge(listOf(many))
        assertEquals(50, m.size); assertEquals(80L, m.first().at)
    }

    // ---- cache ----
    @Test fun codecRoundTrip() {
        val items = listOf(Transaction(1L, "RU \"Mouffetard\" é", -330, "Succès"), Transaction(2L, "Recharge", 2000, null))
        assertEquals(items, HistoryCodec.decode(HistoryCodec.encode(items)))
        assertNull(HistoryCodec.decode(null))
        assertNull(HistoryCodec.decode("pas du json"))
        assertEquals(emptyList<Transaction>(), HistoryCodec.decode("[]"))
    }

    @Test fun storeIsPerAccountAndRemovable() {
        val prefs = MemPrefs()
        val store = HistoryStore(prefs)
        assertNull(store.get("a"))
        store.put("a", listOf(Transaction(5, "X", -100, null)), at = 42L)
        store.put("b", listOf(Transaction(6, "Y", 100, null)), at = 43L)
        assertEquals(CachedHistory(listOf(Transaction(5, "X", -100, null)), 42L), store.get("a"))
        assertEquals(43L, store.get("b")!!.fetchedAt)
        store.remove("a")
        assertNull(store.get("a")); assertNotNull(store.get("b"))
        // nothing but history keys in the file: no credentials
        assertTrue(prefs.all.keys.all { it.startsWith("items_") || it.startsWith("at_") })
    }

    // ---- session reuse ----
    @Test fun sessionFreshness() {
        assertFalse(IzlyClient.isSessionFresh(0, 1000))
        assertTrue(IzlyClient.isSessionFresh(1000, 1000 + 4 * 60_000))
        assertFalse(IzlyClient.isSessionFresh(1000, 1000 + 5 * 60_000))
        assertFalse(IzlyClient.isSessionFresh(5000, 1000)) // clock went backwards
    }

    private val loginHtml = """<form><input name="__RequestVerificationToken" type="hidden" value="T" /></form>"""
    private val png = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
    private fun MockWebServer.login() {
        enqueue(MockResponse().setBody(loginHtml).addHeader("Set-Cookie", "ASP.NET_SessionId=abc; Path=/"))
        enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/").addHeader("Set-Cookie", ".ASPXAUTH=auth; Path=/; HttpOnly"))
    }

    @Test fun historyAfterLoginMergesBothListsAndReadsBalance() {
        val s = MockWebServer(); s.login()
        s.enqueue(MockResponse().setBody(paymentsHtml))
        s.enqueue(MockResponse().setBody(topupsHtml))
        s.enqueue(MockResponse().setBody("""<p id="balance">+6,00 €</p>"""))
        s.start()
        val r = IzlyClient(s.url("").toString().trimEnd('/')).fetchHistory("me@x.fr", "123456")
        assertEquals(3, r.items.size)
        assertEquals(listOf("Paiement - RU Mouffetard", "Paiement - Cafétéria", "Rechargement - Carte bancaire"), r.items.map { it.label })
        assertEquals(600L, r.balance!!.cents)
        assertFalse(r.partial)
        val paths = (1..5).map { s.takeRequest() }.map { it.method + " " + it.path }
        assertEquals(listOf("GET /Home/Logon", "POST /Home/Logon", "GET /Home/GetPayments", "GET /Home/GetTopups", "GET /"), paths)
        assertEquals(5, s.requestCount)
        s.shutdown()
    }

    @Test fun historyReusesSessionOfQrSyncWithoutSecondLogin() {
        val s = MockWebServer(); s.login()
        s.enqueue(MockResponse().setBody("""<p id="balance">+8,20 €</p>"""))
        s.enqueue(MockResponse().setBody("<html>QR page</html>"))
        s.enqueue(MockResponse().setBody("""{"validityDate":"09/12/2026 11:09:30","images":["$png"]}"""))
        s.enqueue(MockResponse().setBody(paymentsHtml))
        s.enqueue(MockResponse().setBody(topupsHtml))
        s.enqueue(MockResponse().setBody("""<p id="balance">+8,20 €</p>"""))
        s.start()
        val c = IzlyClient(s.url("").toString().trimEnd('/'))
        c.fetchSession("me@x.fr", "123456")
        val h = c.fetchHistory("me@x.fr", "123456")
        assertEquals(3, h.items.size)
        val reqs = (1..s.requestCount).map { s.takeRequest() }
        assertEquals(1, reqs.count { it.method == "POST" && it.path == "/Home/Logon" })
        s.shutdown()
    }

    @Test fun oneListFailingGivesPartialResult() {
        val s = MockWebServer(); s.login()
        s.enqueue(MockResponse().setBody(paymentsHtml))
        s.enqueue(MockResponse().setBody("<html><h1>Maintenance</h1></html>"))
        s.enqueue(MockResponse().setBody("""<p id="balance">+6,00 €</p>"""))
        s.start()
        val r = IzlyClient(s.url("").toString().trimEnd('/')).fetchHistory("me@x.fr", "123456")
        assertTrue(r.partial); assertEquals(2, r.items.size)
        s.shutdown()
    }

    @Test fun bothListsUnreadableThrowsInsteadOfCrashing() {
        val s = MockWebServer(); s.login()
        s.enqueue(MockResponse().setBody("<html><h1>Maintenance</h1></html>"))
        s.enqueue(MockResponse().setBody("<html><h1>Maintenance</h1></html>"))
        s.start()
        val e = runCatching { IzlyClient(s.url("").toString().trimEnd('/')).fetchHistory("me@x.fr", "123456") }.exceptionOrNull()
        assertTrue(e is IzlyException)
        s.shutdown()
    }

    @Test fun historyBadCredentialsIsAuthException() {
        val s = MockWebServer()
        s.enqueue(MockResponse().setBody(loginHtml))
        s.enqueue(MockResponse().setBody(loginHtml)) // stays on Logon
        s.start()
        try {
            IzlyClient(s.url("").toString().trimEnd('/')).fetchHistory("me@x.fr", "000000")
            fail("expected IzlyAuthException")
        } catch (_: IzlyAuthException) {}
        s.shutdown()
    }

    @Test fun expiredReusedSessionRelogsInOnce() {
        val s = MockWebServer(); s.login()
        s.enqueue(MockResponse().setBody("""<p id="balance">+8,20 €</p>"""))
        s.enqueue(MockResponse().setBody("<html>QR page</html>"))
        s.enqueue(MockResponse().setBody("""{"validityDate":"09/12/2026 11:09:30","images":["$png"]}"""))
        s.enqueue(MockResponse().setBody("SessionExpired")) // GetPayments: session gone
        s.login()                                          // second login
        s.enqueue(MockResponse().setBody(paymentsHtml))
        s.enqueue(MockResponse().setBody(topupsHtml))
        s.enqueue(MockResponse().setBody("""<p id="balance">+8,20 €</p>"""))
        s.start()
        val c = IzlyClient(s.url("").toString().trimEnd('/'))
        c.fetchSession("me@x.fr", "123456")
        assertEquals(3, c.fetchHistory("me@x.fr", "123456").items.size)
        val reqs = (1..s.requestCount).map { s.takeRequest() }
        assertEquals(2, reqs.count { it.method == "POST" && it.path == "/Home/Logon" })
        s.shutdown()
    }
}

/** Minimal in-memory SharedPreferences for unit tests. */
class MemPrefs : SharedPreferences {
    private val m = HashMap<String, Any?>()
    override fun getAll(): MutableMap<String, *> = HashMap(m)
    override fun getString(k: String, d: String?) = (m[k] as? String) ?: d
    override fun getStringSet(k: String, d: MutableSet<String>?) = d
    override fun getInt(k: String, d: Int) = (m[k] as? Int) ?: d
    override fun getLong(k: String, d: Long) = (m[k] as? Long) ?: d
    override fun getFloat(k: String, d: Float) = (m[k] as? Float) ?: d
    override fun getBoolean(k: String, d: Boolean) = (m[k] as? Boolean) ?: d
    override fun contains(k: String) = m.containsKey(k)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val pending = HashMap<String, Any?>(); private val removed = HashSet<String>(); private var clear = false
        override fun putString(k: String, v: String?) = apply { pending[k] = v }
        override fun putStringSet(k: String, v: MutableSet<String>?) = apply { pending[k] = v }
        override fun putInt(k: String, v: Int) = apply { pending[k] = v }
        override fun putLong(k: String, v: Long) = apply { pending[k] = v }
        override fun putFloat(k: String, v: Float) = apply { pending[k] = v }
        override fun putBoolean(k: String, v: Boolean) = apply { pending[k] = v }
        override fun remove(k: String) = apply { removed.add(k) }
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            if (clear) m.clear()
            removed.forEach { m.remove(it) }
            m.putAll(pending)
        }
    }
}
