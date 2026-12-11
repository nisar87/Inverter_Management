package pk.nisar.solarmaster.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import pk.nisar.solarmaster.core.BillPhotoCrop
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import kotlin.math.roundToInt

@Composable
internal fun BillPhotoReview(bitmap:Bitmap,crop:BillPhotoCrop,onCrop:(BillPhotoCrop)->Unit,
                            usePhoto:()->Unit,retake:()->Unit,cancel:()->Unit,enabled:Boolean) {
    var editing by remember{mutableStateOf(false)}
    val preview=remember(bitmap){bitmap.asImageBitmap()}
    Text("Check that all corners and small meter digits are visible.",color=C.dim,fontSize=T.cap)
    Box(Modifier.fillMaxWidth().height(230.dp)) {
        Image(preview,contentDescription="Captured electricity bill preview",
            modifier=Modifier.matchParentSize(),contentScale=ContentScale.Fit)
        Canvas(Modifier.matchParentSize()) {
            val scale=minOf(size.width/bitmap.width,size.height/bitmap.height)
            val w=bitmap.width*scale;val h=bitmap.height*scale
            val x=(size.width-w)/2;val y=(size.height-h)/2
            val l=x+w*crop.left;val t=y+h*crop.top
            val r=x+w*(1-crop.right);val b=y+h*(1-crop.bottom)
            val shade=Color.Black.copy(alpha=0.42f)
            drawRect(shade,Offset(x,y),Size(w,(t-y).coerceAtLeast(0f)))
            drawRect(shade,Offset(x,b),Size(w,(y+h-b).coerceAtLeast(0f)))
            drawRect(shade,Offset(x,t),Size((l-x).coerceAtLeast(0f),b-t))
            drawRect(shade,Offset(r,t),Size((x+w-r).coerceAtLeast(0f),b-t))
            drawRect(Color(0xFF15975D),Offset(l,t),Size(r-l,b-t),style=Stroke(2.dp.toPx()))
        }
    }
    TextButton(onClick={editing=!editing},enabled=enabled,
        modifier=Modifier.heightIn(min=48.dp).semantics { stateDescription=if(editing)"Expanded" else "Collapsed" }){
        Text(if(editing)"Hide crop controls" else "Crop edges (optional)")
    }
    if(editing) {
        @Composable fun Edge(label:String,value:Float,update:(Float)->Unit) {
            val percentage=(value*100).roundToInt()
            RowItem(label,"$percentage% trimmed")
            Slider(value,onValueChange=update,valueRange=0f..0.20f,enabled=enabled,
                modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).semantics {
                    contentDescription="$label crop edge"
                    stateDescription="$percentage percent trimmed"
                })
        }
        Edge("Left",crop.left){onCrop(crop.copy(left=it))}
        Edge("Top",crop.top){onCrop(crop.copy(top=it))}
        Edge("Right",crop.right){onCrop(crop.copy(right=it))}
        Edge("Bottom",crop.bottom){onCrop(crop.copy(bottom=it))}
        TextButton(onClick={onCrop(BillPhotoCrop())},enabled=enabled){Text("Reset crop")}
    }
    Button(onClick=usePhoto,modifier=Modifier.fillMaxWidth(),enabled=enabled){Text("Use photo and read bill")}
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick=retake,enabled=enabled,modifier=Modifier.weight(1f)){Text("Retake")}
        TextButton(onClick=cancel,enabled=enabled){Text("Cancel photo")}
    }
}
