@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import pk.nisar.solarmaster.R

/**
 * Colours. Each one keeps one meaning everywhere: charts, icons, notifications and the widget.
 * Two palettes: a deep navy and jade night theme, and a warm off-white and forest day theme. [dark] follows the phone.
 */
object C {
    @Volatile var dark = true
    private class Pal(val bg: Color, val bgTop: Color, val sheet: Color, val card: Color, val card2: Color, val line: Color, val glass: Color,
                      val text: Color, val dim: Color, val solar: Color, val grid: Color, val batt: Color, val load: Color,
                      val danger: Color, val warn: Color, val accent: Color, val accentSoft: Color)
    // Midnight/jade/champagne: a distinct dark counterpart to the warm light palette.
    private val night = Pal(Color(0xFF0A121C), Color(0xFF10212A), Color(0xFF14242D), Color(0xFF14242D), Color(0xFF1B3039), Color(0x24D5E7E1), Color(0x0FFFFFFF),
        Color(0xFFF0F6F3), Color(0xFFA8BDB8), Color(0xFFF4C775), Color(0xFF8CAFF5), Color(0xFF63D9AA), Color(0xFFF593AD),
        Color(0xFFFF899B), Color(0xFFFFBC72), Color(0xFF087A59), Color(0xFF79E1B2))
    private val day = Pal(Color(0xFFF7F4EC), Color(0xFFFFFDF7), Color(0xFFFFFFFF), Color(0xFFFFFFFF), Color(0xFFEFEADC), Color(0x1F10271C), Color(0xB3FFFFFF),
        Color(0xFF13271D), Color(0xFF52625A), Color(0xFF875800), Color(0xFF2B5CC8), Color(0xFF096D47), Color(0xFFB3254F),
        Color(0xFFB91D36), Color(0xFF8D4D00), Color(0xFF0E7C57), Color(0xFF0B6B49))
    private val p: Pal get() = if (dark) night else day
    val bg get() = p.bg
    val bgTop get() = p.bgTop
    val sheet get() = p.sheet
    val card get() = p.card
    val card2 get() = p.card2
    val line get() = p.line
    val glass get() = p.glass
    val text get() = p.text
    val dim get() = p.dim
    val solar get() = p.solar
    val grid get() = p.grid
    val batt get() = p.batt
    val load get() = p.load
    val danger get() = p.danger
    val warn get() = p.warn
    val accent get() = p.accent
    val accentSoft get() = p.accentSoft
    /** Text on top of the accent colour. */
    val onAccent get() = Color.White
}

/** The one font family, bundled with the app, with equal-width digits so numbers do not jump. */
val Inter = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal), Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold), Font(R.font.inter_bold, FontWeight.Bold)
)

/** Four sizes only. */
object T {
    val head = 34.sp
    val title = 20.sp
    val body = 15.sp
    val cap = 12.sp
}

private fun scheme() = (if (C.dark) darkColorScheme() else lightColorScheme()).copy(
    // Material text and outlined controls use a high-contrast foreground primary.
    // Keep the darker manual-control fill C.accent with its white label separately.
    primary = C.accentSoft, onPrimary = if (C.dark) C.bg else Color.White,
    secondary = C.batt, onSecondary = if (C.dark) C.bg else Color.White,
    tertiary = C.solar, onTertiary = if (C.dark) C.bg else Color.White,
    primaryContainer = C.card2, onPrimaryContainer = C.text,
    secondaryContainer = C.card2, onSecondaryContainer = C.text,
    tertiaryContainer = C.card2, onTertiaryContainer = C.text,
    surfaceTint = C.accentSoft,
    background = C.bg, surface = C.card, surfaceVariant = C.card2, onBackground = C.text,
    onSurface = C.text, onSurfaceVariant = C.dim, outline = C.line, error = C.danger,
    surfaceContainer = C.card, surfaceContainerHigh = C.card2, surfaceContainerHighest = C.card2,
    surfaceContainerLow = C.card
)

private fun typography(): Typography {
    val d = Typography()
    fun f(s: TextStyle) = s.copy(fontFamily = Inter, fontFeatureSettings = "tnum")
    return d.copy(
        displayLarge = f(d.displayLarge), displayMedium = f(d.displayMedium), displaySmall = f(d.displaySmall),
        headlineLarge = f(d.headlineLarge), headlineMedium = f(d.headlineMedium), headlineSmall = f(d.headlineSmall),
        titleLarge = f(d.titleLarge), titleMedium = f(d.titleMedium), titleSmall = f(d.titleSmall),
        bodyLarge = f(d.bodyLarge.copy(fontSize = T.body)), bodyMedium = f(d.bodyMedium.copy(fontSize = T.body)), bodySmall = f(d.bodySmall.copy(fontSize = T.cap)),
        labelLarge = f(d.labelLarge.copy(fontSize = T.body)), labelMedium = f(d.labelMedium.copy(fontSize = T.cap)), labelSmall = f(d.labelSmall.copy(fontSize = T.cap))
    )
}

/** True when the phone's "remove animations" / reduce motion setting is on. All motion checks it. */
val LocalReduceMotion = compositionLocalOf { false }

@Composable
fun SolarTheme(dark: Boolean = androidx.compose.foundation.isSystemInDarkTheme(), content: @Composable () -> Unit) {
    C.dark = dark
    val ctx = LocalContext.current
    val view = androidx.compose.ui.platform.LocalView.current
    SideEffect {
        (view.context as? android.app.Activity)?.window?.let { w ->
            w.statusBarColor = C.bg.toArgb(); w.navigationBarColor = C.bg.toArgb()
            androidx.core.view.WindowCompat.getInsetsController(w, view).apply { isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark }
        }
    }
    val reduce = remember {
        try { Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f } catch (e: Exception) { false }
    }
    CompositionLocalProvider(LocalReduceMotion provides reduce) {
        key(dark) { MaterialTheme(colorScheme = scheme(), typography = typography(), content = content) }
    }
}

fun Double.f0(): String = "%.0f".format(this)
fun Double.f1(): String = "%.1f".format(this)
fun Double.f2(): String = "%.2f".format(this)

/** The dark gradient behind every screen. [glow] tints the top when something needs attention. */
@Composable
fun AppBackground(glow: Color? = null, content: @Composable BoxScope.() -> Unit) {
    val reduce = LocalReduceMotion.current
    val tint by androidx.compose.animation.animateColorAsState(glow ?: Color.Transparent,
        animationSpec = if (reduce) snap() else tween(2000), label = "glow")
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(C.bgTop, C.bg, C.bg)))) {
        Box(Modifier.fillMaxSize().background(Brush.radialGradient(listOf(tint.copy(alpha = 0.28f), Color.Transparent),
            center = Offset(300f, 0f), radius = 1100f)))
        content()
    }
}

/** Glass card. Three levels: normal, strong (a coloured edge) and alert. */
@Composable
fun GCard(modifier: Modifier = Modifier, glow: Color? = null, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Column(
        modifier.clip(shape).background(if (glow != null) glow.copy(alpha = 0.07f) else C.glass)
            .border(BorderStroke(1.dp, if (glow != null) glow.copy(alpha = 0.45f) else C.line), shape)
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(20.dp),
        content = content
    )
}

/** A page inside a tab: scrolls by itself, 12 dp between cards. */
@Composable
fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        content()
        Spacer(Modifier.height(16.dp))
    }
}

/** True when a page sits inside an area with tabs; it then has no title row of its own. */
val LocalEmbedded = compositionLocalOf { false }

/** Set by the main screen so every area header shows the gear that opens app settings. */
val LocalOpenSettings = compositionLocalOf<(() -> Unit)?> { null }

/** A sub-screen with its own title and a back button, for steps that open from a tab. */
@Composable
fun Screen(title: String, subtitle: String? = null, action: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
        if (LocalEmbedded.current) Spacer(Modifier.height(4.dp)) else
        Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = C.text, fontSize = T.title, fontWeight = FontWeight.Bold)
                if (subtitle != null) Text(subtitle, color = C.dim, fontSize = T.cap)
            }
            if (action != null) action() else LocalOpenSettings.current?.let { GearButton(it) }
        }
        content()
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
fun Section(text: String) =
    Text(text, color = C.dim, fontSize = T.cap, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp, start = 4.dp))

@Composable
fun Stat(label: String, value: String, color: Color = C.text, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, color = C.dim, fontSize = T.cap, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, color = color, fontSize = T.body, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
fun AppIcon(icon: ImageVector, tint: Color = C.text, size: Int = 24, desc: String? = null) =
    Icon(icon, contentDescription = desc, tint = tint, modifier = Modifier.size(size.dp))

/** A tappable chip. At least 48 dp high so it is easy to hit. */
@Composable
fun Pill(text: String, color: Color, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val shape = RoundedCornerShape(50)
    // Tinted surfaces reduce the contrast of same-hue text. Keep the semantic
    // tint and boundary, but use the readable neutral foreground for the label.
    Box(modifier.heightIn(min = if (onClick != null) 48.dp else 28.dp).clip(shape)
        .background(color.copy(alpha = 0.15f))
        .border(1.dp, if (onClick != null) C.dim else color.copy(alpha = 0.65f), shape)
        .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
        .padding(horizontal = 16.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        Text(text, color = C.text, fontSize = T.cap, fontWeight = FontWeight.SemiBold)
    }
}

/** Adaptive evidence row. One measurement pass instead of a separate
 * BoxWithConstraints subcomposition per row. Full-width qualifiers, logical
 * reading order, original click action and minimum target remain intact. */
@Composable
fun RowItem(label: String, value: String, sub: String? = null, onClick: (() -> Unit)? = null) {
    val valueColor = if (onClick != null) C.accentSoft else C.dim
    Layout(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 8.dp),
        content = {
            Text(label, color = C.text, fontSize = T.body)
            Text(value, color = valueColor, fontSize = T.body, fontWeight = FontWeight.SemiBold)
            if (sub != null) Text(sub, color = C.dim, fontSize = T.cap)
            if (onClick != null) AppIcon(Ic.Chevron, C.dim, 18)
        }
    ) { children, constraints ->
        // Typical parent supplies a bounded card width. For an unconstrained
        // host use a finite fallback rather than creating infinite text bounds.
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth
            else maxOf(constraints.minWidth, 280.dp.roundToPx())
        val compact = width.toDp().value / fontScale.coerceAtLeast(1f) < 280f
        val verticalGap = 4.dp.roundToPx()
        val icon = if (onClick != null) children.last().measure(Constraints(maxWidth = width)) else null
        val iconWidth = icon?.width ?: 0
        val iconGap = if (icon != null) minOf(4.dp.roundToPx(), width - iconWidth) else 0
        val available = (width - iconWidth - iconGap).coerceAtLeast(0)
        val horizontalGap = if (compact) 0 else minOf(12.dp.roundToPx(), available)
        val divided = available - horizontalGap
        val labelWidth = if (compact) width else (divided * (1.2f / 2.2f)).toInt()
        val valueWidth = if (compact) available else divided - labelWidth
        val labelBox = children[0].measure(Constraints(maxWidth = labelWidth))
        val valueBox = children[1].measure(Constraints(maxWidth = valueWidth))
        val qualifier = if (sub != null) children[2].measure(Constraints(maxWidth = width)) else null
        val valueRowHeight = maxOf(valueBox.height, icon?.height ?: 0)
        val headingHeight = if (compact) labelBox.height + verticalGap + valueRowHeight
            else maxOf(labelBox.height, valueRowHeight)
        val wantedHeight = headingHeight + (qualifier?.let { verticalGap + it.height } ?: 0)
        val height = wantedHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
        val top = ((height - wantedHeight) / 2).coerceAtLeast(0)
        layout(width, height) {
            if (compact) {
                labelBox.placeRelative(0, top)
                val rowTop = top + labelBox.height + verticalGap
                valueBox.placeRelative(0, rowTop + (valueRowHeight - valueBox.height) / 2)
                icon?.placeRelative(width - iconWidth, rowTop + (valueRowHeight - icon.height) / 2)
            } else {
                labelBox.placeRelative(0, top + (headingHeight - labelBox.height) / 2)
                valueBox.placeRelative(available - valueBox.width, top + (headingHeight - valueBox.height) / 2)
                icon?.placeRelative(width - iconWidth, top + (headingHeight - icon.height) / 2)
            }
            qualifier?.placeRelative(0, top + headingHeight + verticalGap)
        }
    }
}

@Composable
fun SwitchItem(label: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = C.text, fontSize = T.body)
            if (sub != null) Text(sub, color = C.dim, fontSize = T.cap)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

enum class Kind { Info, Warning, Danger, Good }

/** One message with an optional single action. */
@Composable
fun StatusBanner(kind: Kind, title: String, text: String? = null, actionLabel: String? = null, onAction: (() -> Unit)? = null, modifier: Modifier = Modifier) {
    val color = when (kind) { Kind.Info -> C.accentSoft; Kind.Warning -> C.warn; Kind.Danger -> C.danger; Kind.Good -> C.batt }
    GCard(modifier.fillMaxWidth(), glow = color) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(if (kind == Kind.Good) Ic.Check else if (kind == Kind.Info) Ic.Info else Ic.Warning, color, 20)
            Spacer(Modifier.width(10.dp))
            Text(title, color = color, fontSize = T.body, fontWeight = FontWeight.Bold)
        }
        if (text != null) Text(text, color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
        if (actionLabel != null && onAction != null) Pill(actionLabel, color, Modifier.padding(top = 10.dp), onAction)
    }
}

/** What a list shows when there is nothing in it yet. */
@Composable
fun EmptyState(icon: ImageVector, text: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        AppIcon(icon, C.dim, 40)
        Text(text, color = C.dim, fontSize = T.body, modifier = Modifier.padding(top = 8.dp))
    }
}

/** A number that counts to its new value in 400 ms. */
@Composable
fun animatedValue(target: Double): Double {
    val reduce = LocalReduceMotion.current
    val v by animateFloatAsState(target.toFloat(), if (reduce) snap() else tween(400), label = "num")
    return v.toDouble()
}

/** A ring that sweeps to its value in 600 ms with a soft overshoot. */
@Composable
fun RingGauge(fraction: Float, color: Color, big: String, small: String, size: Int = 96, desc: String = "") {
    val reduce = LocalReduceMotion.current
    val f by animateFloatAsState(fraction.coerceIn(0f, 1f), if (reduce) snap() else tween(600, easing = CubicBezierEasing(0.34f, 1.56f, 0.64f, 1f)), label = "ring")
    Box(Modifier.size(size.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(6.dp)) {
            val st = Stroke(10.dp.toPx(), cap = StrokeCap.Round)
            drawArc(C.line, 0f, 360f, false, style = st, size = Size(this.size.width, this.size.height))
            drawArc(color, -90f, 360f * f.coerceIn(0f, 1.05f), false, style = st, size = Size(this.size.width, this.size.height))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(big, color = color, fontSize = T.title, fontWeight = FontWeight.Bold)
            if (small.isNotEmpty()) Text(small, color = C.dim, fontSize = T.cap)
        }
    }
}

/** Swipeable tabs under an area title. The tab row scrolls when there are many. */
@Composable
fun SegmentedTabs(tabs: List<String>, selected: Int, edge: androidx.compose.ui.unit.Dp = 20.dp, onSelect: (Int) -> Unit) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    // Use the exact same explicit style for measurement and rendering. A natural
    // wrap-content size alone did not prevent overflow at large font scales.
    val regular = TextStyle(fontFamily = Inter, fontSize = T.cap, fontWeight = FontWeight.Medium,
        lineHeight = 18.sp, letterSpacing = 0.sp, textAlign = TextAlign.Center)
    val chosen = regular.copy(fontWeight = FontWeight.SemiBold)
    BoxWithConstraints(Modifier.padding(horizontal = edge).fillMaxWidth()
        .clip(RoundedCornerShape(16.dp)).background(C.glass).padding(4.dp)) {
        val spacing = 4.dp
        val minimum = if (tabs.size in 1..3)
            ((maxWidth - spacing * (tabs.size - 1)) / tabs.size).coerceAtLeast(72.dp)
        else 72.dp
        Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(spacing)) {
            tabs.forEachIndexed { i, t ->
                val on = i == selected
                // Size for both weights so selecting a tab cannot resize/clip it.
                // Allow extra pixels for font rasterization/rounding at large scale.
                val normalLayout = textMeasurer.measure(AnnotatedString(t), style = regular,
                    softWrap = false, maxLines = 1)
                val selectedLayout = textMeasurer.measure(AnnotatedString(t), style = chosen,
                    softWrap = false, maxLines = 1)
                val labelWidth = with(density) { maxOf(normalLayout.size.width, selectedLayout.size.width).toDp() } + 4.dp
                val labelHeight = with(density) { maxOf(normalLayout.size.height, selectedLayout.size.height).toDp() } + 4.dp
                val tabWidth = maxOf(minimum, labelWidth + 32.dp)
                Box(Modifier.width(tabWidth).heightIn(min = maxOf(48.dp, labelHeight + 12.dp))
                    .clip(RoundedCornerShape(12.dp)).background(if (on) C.accent else Color.Transparent)
                    .then(if (on) Modifier.border(1.dp, if (C.dark) C.accentSoft else C.accent,
                        RoundedCornerShape(12.dp)) else Modifier)
                    .selectable(selected = on, role = Role.Tab, onClick = { onSelect(i) })
                    .padding(horizontal = 16.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
                    Text(t, modifier = Modifier.width(labelWidth).heightIn(min = labelHeight),
                        color = if (on) Color.White else C.dim, style = if (on) chosen else regular,
                        softWrap = false, maxLines = 1)
                }
            }
        }
    }
}

/** An area: a title with a gear for the app settings, tabs, and pages you can swipe between. */
@Composable
fun AreaScaffold(title: String, tabs: List<String>, onGear: () -> Unit, startTab: Int = 0, page: @Composable (Int) -> Unit) {
    val pager = rememberPagerState(initialPage = startTab.coerceIn(0, tabs.size - 1)) { tabs.size }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = C.text, fontSize = T.title, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            GearButton(onGear)
        }
        if (tabs.size > 1) { Spacer(Modifier.height(8.dp)); SegmentedTabs(tabs, pager.currentPage, 20.dp) { scope.launch { pager.animateScrollToPage(it) } } }
        Spacer(Modifier.height(8.dp))
        HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth(), beyondViewportPageCount = 0) { i -> CompositionLocalProvider(LocalEmbedded provides true) { page(i) } }
    }
}

@Composable
fun GearButton(onClick: () -> Unit, desc: String = "App settings") {
    Box(Modifier.size(48.dp).clip(RoundedCornerShape(24.dp)).background(C.glass).border(1.dp, C.line, RoundedCornerShape(24.dp)).clickable { onClick() },
        contentAlignment = Alignment.Center) { AppIcon(Ic.Gear, C.text, 20, desc) }
}

/** A bottom sheet. The actions sit at the bottom. This replaces every pop-up dialog in the app. */
@Composable
fun AlertDialog(
    onDismissRequest: () -> Unit, confirmButton: @Composable () -> Unit, modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null, title: (@Composable () -> Unit)? = null, text: (@Composable () -> Unit)? = null
) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismissRequest, sheetState = state, containerColor = C.sheet, contentColor = C.text, modifier = modifier) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp).navigationBarsPadding().verticalScroll(rememberScrollState())) {
            if (title != null) ProvideTextStyle(TextStyle(fontSize = T.title, fontWeight = FontWeight.Bold, color = C.text, fontFamily = Inter)) { title() }
            if (text != null) { Spacer(Modifier.height(12.dp)); ProvideTextStyle(TextStyle(fontSize = T.body, color = C.text, fontFamily = Inter)) { text() } }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                dismissButton?.invoke(); Spacer(Modifier.width(8.dp)); confirmButton()
            }
        }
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
                if (hint != null) Text(hint, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(bottom = 10.dp))
                OutlinedTextField(value = v, onValueChange = { v = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = keyboard))
            }
        },
        confirmButton = { Button(onClick = { onSave(v.trim()) }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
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
                    Text(o, color = if (sel) C.batt else C.text, fontSize = T.body,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { onPick(o) }.padding(vertical = 12.dp, horizontal = 4.dp))
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } }
    )
}
