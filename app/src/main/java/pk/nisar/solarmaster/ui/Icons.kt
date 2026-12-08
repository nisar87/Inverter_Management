package pk.nisar.solarmaster.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** One set of line icons (24 dp grid, rounded 1.8 stroke). They replace every emoji in the app. */
object Ic {
    private fun icon(name: String, vararg paths: String): ImageVector = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        for (d in paths) addPath(
            PathParser().parsePathString(d).toNodes(), fill = null,
            stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
        )
    }.build()

    private fun circle(cx: Float, cy: Float, r: Float) = "M${cx - r} $cy a$r $r 0 1 0 ${2 * r} 0 a$r $r 0 1 0 ${-2 * r} 0z"

    val Home = icon("home", "M3 11l9-8 9 8M5 10v10h14V10")
    val Meters = icon("meters", "M4 16a8 8 0 1 1 16 0M12 16l4-5")
    val Energy = icon("energy", "M5 20V10M12 20V4M19 20v-7")
    val Alerts = icon("alerts", "M6 17V11a6 6 0 0 1 12 0v6l2 2H4zM10 21h4")
    val Control = icon("control", "M4 7h10M18 7h2M4 17h2M10 17h10", circle(16f, 7f, 2f), circle(8f, 17f, 2f))
    val Gear = icon("gear", circle(12f, 12f, 3f),
        "M19 12a7 7 0 0 0-.1-1.2l2-1.5-2-3.4-2.3.9a7 7 0 0 0-2-1.2L14 3h-4l-.6 2.6a7 7 0 0 0-2 1.2l-2.3-.9-2 3.4 2 1.5a7 7 0 0 0 0 2.4l-2 1.5 2 3.4 2.3-.9a7 7 0 0 0 2 1.2L10 21h4l.6-2.6a7 7 0 0 0 2-1.2l2.3.9 2-3.4-2-1.5c.1-.4.1-.8.1-1.2z")
    val Sun = icon("sun", circle(12f, 12f, 4f), "M12 2v2M12 20v2M2 12h2M20 12h2M5 5l1.5 1.5M17.5 17.5L19 19M5 19l1.5-1.5M17.5 6.5L19 5")
    val GridOn = icon("grid_on", "M8 3h8l3 7H5zM12 10v11M7 21h10")
    val GridOff = icon("grid_off", "M8 3h8l3 7H5zM12 10v11M7 21h10M4 4l16 16")
    val Battery = icon("battery", "M5 7h12a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V9a2 2 0 0 1 2-2zM22 11v2")
    val House = icon("house", "M3 11l9-8 9 8M5 10v10h14V10")
    val Bolt = icon("bolt", "M13 2L5 13h6l-1 9 8-11h-6z")
    val Back = icon("back", "M15 18l-6-6 6-6")
    val Chevron = icon("chevron", "M9 6l6 6-6 6")
    val Check = icon("check", "M5 13l4 4L19 7")
    val Close = icon("close", "M6 6l12 12M18 6L6 18")
    val Warning = icon("warning", "M12 3l10 18H2zM12 10v5M12 18h.01")
    val Info = icon("info", circle(12f, 12f, 9f), "M12 11v5M12 8h.01")
    val Download = icon("download", "M12 3v12M7 10l5 5 5-5M5 21h14")
    val Refresh = icon("refresh", "M20 11a8 8 0 1 0 2 6M20 4v7h-7")
    val Lock = icon("lock", "M6 11h12v10H6zM8 11V8a4 4 0 0 1 8 0v3")
    val Pulse = icon("pulse", "M3 12h4l3-8 4 16 3-8h4")
    val Clock = icon("clock", circle(12f, 12f, 9f), "M12 7v5l3 2")
    val Wrench = icon("wrench", "M14 6a4 4 0 0 0 5 5l-9 9a2.1 2.1 0 0 1-3-3l9-9a4 4 0 0 0-2-2z")
}
