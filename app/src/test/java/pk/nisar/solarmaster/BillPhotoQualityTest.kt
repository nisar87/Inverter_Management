package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class BillPhotoQualityTest {
    @Test fun cropCoordinatesAndMinimumReadableSize() {
        assertArrayEquals(intArrayOf(100,100,700,800),BillPhotoCrop(0.1f,0.1f,0.2f,0.1f).bounds(1000,1000))
        assertNull(BillPhotoCrop(0.3f,0f,0f,0f).bounds(1000,1000))
        assertNull(BillPhotoCrop(0.2f,0.2f,0.2f,0.2f).bounds(500,500))
        assertNull(BillPhotoCrop(Float.NaN).bounds(1000,1000))
    }
    @Test fun faintPhotoWarnsAndContrastingPrintedLinesAreNotRejected() {
        assertNotNull(BillPhotoQuality.warning(IntArray(10000){245},100,100))
        val lines=IntArray(10000){if((it/100)%10==0 && it%100 in 5..95)20 else 245}
        assertNull(BillPhotoQuality.warning(lines,100,100))
    }
}
