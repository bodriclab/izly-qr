package fr.izly.qrhelper

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.TimeZone

class QrPolicyTest {
    private val min = 60_000L

    @Test fun parsesParisSummerTime() {
        // CEST = UTC+2 : 15/07/2026 12:00:00 Paris = 10:00:00Z
        assertEquals(java.time.Instant.parse("2026-07-15T10:00:00Z").toEpochMilli(), QrPolicy.parseValidity("15/07/2026 12:00:00"))
    }

    @Test fun parsesParisWinterTime() {
        // CET = UTC+1 : 09/12/2026 11:09:30 Paris = 10:09:30Z
        assertEquals(java.time.Instant.parse("2026-12-09T10:09:30Z").toEpochMilli(), QrPolicyParse("09/12/2026 11:09:30"))
    }

    private fun QrPolicyParse(s: String) = QrPolicy.parseValidity(s)

    @Test fun parsingIgnoresDeviceTimeZone() {
        val saved = TimeZone.getDefault()
        try {
            val expected = java.time.Instant.parse("2026-12-09T10:09:30Z").toEpochMilli()
            for (id in listOf("UTC", "America/New_York", "Asia/Tokyo")) {
                TimeZone.setDefault(TimeZone.getTimeZone(id))
                assertEquals(id, expected, QrPolicy.parseValidity("09/12/2026 11:09:30"))
            }
        } finally { TimeZone.setDefault(saved) }
    }

    @Test fun parsesWithoutSecondsAndTrims() {
        assertEquals(java.time.Instant.parse("2026-11-05T11:00:00Z").toEpochMilli(), QrPolicy.parseValidity(" 05/11/2026 12:00 "))
    }

    @Test fun rejectsGarbage() {
        assertNull(QrPolicy.parseValidity(null))
        assertNull(QrPolicy.parseValidity(""))
        assertNull(QrPolicy.parseValidity("demain"))
        assertNull(QrPolicy.parseValidity("2026-12-09 11:09:30"))
        assertNull(QrPolicy.parseValidity("31/02/2026 11:09:30"))
        assertNull(QrPolicy.parseValidity("09/12/2026 11:09:30 extra"))
    }

    @Test fun tapShowsOnlyIfMoreThanOneMinuteLeft() {
        val now = 1_000_000L
        assertTrue(QrPolicy.canShow(now + 61 * 1000, now))
        assertFalse(QrPolicy.canShow(now + min, now))        // exactly 60 s → regenerate
        assertFalse(QrPolicy.canShow(now + 30 * 1000, now))
        assertFalse(QrPolicy.canShow(now - 1, now))          // expired
        assertFalse(QrPolicy.canShow(null, now))             // no cache
    }

    @Test fun prefetchWhenNothingCachedOrAlmostExpired() {
        val now = 10_000_000L
        assertTrue(QrPolicy.shouldPrefetch(null, null, false, now))
        assertTrue(QrPolicy.shouldPrefetch(now + 2 * min, null, false, now))   // exactly 2 min → refresh
        assertTrue(QrPolicy.shouldPrefetch(now - 5, null, false, now))         // expired
        assertFalse(QrPolicy.shouldPrefetch(now + 2 * min + 1, null, false, now)) // still >2 min
    }

    @Test fun prefetchRateLimitedToOncePerFiveMinutes() {
        val now = 10_000_000L
        assertFalse(QrPolicy.shouldPrefetch(null, now - 4 * min, false, now))
        assertFalse(QrPolicy.shouldPrefetch(null, now - 5 * min + 1, false, now))
        assertTrue(QrPolicy.shouldPrefetch(null, now - 5 * min, false, now))
        assertTrue(QrPolicy.shouldPrefetch(null, now - 60 * min, false, now))
        // clock moved backwards: must not block forever
        assertTrue(QrPolicy.shouldPrefetch(null, now + 60 * min, false, now))
    }

    @Test fun prefetchNeverForLockedOutAccounts() {
        val now = 10_000_000L
        assertFalse(QrPolicy.shouldPrefetch(null, null, true, now))
        assertFalse(QrPolicy.shouldPrefetch(null, now - 60 * min, true, now))
    }

    private val loginHtml = """<form><input name="__RequestVerificationToken" type="hidden" value="T" /></form>"""
    private val png = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))

    @Test fun sessionUsesSingleLoginForBalanceAndQr() {
        val s = MockWebServer()
        s.enqueue(MockResponse().setBody(loginHtml).addHeader("Set-Cookie", "ASP.NET_SessionId=abc; Path=/"))
        s.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/").addHeader("Set-Cookie", ".ASPXAUTH=auth; Path=/; HttpOnly"))
        s.enqueue(MockResponse().setBody("""<p id="balance">+8,20 €</p>"""))
        s.enqueue(MockResponse().setBody("<html>QR page</html>"))
        s.enqueue(MockResponse().setBody("""{"validityDate":"09/12/2026 11:09:30","images":["$png"]}"""))
        s.start()
        val r = IzlyClient(s.url("").toString().trimEnd('/')).fetchSession("me@x.fr", "123456")
        assertEquals(820L, r.balance!!.cents)
        assertArrayEquals(byteArrayOf(1, 2, 3), r.qr!!.imageBytes)
        assertEquals("09/12/2026 11:09:30", r.qr!!.expiry)
        assertNull(r.balanceError); assertNull(r.qrError)
        val paths = (1..5).map { s.takeRequest() }.map { it.method + " " + it.path }
        assertEquals(1, paths.count { it == "POST /Home/Logon" })
        assertEquals(5, s.requestCount)
        s.shutdown()
    }

    @Test fun sessionKeepsQrWhenBalanceFails() {
        val s = MockWebServer()
        s.enqueue(MockResponse().setBody(loginHtml))
        s.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/").addHeader("Set-Cookie", ".ASPXAUTH=auth; Path=/; HttpOnly"))
        s.enqueue(MockResponse().setBody("<html>no balance here</html>"))
        s.enqueue(MockResponse().setBody("<html>QR page</html>"))
        s.enqueue(MockResponse().setBody("""{"validityDate":"09/12/2026 11:09:30","images":["$png"]}"""))
        s.start()
        val r = IzlyClient(s.url("").toString().trimEnd('/')).fetchSession("me@x.fr", "123456")
        assertNull(r.balance); assertNotNull(r.balanceError); assertNotNull(r.qr)
        s.shutdown()
    }

    @Test fun sessionBadCredentialsIsAuthException() {
        val s = MockWebServer()
        s.enqueue(MockResponse().setBody(loginHtml))
        s.enqueue(MockResponse().setBody(loginHtml)) // stays on Logon
        s.start()
        try {
            IzlyClient(s.url("").toString().trimEnd('/')).fetchSession("me@x.fr", "000000")
            fail("expected IzlyAuthException")
        } catch (_: IzlyAuthException) {}
        s.shutdown()
    }
    // v1.6: showing a QR no longer consumes it, so repeated taps keep deciding "show" while > 60 s remain.
    @Test fun sameQrIsReusableOnRepeatedTapsUntilUnderOneMinute() {
        val until = 100_000_000L
        for (elapsed in listOf(0L, 30_000L, 3 * min)) {
            assertTrue(QrPolicy.canShow(until, until - 10 * min + elapsed))
        }
        assertTrue(QrPolicy.canShow(until, until - min - 1))
        assertFalse(QrPolicy.canShow(until, until - min))     // exactly 60 s left → regenerate
        assertFalse(QrPolicy.canShow(until, until + 1))       // expired → regenerate
    }

    // Prefetch still refreshes only when the reusable QR has <= 2 min left.
    @Test fun prefetchKeepsReusableQrWhileOverTwoMinutesLeft() {
        val now = 10_000_000L
        assertFalse(QrPolicy.shouldPrefetch(now + 5 * min, null, false, now))
        assertTrue(QrPolicy.shouldPrefetch(now + 90_000L, null, false, now))
    }
}
