package fr.izly.qrhelper

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class IzlyClientTest {
    private val loginHtml = """
        <form action="/Home/Logon" method="post">
          <input name="__RequestVerificationToken" type="hidden" value="TOK123" />
          <input id="ReturnUrl" name="ReturnUrl" type="hidden" value="" />
          <input id="Username" name="Username" type="text" />
          <input id="Password" name="Password" type="password" />
        </form>
    """.trimIndent()
    private val png = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))

    @Test fun extractsToken() {
        assertEquals("TOK123", IzlyClient.extractToken(loginHtml))
        assertEquals("X", IzlyClient.extractToken("""<input type="hidden" value="X" name="__RequestVerificationToken">"""))
        assertNull(IzlyClient.extractToken("<html></html>"))
    }

    @Test fun loginFormIncludesBothUsernameCasings() {
        val body = IzlyClient.buildLoginForm("TOK", "me@x.fr", "123456")
        val buffer = okio.Buffer()
        body.writeTo(buffer)
        val encoded = buffer.readUtf8()
        assertTrue(encoded.contains("__RequestVerificationToken=TOK"))
        assertTrue(encoded.contains("ReturnUrl="))
        assertTrue(encoded.contains("Username=me%40x.fr"))
        assertTrue(encoded.contains("UserName=me%40x.fr"))
        assertTrue(encoded.contains("Password=123456"))
    }

    @Test fun lenientParsesLeadingDotAspxAuth() {
        val url = "https://mon-espace.izly.fr/Home/Logon".toHttpUrl()
        // Cookie.parse is often picky; our lenient parser must accept .ASPXAUTH
        val c = IzlyClient.parseSetCookieLenient(
            url,
            ".ASPXAUTH=authvalue123; path=/; HttpOnly; secure"
        )
        assertNotNull(c)
        assertEquals(".ASPXAUTH", c!!.name)
        assertEquals("authvalue123", c.value)
        assertTrue(c.httpOnly)
        assertTrue(c.secure)
    }

    @Test fun fullFlow() {
        val s = MockWebServer()
        // 1) GET Logon
        s.enqueue(
            MockResponse().setBody(loginHtml)
                .addHeader("Set-Cookie", "ASP.NET_SessionId=abc; Path=/")
                .addHeader("Set-Cookie", "__RequestVerificationToken=cookieTok; Path=/; HttpOnly")
        )
        // 2) POST Logon → 302 + .ASPXAUTH (no follow)
        s.enqueue(
            MockResponse().setResponseCode(302)
                .addHeader("Location", "/")
                .addHeader("Set-Cookie", ".ASPXAUTH=authvalue123; Path=/; HttpOnly")
        )
        // 3) GET GenerateQRCode warm-up
        s.enqueue(MockResponse().setBody("<html>Generate QR</html>"))
        // 4) POST CreateQrCodeImg
        s.enqueue(MockResponse().setBody("""{"validityDate":"05/11/2026 12:00","images":["$png"]}"""))
        s.start()

        val client = IzlyClient(s.url("").toString().trimEnd('/'))
        val r = client.generateQr("me@x.fr", "123456")
        assertArrayEquals(byteArrayOf(1, 2, 3), r.imageBytes)
        assertEquals("05/11/2026 12:00", r.expiry)
        assertTrue(client.cookieNames().any { it.equals(".ASPXAUTH", ignoreCase = true) })

        s.takeRequest() // GET Logon
        val post = s.takeRequest()
        assertEquals("POST", post.method)
        val body = post.body.readUtf8()
        assertTrue(body.contains("__RequestVerificationToken=TOK123"))
        assertTrue(body.contains("ReturnUrl="))
        assertTrue(body.contains("Username=me%40x.fr"))
        assertTrue(body.contains("UserName=me%40x.fr"))
        assertTrue(body.contains("Password=123456"))
        assertTrue(post.getHeader("Cookie")!!.contains("ASP.NET_SessionId=abc"))

        val warm = s.takeRequest()
        assertTrue(warm.path!!.contains("GenerateQRCode"))
        assertEquals("GET", warm.method)
        assertTrue(warm.getHeader("Cookie")!!.contains(".ASPXAUTH=authvalue123"))

        val qr = s.takeRequest()
        assertTrue(qr.path!!.contains("CreateQrCodeImg"))
        assertEquals("numberOfQrCodes=1", qr.body.readUtf8())
        assertTrue(qr.getHeader("Cookie")!!.contains(".ASPXAUTH=authvalue123"))
        s.shutdown()
    }

    @Test fun badPinStaysOnLogon() {
        val s = MockWebServer()
        s.enqueue(MockResponse().setBody(loginHtml))
        s.enqueue(MockResponse().setBody(loginHtml)) // HTTP 200 still on Logon
        s.start()
        val e = runCatching { IzlyClient(s.url("").toString().trimEnd('/')).generateQr("u", "000000") }.exceptionOrNull()
        assertEquals("Identifiant ou code secret incorrect.", e?.message)
        s.shutdown()
    }

    @Test fun redirectWithoutAuthCookieFails() {
        val s = MockWebServer()
        s.enqueue(MockResponse().setBody(loginHtml))
        s.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/"))
        s.start()
        val e = runCatching { IzlyClient(s.url("").toString().trimEnd('/')).generateQr("u", "123456") }.exceptionOrNull()
        assertTrue(e?.message!!.contains("cookie de session manquant"))
        s.shutdown()
    }

    @Test fun sessionExpired500IsActionable() {
        val msg = IzlyClient.parseServerError(
            """{"Code":141,"ErrorMessage":"Votre session a expiré","Title":"L'opération ne peut pas aboutir"}""",
            500,
            stage = "QR"
        )
        assertTrue(msg.contains("connexion n'a pas tenu") || msg.contains("session"))
        assertTrue(msg.contains("141") || msg.contains(".ASPXAUTH"))
        assertFalse(msg.contains("indisponible"))
    }

    @Test fun createQrCodeImgSessionExpiredThrowsClearMessage() {
        val s = MockWebServer()
        s.enqueue(
            MockResponse().setBody(loginHtml)
                .addHeader("Set-Cookie", "ASP.NET_SessionId=abc; Path=/")
        )
        s.enqueue(
            MockResponse().setResponseCode(302)
                .addHeader("Location", "/")
                .addHeader("Set-Cookie", ".ASPXAUTH=authvalue123; Path=/; HttpOnly")
        )
        s.enqueue(MockResponse().setBody("<html>Generate QR</html>"))
        s.enqueue(
            MockResponse().setResponseCode(500).setBody(
                """{"Code":141,"ErrorMessage":"Votre session a expiré","Title":"L'opération ne peut pas aboutir"}"""
            )
        )
        s.start()
        val e = runCatching {
            IzlyClient(s.url("").toString().trimEnd('/')).generateQr("me@x.fr", "123456")
        }.exceptionOrNull()
        assertNotNull(e)
        assertTrue(e is IzlyException)
        assertTrue(e!!.message!!.contains("connexion n'a pas tenu") || e.message!!.contains("141"))
        s.shutdown()
    }

    @Test fun parseQrReadsModernShape() {
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
        val r = IzlyClient.parseQr("""{"validityDate":"demain","images":["$png"]}""")
        assertEquals("demain", r.expiry)
        assertTrue(r.imageBytes.isNotEmpty())
    }

    @Test fun parseQrReadsExpiration() {
        val png = java.util.Base64.getEncoder().encodeToString(byteArrayOf(9))
        val r = IzlyClient.parseQr("""[{"Src":"data:image/png;base64,$png","ExpirationDate":"demain"}]""")
        assertEquals("demain", r.expiry)
        assertArrayEquals(byteArrayOf(9), r.imageBytes)
    }

    @Test fun parsesBalanceVariants() {
        assertEquals(820L, IzlyClient.parseBalance("""<p id="balance" class="balance-text">\n   +8,20 €\n</p><span class="balance-heading-date">Au 01/01/2026 à 12:00</span>""")!!.cents)
        assertEquals(820L, IzlyClient.parseBalance("""<div id="balance"><span class="sign">+</span><span>8,20</span>&nbsp;&euro;</div>""")!!.cents)
        assertEquals(-150L, IzlyClient.parseBalance("""<span id='balance'>-1,50 €</span>""")!!.cents)
        assertEquals(123456L, IzlyClient.parseBalance("""<span id="balance">+1&#160;234,56 €</span>""")!!.cents)
        assertEquals(1234L, IzlyClient.parseBalance("""<span class="balance-amount">12,34 €</span>""")!!.cents)
        assertNull(IzlyClient.parseBalance("""<span class="balance-heading-date">Au 10/11/2026</span>"""))
        assertNull(IzlyClient.parseBalance("<html>rien</html>"))
        assertEquals("8,20 €", BalanceStore.formatEuros(820))
        assertEquals("-1,50 €", BalanceStore.formatEuros(-150))
        assertEquals("1\u202F234,56 €", BalanceStore.formatEuros(123456))
        assertEquals("il y a 2 h", BalanceStore.relative(0, 2 * 3600_000L + 5))
    }

    @Test fun balanceFlow() {
        val s = MockWebServer()
        s.enqueue(MockResponse().setBody(loginHtml).addHeader("Set-Cookie", "ASP.NET_SessionId=abc; Path=/"))
        s.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/")
            .addHeader("Set-Cookie", ".ASPXAUTH=authvalue123; Path=/; HttpOnly"))
        s.enqueue(MockResponse().setBody("""<html><h2>Solde</h2><p id="balance">+8,20 €</p></html>"""))
        s.start()
        val r = IzlyClient(s.url("").toString().trimEnd('/')).fetchBalance("me@x.fr", "123456")
        assertEquals(820L, r.cents)
        s.takeRequest(); s.takeRequest()
        val home = s.takeRequest()
        assertEquals("/", home.path)
        assertTrue(home.getHeader("Cookie").orEmpty().contains(".ASPXAUTH=authvalue123"))
        s.shutdown()
    }

    @Test fun balanceBadCredentialsIsAuthException() {
        val s = MockWebServer()
        s.enqueue(MockResponse().setBody(loginHtml))
        s.enqueue(MockResponse().setBody(loginHtml)) // stays on Logon (200)
        s.start()
        try {
            IzlyClient(s.url("").toString().trimEnd('/')).fetchBalance("me@x.fr", "123456")
            fail("expected IzlyAuthException")
        } catch (_: IzlyAuthException) {}
        s.shutdown()
    }
}
