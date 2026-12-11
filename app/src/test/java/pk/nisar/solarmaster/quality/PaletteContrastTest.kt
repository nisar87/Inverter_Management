package pk.nisar.solarmaster.quality

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.ui.C

/** Numeric sRGB contrast checks against the actual owned palette. Not a claim of
 * full WCAG compliance or a substitute for device, focus and screenshot tests. */
class PaletteContrastTest {
    private fun ratio(a: Color, b: Color): Double {
        val x = a.luminance().toDouble()
        val y = b.luminance().toDouble()
        return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
    }

    private fun checkRatio(name: String, foreground: Color, background: Color, minimum: Double) {
        val actual = ratio(foreground, background)
        assertTrue("$name (${if (C.dark) "night" else "day"}): $actual < $minimum", actual >= minimum)
    }

    private fun bothThemes(check: () -> Unit) {
        val original = C.dark
        try {
            for (dark in listOf(false, true)) {
                C.dark = dark
                check()
            }
        } finally {
            C.dark = original
        }
    }

    private fun surfaces(): List<Color> {
        val base = listOf(C.bg, C.bgTop, C.sheet, C.card, C.card2).distinct()
        return base + base.map { C.glass.compositeOver(it) }
    }

    private fun inks() = mapOf("text" to C.text, "dim" to C.dim, "solar" to C.solar,
        "grid" to C.grid, "battery" to C.batt, "load" to C.load, "danger" to C.danger,
        "warning" to C.warn, "accentSoft" to C.accentSoft)

    @Test fun ordinaryAndSemanticTextOnBaseGlassAndOwnGlow() = bothThemes {
        for ((name, ink) in inks()) for (surface in surfaces()) {
            checkRatio(name, ink, surface, 4.5)
            // A glow card can be inside a normal translucent card.
            checkRatio("$name glow", ink, ink.copy(alpha = 0.07f).compositeOver(surface), 4.5)
        }
    }

    @Test fun pillLabelsAndInteractiveBoundariesOnTintedSurfaces() = bothThemes {
        for ((name, tint) in inks() + ("accent" to C.accent)) for (surface in surfaces()) {
            for (underlay in listOf(surface, tint.copy(alpha = 0.07f).compositeOver(surface))) {
                val fill = tint.copy(alpha = 0.15f).compositeOver(underlay)
                checkRatio("$name pill label", C.text, fill, 4.5)
                checkRatio("$name clickable pill inner border", C.dim, fill, 3.0)
                checkRatio("$name clickable pill outer border", C.dim, underlay, 3.0)
            }
        }
    }

    @Test fun selectedTabTextAndBoundaryRetainContrast() = bothThemes {
        checkRatio("selected tab white label", Color.White, C.accent, 4.5)
        for (surface in surfaces()) {
            checkRatio("selected tab outline", if (C.dark) C.accentSoft else C.accent, surface, 3.0)
            checkRatio("unselected tab label", C.dim, surface, 4.5)
        }
    }
}
