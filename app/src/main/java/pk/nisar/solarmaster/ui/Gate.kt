@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.Biometric
import pk.nisar.solarmaster.core.PinGuard
import pk.nisar.solarmaster.data.Store

/**
 * Asks for the passcode (or fingerprint) before [action] runs. With fresh = true the 30-minute unlock is ignored,
 * which is used for sensitive steps: changing the passcode, switching automation on or live, and restoring a backup.
 */
@Composable
fun rememberGate(): (fresh: Boolean, action: () -> Unit) -> Unit {
    val ctx = LocalContext.current
    var ask by remember { mutableStateOf<(() -> Unit)?>(null) }

    ask?.let { req ->
        var pin by remember { mutableStateOf("") }
        var err by remember { mutableStateOf<String?>(null) }
        val creating = Store.pin.isEmpty()
        val wait = PinGuard.waitLeft()
        AlertDialog(onDismissRequest = { ask = null },
            title = { Text(if (creating) "Create a passcode" else "Enter passcode") },
            text = {
                Column {
                    Text(if (creating) "This passcode protects inverter changes and sensitive settings." else "Needed for this step.", color = C.dim, fontSize = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(8) }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                    if (wait > 0) Text("Too many wrong tries. Wait ${(wait / 1000 + 59) / 60} min.", color = C.danger, fontSize = 13.sp)
                    err?.let { Text(it, color = C.danger, fontSize = 13.sp) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (creating) {
                        if (pin.length < 4) err = "Use at least 4 digits" else { Store.pin = pin; Lock.unlock(); ask = null; req() }
                    } else if (PinGuard.waitLeft() > 0) err = "Locked for now"
                    else if (pin == Store.pin) { PinGuard.succeeded(); Lock.unlock(); ask = null; req() }
                    else { PinGuard.failed(); err = "Wrong passcode" }
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { ask = null }) { Text("Cancel") } })
    }

    return remember {
        { fresh: Boolean, action: () -> Unit ->
            when {
                !fresh && Lock.open -> action()
                Store.pin.isNotEmpty() && Store.b("use_bio", false) && Biometric.available(ctx) ->
                    Biometric.prompt(ctx, onOk = { Lock.unlock(); action() }, onFail = { ask = action })
                else -> ask = action
            }
        }
    }
}
