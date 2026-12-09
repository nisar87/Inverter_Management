package pk.nisar.solarmaster.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** A QR code as a square grid of dark/light modules, computed locally (nothing leaves the phone). */
class QrMatrix(val size: Int, private val bits: BooleanArray) {
    operator fun get(x: Int, y: Int) = bits[y * size + x]
}

object Qr {
    /** Encodes [text] (the pairing link) with a quiet zone of [margin] modules. Throws if it does not fit. */
    fun encode(text: String, margin: Int = 2): QrMatrix {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to margin, EncodeHintType.CHARACTER_SET to "UTF-8"))
        val n = m.width
        return QrMatrix(n, BooleanArray(n * n) { m[it % n, it / n] })
    }

    /** Reads a QR picture back (used by tests to prove the image really carries the pairing link). [scale] pixels per module. */
    fun decode(q: QrMatrix, scale: Int = 6): String {
        val w = q.size * scale
        val px = IntArray(w * w) { i -> if (q[(i % w) / scale, (i / w) / scale]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, w, px)))).text
    }
}
