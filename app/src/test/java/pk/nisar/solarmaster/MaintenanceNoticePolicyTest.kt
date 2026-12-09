package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class MaintenanceNoticePolicyTest {
    private val today=LocalDate.of(2026,12,9)
    private fun task(t:MaintenanceTask,offset:Long=0,attention:Boolean=false)=
        MaintenancePolicy.initial(t,today.plusDays(offset)).copy(outcome=if(attention)MaintenanceOutcome.ATTENTION else null)
    @Test fun unresolvedAndOverdueInspectionsPrecedeRoutineDue(){
        val plans=listOf(task(MaintenanceTask.FILTER),task(MaintenanceTask.PANELS,-2),
            task(MaintenanceTask.TERMINALS,attention=true),task(MaintenanceTask.WATER,1))
        val p=MaintenanceNoticePolicy.plan(plans,today,"")
        assertEquals(listOf(MaintenanceTask.TERMINALS,MaintenanceTask.PANELS,MaintenanceTask.FILTER),p.notices.map{it.task})
        assertEquals(3,p.newlyDue.size);assertEquals("3 inspections need attention",p.title)
        assertTrue(p.text.contains("unresolved issue"));assertTrue(p.text.contains("overdue"))
    }
    @Test fun sameDayRepeatAndNextDayReminder(){
        val tasks=listOf(task(MaintenanceTask.WATER))
        val first=MaintenanceNoticePolicy.plan(tasks,today,"")
        assertTrue(MaintenanceNoticePolicy.plan(tasks,today,first.nextSeen).newlyDue.isEmpty())
        assertEquals(1,MaintenanceNoticePolicy.plan(tasks,today.plusDays(1),first.nextSeen).newlyDue.size)
    }
    @Test fun newTaskAndNewUnresolvedIssueAreNotSuppressed(){
        val water=task(MaintenanceTask.WATER)
        val first=MaintenanceNoticePolicy.plan(listOf(water),today,"")
        val second=MaintenanceNoticePolicy.plan(listOf(water,task(MaintenanceTask.FILTER)),today,first.nextSeen)
        assertEquals(listOf(MaintenanceTask.FILTER),second.newlyDue.map{it.task})
        val issue=MaintenanceNoticePolicy.plan(listOf(water.copy(outcome=MaintenanceOutcome.ATTENTION)),today,second.nextSeen)
        assertEquals(1,issue.newlyDue.size);assertTrue(issue.newlyDue.single().unresolved)
        assertTrue(MaintenanceNoticePolicy.plan(listOf(water),today,issue.nextSeen).newlyDue.isEmpty())
    }
    @Test fun completedOrDisabledTasksDoNotTriggerNewReminder(){
        val tasks=listOf(task(MaintenanceTask.WATER),task(MaintenanceTask.PANELS))
        val first=MaintenanceNoticePolicy.plan(tasks,today,"")
        val remaining=MaintenanceNoticePolicy.plan(tasks.drop(1),today,first.nextSeen)
        assertEquals(1,remaining.notices.size);assertTrue(remaining.newlyDue.isEmpty())
        val none=MaintenanceNoticePolicy.plan(emptyList(),today,remaining.nextSeen)
        assertTrue(none.notices.isEmpty());assertEquals(first.nextSeen,none.nextSeen)
    }
    @Test fun duplicatesAndMalformedStoredStateCannotHideAnUnseenTask(){
        val p=task(MaintenanceTask.WATER)
        val plan=MaintenanceNoticePolicy.plan(listOf(p,p.copy(outcome=MaintenanceOutcome.ATTENTION)),today,"garbage")
        assertEquals(1,plan.notices.size);assertTrue(plan.notices.single().unresolved)
        assertEquals(1,plan.newlyDue.size)
        val malformed=MaintenanceNoticePolicy.plan(listOf(p),today,today.toString()+"|UNRECOGNIZED")
        assertEquals(1,malformed.newlyDue.size)
    }
}
