package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.WebViewRules

class WebViewRulesTest {
    private val origin = "https://136.115.237.250:8443"
    private val tok = "a".repeat(48)

    @Test fun tokenMustBe48LowercaseHex() {
        assertTrue(WebViewRules.validToken(tok))
        assertFalse(WebViewRules.validToken(null))
        assertFalse(WebViewRules.validToken("a".repeat(47)))
        assertFalse(WebViewRules.validToken("A".repeat(48)))
        assertFalse(WebViewRules.validToken("../" + "a".repeat(45)))
    }

    @Test fun tokenGoesAfterTheHashSoItIsNotSentInTheAddress() {
        assertEquals("$origin/#ro=$tok", WebViewRules.pageUrl(origin, tok))
        assertEquals("$origin/#ro=$tok", WebViewRules.pageUrl("$origin/", tok))
    }

    @Test fun viewStaysOnThePairedHost() {
        assertTrue(WebViewRules.staysOnHost("$origin/", origin))
        assertTrue(WebViewRules.staysOnHost("$origin/api/status", origin))
        assertFalse(WebViewRules.staysOnHost("https://136.115.237.250:8444/", origin))
        assertFalse(WebViewRules.staysOnHost("https://136.115.237.250:8443.evil.example/", origin))
        assertFalse(WebViewRules.staysOnHost("http://136.115.237.250:8443/", origin))
        assertFalse(WebViewRules.staysOnHost(null, origin))
    }

    @Test fun certificateAcceptedOnlyForPinnedKeyOnPairedHost() {
        val pins = listOf("sha256/" + "A".repeat(43) + "=")
        assertTrue(WebViewRules.acceptCertificate("$origin/", origin, pins[0], pins))
        assertFalse(WebViewRules.acceptCertificate("$origin/", origin, "sha256/" + "B".repeat(43) + "=", pins))
        assertFalse(WebViewRules.acceptCertificate("$origin/", origin, null, pins))
        assertFalse(WebViewRules.acceptCertificate("$origin/", origin, pins[0], emptyList()))
        assertFalse(WebViewRules.acceptCertificate("https://other.example/", origin, pins[0], pins))
    }
}
