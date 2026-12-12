package pk.nisar.solarmaster.ui

import android.annotation.SuppressLint
import android.net.http.SslError
import android.os.Build
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.TlsPins
import pk.nisar.solarmaster.core.WebViewRules
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.WebSession

/**
 * The live page of the owner's own server inside the app: live table, charts, heavy load, 30-minute and 1-hour views.
 * It signs in with this phone's saved link (read-only token), so no passcode is typed. It can only read; it never switches anything.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ServerWebScreen() {
    var session by remember { mutableStateOf<WebSession?>(null) }
    var loading by remember { mutableStateOf(true) }
    var nonce by remember { mutableIntStateOf(0) }
    val linked = DeviceLinkRepository.configured
    LaunchedEffect(nonce, linked) {
        if (!linked) { loading = false; return@LaunchedEffect }
        loading = true
        session = withContext(Dispatchers.IO) { DeviceLinkRepository.webSession() }
        loading = false
    }
    Column(Modifier.fillMaxSize()) {
        val s = session
        when {
            !linked -> Column(Modifier.padding(24.dp)) {
                Text("Not linked to your server yet", color = C.text, fontSize = T.body)
                Text("Open Settings, then Phones, and link this phone once. After that this tab opens by itself.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
            }
            loading -> Text("Opening your server\u2026", color = C.dim, fontSize = T.body, modifier = Modifier.padding(24.dp))
            s == null -> Column(Modifier.padding(24.dp)) {
                Text("Server not reachable", color = C.warn, fontSize = T.body)
                Text("Check that the server is running and this phone has internet.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
                Pill("Try again", C.accent, Modifier.padding(top = 10.dp)) { nonce++ }
            }
            else -> AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.setSupportZoom(true)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                            !WebViewRules.staysOnHost(request.url.toString(), s.origin)
                        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                            val pin = try {
                                if (Build.VERSION.SDK_INT >= 29) error.certificate.x509Certificate?.let { TlsPins.of(it) } else null
                            } catch (_: Exception) { null }
                            if (WebViewRules.acceptCertificate(error.url, s.origin, pin, s.pins)) handler.proceed() else handler.cancel()
                        }
                    }
                    loadUrl(WebViewRules.pageUrl(s.origin, s.token))
                }
            })
        }
    }
}
