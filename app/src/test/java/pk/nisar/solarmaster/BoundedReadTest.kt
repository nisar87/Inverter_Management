package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.BoundedRead
import java.io.InputStream

class BoundedReadTest {
    @Test fun aLargeStreamIsRefusedWithoutReadingPastTheLimit() {
        var served = 0L
        val endless = object : InputStream() { override fun read(): Int { served++; return 1 }
            override fun read(b: ByteArray, off: Int, len: Int): Int { served += len; return len } }
        assertNull(BoundedRead.bytes(endless, 1_000_000))
        assertTrue("stopped near the limit, not at the end", served < 1_200_000)
        assertArrayEquals(byteArrayOf(1, 2, 3), BoundedRead.bytes(byteArrayOf(1, 2, 3).inputStream(), 3))
        assertNull(BoundedRead.bytes(byteArrayOf(1, 2, 3).inputStream(), 2))
    }
}
