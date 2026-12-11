package fr.izly.qrhelper

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class RechargeTest {
    private val loginHtml = """<form><input name="__RequestVerificationToken" type="hidden" value="T" /></form>"""
    private fun MockWebServer.login() {
        enqueue(MockResponse().setBody(loginHtml).addHeader("Set-Cookie", "ASP.NET_SessionId=abc; Path=/; Secure"))
        enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/").addHeader("Set-Cookie", ".ASPXAUTH=authvalue; Path=/; HttpOnly; Secure"))
    }
    private fun base(s: MockWebServer) = s.url("").toString().trimEnd('/')

    // ---- URL building / policy ----
    @Test fun urlBuilding() {
        assertEquals("https://mon-espace.izly.fr/Home/Recharge", PortalPolicy.rechargeUrl("https://mon-espace.izly.fr"))
        assertEquals("https://mon-espace.izly.fr/Home/Recharge", PortalPolicy.rechargeUrl("https://mon-espace.izly.fr/"))
        assertEquals("https://mon-espace.izly.fr/", PortalPolicy.homeUrl("https://mon-espace.izly.fr"))
    }

    @Test fun onlyHttpsIsAllowed() {
        assertTrue(PortalPolicy.isAllowed("https://mon-espace.izly.fr/Home/Recharge"))
        assertTrue(PortalPolicy.isAllowed("https://acs.some-bank.example/3ds?x=1")) // 3-D Secure on any bank domain
        assertFalse(PortalPolicy.isAllowed("http://mon-espace.izly.fr/"))
        assertFalse(PortalPolicy.isAllowed("javascript:alert(1)"))
        assertFalse(PortalPolicy.isAllowed("intent://scan/#Intent;scheme=zxing;end"))
        assertFalse(PortalPolicy.isAllowed("file:///sdcard/x.html"))
        assertFalse(PortalPolicy.isAllowed("market://details?id=x"))
        assertFalse(PortalPolicy.isAllowed("about:blank"))
        assertFalse(PortalPolicy.isAllowed(""))
        assertFalse(PortalPolicy.isAllowed(null))
        assertTrue(PortalPolicy.isIgnorable("about:blank"))
    }

    // ---- cookies ----
    @Test fun setCookieString() {
        val c = PortalCookie(".ASPXAUTH", "abc", "/", secure = true, httpOnly = true, maxAgeSec = null)
        assertEquals(".ASPXAUTH=abc; Path=/; Secure; HttpOnly", c.toSetCookie())
        assertEquals("a=b; Path=/x; Max-Age=60", PortalCookie("a", "b", "/x", false, false, 60).toSetCookie())
        assertEquals("a=b; Path=/", PortalCookie("a", "b", "", false, false, null).toSetCookie())
    }

    @Test fun cookieConversionFromOkHttp() {
        val url = okhttp3.HttpUrl.Builder().scheme("https").host("mon-espace.izly.fr").build()
        val session = okhttp3.Cookie.parse(url, "ASP.NET_SessionId=abc; Path=/; HttpOnly; Secure")!!
        val persistent = okhttp3.Cookie.parse(url, "k=v; Path=/; Max-Age=120")!!
        val pc = PortalCookie.from(session, now = 1_000L)
        assertEquals("ASP.NET_SessionId", pc.name); assertTrue(pc.secure); assertTrue(pc.httpOnly); assertNull(pc.maxAgeSec)
        val pp = PortalCookie.from(persistent, now = System.currentTimeMillis())
        assertTrue(pp.maxAgeSec!! in 100L..120L)
    }

    // ---- session for the WebView ----
    @Test fun sessionCarriesAuthCookiesAndRechargePage() {
        val s = MockWebServer(); s.login()
        s.enqueue(MockResponse().setBody("<html>Recharger mon compte</html>")) // GET /Home/Recharge
        s.start()
        val ps = IzlyClient(base(s)).openPortalSession("me@x.fr", "123456")
        assertTrue(ps.rechargePageKnown)
        assertEquals(base(s) + "/Home/Recharge", ps.startUrl)
        assertEquals(base(s) + "/", ps.homeUrl)
        val names = ps.cookies.map { it.name }
        assertTrue(names.any { it.equals(".ASPXAUTH", ignoreCase = true) })
        assertTrue(names.contains("ASP.NET_SessionId"))
        assertTrue(ps.cookies.none { it.value.isEmpty() })
        assertEquals(3, s.requestCount)
        s.shutdown()
    }

    @Test fun unknownRechargePageFallsBackToHome() {
        val s = MockWebServer(); s.login()
        s.enqueue(MockResponse().setResponseCode(404))
        s.start()
        val ps = IzlyClient(base(s)).openPortalSession("me@x.fr", "123456")
        assertFalse(ps.rechargePageKnown)
        assertEquals(base(s) + "/", ps.startUrl)
        assertTrue(ps.cookies.isNotEmpty())
        s.shutdown()
    }

    @Test fun reusesFreshSessionWithoutSecondLogin() {
        val s = MockWebServer(); s.login()
        s.enqueue(MockResponse().setBody("""<p id="balance">+8,20 €</p>"""))
        s.enqueue(MockResponse().setBody("<html>QR page</html>"))
        s.enqueue(MockResponse().setBody("""{"validityDate":"09/12/2026 11:09:30","images":["AQID"]}"""))
        s.enqueue(MockResponse().setBody("<html>Recharger</html>"))
        s.start()
        val c = IzlyClient(base(s))
        c.fetchSession("me@x.fr", "123456")
        val ps = c.openPortalSession("me@x.fr", "123456")
        assertTrue(ps.rechargePageKnown)
        val reqs = (1..s.requestCount).map { s.takeRequest() }
        assertEquals(1, reqs.count { it.method == "POST" && it.path == "/Home/Logon" })
        s.shutdown()
    }

    @Test fun expiredReusedSessionLogsInAgain() {
        val s = MockWebServer(); s.login()
        s.enqueue(MockResponse().setBody("""<p id="balance">+8,20 €</p>"""))
        s.enqueue(MockResponse().setBody("<html>QR page</html>"))
        s.enqueue(MockResponse().setBody("""{"validityDate":"09/12/2026 11:09:30","images":["AQID"]}"""))
        s.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/Home/Logon")) // session gone
        s.enqueue(MockResponse().setBody(loginHtml))                                         // redirected Logon page
        s.login()
        s.enqueue(MockResponse().setBody("<html>Recharger</html>"))
        s.start()
        val c = IzlyClient(base(s))
        c.fetchSession("me@x.fr", "123456")
        val ps = c.openPortalSession("me@x.fr", "123456")
        assertTrue(ps.rechargePageKnown)
        val reqs = (1..s.requestCount).map { s.takeRequest() }
        assertEquals(2, reqs.count { it.method == "POST" && it.path == "/Home/Logon" })
        s.shutdown()
    }

    @Test fun wrongPinIsAuthException() {
        val s = MockWebServer()
        s.enqueue(MockResponse().setBody(loginHtml))
        s.enqueue(MockResponse().setBody(loginHtml)) // stays on Logon
        s.start()
        try {
            IzlyClient(base(s)).openPortalSession("me@x.fr", "000000")
            fail("expected IzlyAuthException")
        } catch (_: IzlyAuthException) {}
        s.shutdown()
    }
}
