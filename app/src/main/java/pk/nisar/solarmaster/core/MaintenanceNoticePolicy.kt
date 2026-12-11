package pk.nisar.solarmaster.core

import java.time.LocalDate

data class MaintenanceNotice(val task:MaintenanceTask,val overdue:Boolean,val unresolved:Boolean,val due:LocalDate){
    val key:String get()=task.name+if(unresolved)":attention" else ":due"
}
data class MaintenanceNoticePlan(val notices:List<MaintenanceNotice>,val newlyDue:List<MaintenanceNotice>,
    val nextSeen:String){
    val title:String get()=when(notices.size){
        0->"No inspections due"
        1->"1 inspection needs attention"
        else->"${notices.size} inspections need attention"
    }
    val text:String get()=notices.joinToString("\n"){ n->
        n.task.title + when{
            n.unresolved->" · unresolved issue"
            n.overdue->" · overdue"
            else->" · due today"
        }
    }
}

/** One daily maintenance digest, plus a new notice when a task becomes due or an
 * unresolved issue is recorded. This does not change schedules, completion or
 * fault notification policy. Removing a task never triggers an audible reminder.
 * The daily seen set survives dismissal; a new calendar day renews reminders. */
object MaintenanceNoticePolicy {
    fun plan(plans:List<MaintenancePlan>,today:LocalDate,stored:String):MaintenanceNoticePlan{
        val previous=stored.split('|',limit=2)
        val allowed=MaintenanceTask.values().flatMap{listOf(it.name+":due",it.name+":attention")}.toSet()
        val seen=if(previous.size==2 && previous[0]==today.toString())
            previous[1].split(',').filter{it in allowed}.toSet() else emptySet()
        val due=plans.filter{!it.due.isAfter(today)}.map{
            MaintenanceNotice(it.task,it.due<today,it.outcome==MaintenanceOutcome.ATTENTION,it.due)
        }.sortedWith(compareByDescending<MaintenanceNotice>{it.unresolved}
            .thenByDescending{it.overdue}.thenBy{it.due}.thenBy{it.task.ordinal})
            .distinctBy{it.task}
        val newlyDue=due.filter{it.key !in seen && !(it.task.name+":attention" in seen && !it.unresolved)}
        val next=(seen+due.map{it.key}).sorted()
        return MaintenanceNoticePlan(due,newlyDue,today.toString()+"|"+next.joinToString(","))
    }
}
