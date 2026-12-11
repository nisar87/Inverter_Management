package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.io.File
import java.io.RandomAccessFile

class FinancialBackupCopyTest{
    private val installation="inst-"+"a".repeat(32)
    private fun manifest(bytes:ByteArray,seq:Long=1_800_000_000_000L)=FinancialManifest(installation,seq,seq,bytes.size.toLong(),ArchiveFormat.sha256(bytes))
    private fun page(m:FinancialManifest,bytes:ByteArray,offset:Long,seq:Long?=m.seq):JSONObject{
        val next=if(seq==null)offset else minOf(m.total,offset+FinancialBackupPage.CHUNK)
        return m.json().put("status","ok").put("offset",offset).put("nextOffset",next)
            .put("chunk",String(bytes.copyOfRange(offset.toInt(),next.toInt()),Charsets.US_ASCII))
    }
    @Test fun chunksResumeOnlyAtValidBoundariesAndChecksumIsVerified(){
        val bytes=ByteArray(2*96*1024+9){'x'.code.toByte()};val m=manifest(bytes)
        val file=File.createTempFile("finance",".partial")
        try{
            assertEquals(m,FinancialBackupPage.parse(page(m,bytes,0,null),null,0).manifest)
            FinancialBackupCopy.append(file,m,FinancialBackupPage.parse(page(m,bytes,0),m.seq,0))
            RandomAccessFile(file,"rw").use{it.seek(it.length());it.writeByte(1)}
            assertEquals(96*1024L,FinancialBackupCopy.resumeOffset(file,m))
            for(at in listOf(96*1024L,192*1024L))FinancialBackupCopy.append(file,m,FinancialBackupPage.parse(page(m,bytes,at),m.seq,at))
            assertEquals(m.sha256,ArchiveFormat.digests(file).first)
            assertThrows(IllegalArgumentException::class.java){FinancialBackupPage.parse(page(m,bytes,0),m.seq+1,0)}
            assertThrows(IllegalArgumentException::class.java){FinancialBackupPage.parse(page(m,bytes,0).put("nextOffset",1),m.seq,0)}
        }finally{file.delete()}
    }
    @Test fun verifiedCloudCopyIsIdempotentAndNeverOverwritesNewerOrConflictingCopy(){
        val drive=MemDrive();val bytes="ciphertext envelope".toByteArray();val m=manifest(bytes)
        val file=File.createTempFile("finance",".partial");file.writeBytes(bytes)
        try{
            val first=FinancialBackupCopy.store(drive,installation,m,file,null,{}, {true}, {})
            val again=FinancialBackupCopy.store(drive,installation,m,file,null,{}, {true}, {})
            assertEquals(first.id,again.id)
            val newer=m.copy(seq=m.seq+1)
            FinancialBackupCopy.store(drive,installation,newer,file,null,{}, {true}, {})
            assertThrows(DriveException::class.java){FinancialBackupCopy.store(drive,installation,m,file,null,{}, {true}, {})}
            assertThrows(DriveException::class.java){FinancialBackupCopy.store(drive,installation,newer.copy(seq=newer.seq+1),file,null,{}, {false}, {})}
            assertEquals(2,drive.files.values.count{it.name.endsWith(".smf")})
            file.writeBytes("corrupt".toByteArray())
            assertThrows(IllegalArgumentException::class.java){FinancialBackupCopy.store(drive,installation,newer,file,null,{}, {true}, {})}
        }finally{file.delete()}
    }
}
