@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object C {
    val bg = Color(0xFF0A0F1E)
    val card = Color(0xFF131A2E)
    val card2 = Color(0xFF1A2340)
    val line = Color(0xFF263154)
    val text = Color(0xFFEAF0FF)
    val dim = Color(0xFF8C97B8)
    val solar = Color(0xFFFFC542)
    val grid = Color(0xFF5B8DEF)
    val batt = Color(0xFF3DDC97)
    val load = Color(0xFFFF7A9A)
    val danger = Color(0xFFFF5470)
    val warn = Color(0xFFFFA23A)
    val accent = Color(0xFF7C5CFF)
}

private val scheme = darkColorScheme(
    primary = C.accent, onPrimary = Color.White, secondary = C.batt, tertiary = C.solar,
    background = C.bg, surface = C.card, surfaceVariant = C.card2, onBackground = C.text,
    onSurface = C.text, onSurfaceVariant = C.dim, outline = C.line, error = C.danger,
    surfaceContainer = C.card, surfaceContainerHigh = C.card2, surfaceContainerHighest = C.card2,
    surfaceContainerLow = C.card
)

@Composable
fun SolarTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme, content = content)

fun Double.f0(): String = "%.0f".format(this)
fun Double.f1(): String = "%.1f".format(this)
fun Double.f2(): String = "%.2f".format(this)

@Composable
fun GCard(modifier: Modifier = Modifier, glow: Color? = null, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    val brush = Brush.linearGradient(listOf(if (glow != null) blend(C.card, glow, 0.18f) else C.card2, C.card))
    Column(
        modifier.clip(shape).background(brush).border(BorderStroke(1.dp, (glow ?: C.line).copy(alpha = if (glow != null) 0.45f else 1f)), shape)
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(16.dp),
        content = content
    )
}

private fun blend(a: Color, b: Color, t: Float) = Color(
    a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t, 1f
)

@Composable
fun Screen(title: String, subtitle: String? = null, action: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = C.text, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                if (subtitle != null) Text(subtitle, color = C.dim, fontSize = 13.sp)
            }
            action?.invoke()
        }
        content()
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
fun Section(text: String) =
    Text(text.uppercase(), color = C.dim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 18.dp, bottom = 8.dp, start = 4.dp))

@Composable
fun Stat(label: String, value: String, color: Color = C.text, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, color = C.dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, color = color, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
fun Pill(text: String, color: Color, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        modifier = modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.15f))
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 12.dp, vertical = 6.dp))
}

@Composable
fun RowItem(label: String, value: String, sub: String? = null, onClick: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
        .padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = C.text, fontSize = 15.sp)
            if (sub != null) Text(sub, color = C.dim, fontSize = 12.sp)
        }
        Spacer(Modifier.width(12.dp))
        Text(value, color = if (onClick != null) Color(0xFFB3A2FF) else C.dim,
            fontSize = 15.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun SwitchItem(label: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = C.text, fontSize = 15.sp)
            if (sub != null) Text(sub, color = C.dim, fontSize = 12.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun EditDialog(
    title: String, initial: String, hint: String? = null, keyboard: KeyboardType = KeyboardType.Text,
    onDismiss: () -> Unit, onSave: (String) -> Unit
) {
    var v by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                if (hint != null) Text(hint, color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(bottom = 10.dp))
                OutlinedTextField(value = v, onValueChange = { v = it }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = keyboard))
            }
        },
        confirmButton = { TextButton(onClick = { onSave(v.trim()) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun ChoiceDialog(title: String, options: List<String>, current: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                options.forEach { o ->
                    val sel = o == current || (o.toDoubleOrNull() != null && o.toDoubleOrNull() == current.toDoubleOrNull())
                    Text(o, color = if (sel) C.batt else C.text, fontSize = 16.sp,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.fillMaxWidth().clickable { onPick(o) }.padding(vertical = 12.dp, horizontal = 4.dp))
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
