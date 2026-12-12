package pk.nisar.solarmaster.core

/** Rules for the Server tab (the live page inside the app). Pure, so they can be tested without a phone. */
object WebViewRules {
    private val TOKEN = Regex("^[a-f0-9]{48}$")
    fun validToken(t: String?): Boolean = t != null && TOKEN.matches(t)

    /** The page reads the token from the part after # (never sent to the server in the address) and then removes it. */
    fun pageUrl(origin: String, token: String): String = "${origin.trimEnd('/')}/#ro=$token"

    /** The view stays on the paired host: anything else is refused. */
    fun staysOnHost(url: String?, origin: String): Boolean {
        if (url == null) return false
        val o = origin.trimEnd('/')
        return url == o || url.startsWith("$o/") || url.startsWith("$o?")
    }

    /** A certificate error is accepted only when the host key is one this phone is pinned to, for the paired host. */
    fun acceptCertificate(errorUrl: String?, origin: String, certPin: String?, pins: List<String>): Boolean =
        certPin != null && pins.isNotEmpty() && certPin in pins && staysOnHost(errorUrl, origin)
}
