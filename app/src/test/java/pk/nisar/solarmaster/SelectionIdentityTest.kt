package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class SelectionIdentityTest {
    private val a="sel-"+"a".repeat(32)
    private val b="sel-"+"b".repeat(32)
    private val c="sel-"+"c".repeat(32)
    private val rows=listOf(SelectionIdentity.Fact(1,1000,0,a),
        SelectionIdentity.Fact(2,2000,1,b),SelectionIdentity.Fact(3,3000,0,c))
    @Test fun aToBToAReferencesDistinctIntervals(){
        assertEquals(1L,SelectionIdentity.resolve(rows,a,1000,0,4000).id)
        assertEquals(2L,SelectionIdentity.resolve(rows,b,2000,1,4000).id)
        assertEquals(3L,SelectionIdentity.resolve(rows,c,3000,0,4000).id)
        assertNotEquals(a,c)
        val observations=listOf(CounterObservation(1000,100,0,1),CounterObservation(3000,150,0,3))
        val window=MeterAccounting.window(0,observations,1000,0)!!
        assertEquals(0L,window.assigned);assertEquals(50L,window.uncertain)
    }
    @Test fun sameTimestampLegacyIsAmbiguousEvenWithMatchingMeter(){
        val tied=rows+SelectionIdentity.Fact(4,1000,0,b)
        assertEquals(SelectionIdentity.Problem.AMBIGUOUS,SelectionIdentity.resolve(tied,null,1000,0,4000).problem)
        assertEquals(1L,SelectionIdentity.resolve(tied,a,1000,0,4000).id)
    }
    @Test fun mismatchMissingAndClockRollbackAreNotReinterpreted(){
        assertEquals(SelectionIdentity.Problem.MISMATCH,SelectionIdentity.resolve(rows,a,1000,1,4000).problem)
        assertEquals(SelectionIdentity.Problem.MISMATCH,SelectionIdentity.resolve(rows,a,1000,0,999).problem)
        assertEquals(SelectionIdentity.Problem.MISSING,SelectionIdentity.resolve(rows,"sel-"+"d".repeat(32),1000,0,4000).problem)
        val ids=(1..100).map{SelectionIdentity.newId()}
        assertTrue(ids.all(SelectionIdentity::valid));assertEquals(ids.size,ids.distinct().size)
    }
}
