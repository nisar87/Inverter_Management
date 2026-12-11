package pk.nisar.solarmaster.ui.quality

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.ui.C
import pk.nisar.solarmaster.ui.Inter
import pk.nisar.solarmaster.ui.T

/** Cached presentation geometry only; no weather/energy calculation. */
internal data class PlanningBar(val x: Float, val y: Float, val width: Float, val height: Float,
                                val color: Color, val solid: Boolean)

/** Filled and outlined bars remain distinguishable without relying on hue.
 * Keep the outline within the measured bar's extent. Subpixel values remain
 * subpixel; never give zero a visible positive bar or inflate small readings. */
internal fun DrawScope.drawPlanningBar(bar: PlanningBar) {
    if (bar.width <= 0f || bar.height <= 0f || !bar.height.isFinite() || !bar.width.isFinite()) return
    if (bar.solid) {
        drawRect(bar.color, Offset(bar.x, bar.y), Size(bar.width, bar.height))
    } else {
        val line = minOf(1.4.dp.toPx(), bar.width / 2f, bar.height / 2f)
        val half = line / 2f
        drawRect(bar.color, Offset(bar.x + half, bar.y + half),
            Size(bar.width - line, bar.height - line), style = Stroke(line))
    }
}

/** Text plus matching shape, with measured widths before choosing columns.
 * Compact/large-text layouts use the full card width for every legend label. */
@Composable
internal fun PlanningChartLegend(first: String, firstColor: Color, firstSolid: Boolean,
                                 second: String? = null, secondColor: Color = firstColor,
                                 secondSolid: Boolean = !firstSolid) {
    val density=LocalDensity.current
    val measurer=rememberTextMeasurer()
    val style=TextStyle(fontFamily=Inter,fontSize=T.cap,lineHeight=18.sp,
        fontWeight=FontWeight.Medium,letterSpacing=0.sp)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top=8.dp,bottom=4.dp)) {
        fun widthFor(label:String)=with(density) {
            measurer.measure(AnnotatedString(label),style=style,softWrap=false,maxLines=1).size.width.toDp()
        }+22.dp // 12 dp swatch + 6 dp gap + 4 dp rounding slack
        val sideBySide=second!=null &&
            widthFor(first)+widthFor(second)+12.dp<=maxWidth
        if(sideBySide && second!=null) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                PlanningLegendItem(first,firstColor,firstSolid,Modifier.width(widthFor(first)),style)
                PlanningLegendItem(second,secondColor,secondSolid,Modifier.weight(1f),style)
            }
        } else {
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                PlanningLegendItem(first,firstColor,firstSolid,Modifier.fillMaxWidth(),style)
                if(second!=null)PlanningLegendItem(second,secondColor,secondSolid,Modifier.fillMaxWidth(),style)
            }
        }
    }
}

@Composable
private fun PlanningLegendItem(label:String,color:Color,solid:Boolean,modifier:Modifier,style:TextStyle) {
    Row(modifier,horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.Top) {
        val shape=RoundedCornerShape(2.dp)
        Box(Modifier.padding(top=4.dp).size(12.dp)
            .then(if(solid)Modifier.background(color,shape) else Modifier.border(1.5.dp,color,shape)))
        Text(label,modifier=Modifier.weight(1f),color=C.text,style=style)
    }
}
