package pk.nisar.solarmaster.core

/** Trim each edge after EXIF orientation has been applied. */
data class BillPhotoCrop(val left:Float=0f,val top:Float=0f,val right:Float=0f,val bottom:Float=0f) {
    val valid:Boolean get()=listOf(left,top,right,bottom).all{it.isFinite() && it in 0f..0.20f}
    val isDefault:Boolean get()=left==0f && top==0f && right==0f && bottom==0f
    fun bounds(width:Int,height:Int):IntArray? {
        if(!valid || width<=0 || height<=0) return null
        val x=(width*left).toInt()
        val y=(height*top).toInt()
        val w=width-x-(width*right).toInt()
        val h=height-y-(height*bottom).toInt()
        return if(w>=400 && h>=400) intArrayOf(x,y,w,h) else null
    }
}

/** A conservative warning heuristic, not a calibrated focus or OCR-confidence measurement. */
object BillPhotoQuality {
    fun warning(luma:IntArray,width:Int,height:Int):String? {
        if(width<2 || height<2 || width>1000 || height>1000 || luma.size!=width*height ||
            luma.any{it !in 0..255}) return "Photo quality could not be checked."
        val histogram=IntArray(256)
        var edges=0
        for(y in 0 until height) for(x in 0 until width) {
            val i=y*width+x
            val v=luma[i]
            histogram[v]++
            if((x>0 && kotlin.math.abs(v-luma[i-1])>=22) ||
                (y>0 && kotlin.math.abs(v-luma[i-width])>=22)) edges++
        }
        fun quantile(p:Double):Int {
            var n=0
            val target=(luma.size*p).toInt().coerceAtLeast(1)
            for(i in histogram.indices){n+=histogram[i];if(n>=target)return i}
            return 255
        }
        return if(quantile(0.99)-quantile(0.01)<55 || edges.toDouble()/luma.size<0.003)
            "The photo may be faint, blurred or incomplete. Retake it if small printed digits are unclear."
        else null
    }
}
