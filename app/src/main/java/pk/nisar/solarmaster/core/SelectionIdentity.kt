package pk.nisar.solarmaster.core

/** Distinguish a physical confirmation from a timestamp, even A -> B -> A.
 * Legacy references can only resolve when exactly one row has that timestamp
 * and the meter matches. They are never guessed from insertion order. */
object SelectionIdentity {
    private val pattern=Regex("sel-[0-9a-f]{32}")
    fun newId()="sel-"+java.util.UUID.randomUUID().toString().replace("-","")
    fun valid(id:String?)=id!=null && pattern.matches(id)
    data class Fact(val id:Long,val atMs:Long,val meter:Int,val portableId:String?)
    enum class Problem { MISSING, AMBIGUOUS, MISMATCH }
    data class Resolution(val id:Long?,val problem:Problem?)
    fun resolve(rows:List<Fact>,portableId:String?,at:Long,meter:Int,observedAt:Long):Resolution{
        if(meter !in -1..1 || at<=0 || at>observedAt || (portableId!=null && !valid(portableId)))
            return Resolution(null,Problem.MISMATCH)
        val matches=rows.filter{if(portableId!=null)it.portableId==portableId else it.atMs==at}
        if(matches.isEmpty())return Resolution(null,Problem.MISSING)
        val match=matches.singleOrNull() ?:return Resolution(null,Problem.AMBIGUOUS)
        if(match.atMs!=at || match.meter!=meter || match.id<=0)return Resolution(null,Problem.MISMATCH)
        return Resolution(match.id,null)
    }
}
