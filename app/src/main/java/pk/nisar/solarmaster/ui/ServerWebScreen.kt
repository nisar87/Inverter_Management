package pk.nisar.solarmaster.ui

import android.annotation.SuppressLint
import android.net.http.SslError
import android.os.Build
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import pk.nisar.solarmaster.core.ServerUrl
import pk.nisar.solarmaster.data.Store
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
    val ver by Store.version.collectAsState()
    val linked = remember(ver) { DeviceLinkRepository.configured }
    LaunchedEffect(nonce, linked) {
        if (!linked) { loading = false; return@LaunchedEffect }
        loading = true
        session = withContext(Dispatchers.IO) { DeviceLinkRepository.webSession() }
        loading = false
    }
    Column(Modifier.fillMaxSize()) {
        val s = session
        when {
            !linked -> LinkThisPhone()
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

/** First time only: three plain steps, one big button. The long link and fingerprint check live in JoinInstallation. */
@Composable
private fun LinkThisPhone() {
    val ctx = LocalContext.current
    val incoming by DeviceLinkRepository.incomingPairing.collectAsState()
    var addr by remember { mutableStateOf(Store.s("server_url", "").ifBlank { DeviceLinkRepository.defaultServer }) }
    var problem by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text("Connect to your server", color = C.text, fontSize = T.title, fontWeight = FontWeight.Bold)
        Text("Do this one time. After that, this tab opens by itself. No passcode.", color = C.dim, fontSize = T.body, modifier = Modifier.padding(top = 4.dp, bottom = 16.dp))
        if (incoming == null) {
            StepRow("1", "Open your server page", "Type your server address once, then tap the button. Sign in there with your passcode.")
            OutlinedTextField(value = addr, onValueChange = { addr = it.take(200); problem = null }, label = { Text("Server address") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
            Button(modifier = Modifier.fillMaxWidth().height(52.dp), onClick = {
                val origin = ServerUrl.normalize(addr)
                if (origin == null) problem = "That address does not look right. It starts with https://"
                else {
                    Store.set("server_url", origin)
                    runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(origin)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { problem = "Could not open the browser." }
                }
            }) { Text("Open my server page") }
            problem?.let { Text(it, color = C.warn, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp)) }
            StepRow("2", "Tap Make link", "On that page, find \"Add a phone\" and tap Make link.")
            StepRow("3", "Tap Open in Solar Master app", "The app opens here. Check the fingerprint and tap Join.")
            Text("If the app does not open by itself, copy the link and paste it below.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 12.dp))
        } else {
            Text("Your server sent a link. Check the fingerprint, then tap Join.", color = C.text, fontSize = T.body)
        }
        JoinInstallation()
    }
}

@Composable
private fun StepRow(n: String, head: String, body: String) {
    Row(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Text(n, color = C.accent, fontSize = T.title, fontWeight = FontWeight.Bold, modifier = Modifier.width(28.dp))
        Column { Text(head, color = C.text, fontSize = T.body, fontWeight = FontWeight.SemiBold); Text(body, color = C.dim, fontSize = T.cap) }
    }
}
