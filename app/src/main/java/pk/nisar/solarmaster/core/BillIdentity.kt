package pk.nisar.solarmaster.core

import java.security.MessageDigest
import java.util.Locale

/** Exact, supported IESCO identity formats. No fuzzy OCR substitutions, guessed digits or numeric
 * coercion (leading zeros matter). Raw identifiers live in the review draft only. */
object BillIdentity {
    const val CONSUMER = "Consumer ID"
    const val REFERENCE = "Reference number"
    const val SERIAL = "Meter number"
    val labels = listOf(CONSUMER,REFERENCE,SERIAL)

    fun normalize(label: String, raw: String): String? {
        if(raw.length>48 || raw.any{it.isISOControl() && it!='\t'}) return null
        val s=raw.trim().uppercase(Locale.ROOT)
        return when(label) {
            CONSUMER -> s.replace(Regex("[ \\t]"),"").takeIf{it.matches(Regex("[0-9]{10}"))}
            REFERENCE -> s.replace(Regex("[ \\t]"),"").takeIf{it.matches(Regex("[0-9]{14}"))}
            SERIAL -> s.takeIf{it.matches(Regex("[A-Z]{1,5}(?:[ -][A-Z]{1,5}){0,2}[ -]?[0-9]{5,12}|[0-9]{5,12}"))}
                ?.replace(Regex("[ -]"),"")
            else -> null
        }
    }

    private fun hash(label:String,value:String):String = MessageDigest.getInstance("SHA-256")
        .digest(("solar-master:iesco:v1:"+label+":"+value).toByteArray(Charsets.UTF_8))
        .joinToString(""){"%02x".format(it.toInt() and 255)}

    fun key(values: Map<String,String>): BillIdentityKey? {
        val consumer=normalize(CONSUMER,values[CONSUMER].orEmpty()) ?: return null
        val reference=normalize(REFERENCE,values[REFERENCE].orEmpty()) ?: return null
        val serial=normalize(SERIAL,values[SERIAL].orEmpty()) ?: return null
        return BillIdentityKey(hash(CONSUMER,consumer),hash(REFERENCE,reference),hash(SERIAL,serial),
            consumer.takeLast(4),serial.takeLast(4))
    }
}

/** Pseudonymous identifiers, not anonymous data. Keep in private storage; never log or export. */
data class BillIdentityKey(val consumerHash:String,val referenceHash:String,val serialHash:String,
    val consumerSuffix:String,val serialSuffix:String) {
    fun valid():Boolean = listOf(consumerHash,referenceHash,serialHash).all{it.matches(Regex("[0-9a-f]{64}"))} &&
        listOf(consumerSuffix,serialSuffix).all{it.matches(Regex("[0-9]{4}"))}
}
data class RegisteredBillMeter(val slot:Int,val identity:BillIdentityKey)
enum class BillRouteStatus { MATCHED, REGISTER, NEEDS_ASSOCIATION, CONFLICT, FULL, INVALID, SHARED_PENDING, UNAVAILABLE }
data class BillRoute(val status:BillRouteStatus,val slot:Int?=null,val existingHistory:Boolean=false)

/** Account identification is separate from physical changeover selection. Never infer the active meter,
 * migrate its history, or assign an unknown bill to a pre-existing unbound physical meter. */
object BillRouting {
    /** Private bridge for explicit linked-account review. A digest is available
     * only for an existing, uniquely matched identity in a valid registry.
     * Never derive it from the selected physical slot, bill date or epoch.
     * This is not proof of current physical meter selection or ownership. */
    internal fun reviewedDigest(slot:Int,registered:List<RegisteredBillMeter>):String?{
        if(slot !in 0..1)return null
        val entry=registered.singleOrNull{it.slot==slot} ?:return null
        if(resolve(entry.identity,registered,emptySet())!=BillRoute(BillRouteStatus.MATCHED,slot))return null
        val k=entry.identity
        val material="solar-master:private-billing-review:v1|"+slot+"|"+k.consumerHash+"|"+k.referenceHash+"|"+k.serialHash
        return MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
            .joinToString(""){"%02x".format(it.toInt() and 255)}
    }

    fun resolve(key: BillIdentityKey?, registered:List<RegisteredBillMeter>, occupied:Set<Int>,
                explicitAssociation:Int?=null):BillRoute {
        if(key==null || !key.valid() || registered.any{it.slot !in 0..1 || !it.identity.valid()} ||
            registered.map{it.slot}.distinct().size!=registered.size ||
            registered.map{it.identity.consumerHash}.distinct().size!=registered.size ||
            registered.map{it.identity.referenceHash}.distinct().size!=registered.size ||
            registered.map{it.identity.serialHash}.distinct().size!=registered.size ||
            occupied.any{it !in 0..1} || (explicitAssociation!=null && explicitAssociation !in 0..1))
            return BillRoute(BillRouteStatus.INVALID)
        val overlaps=registered.filter {
            it.identity.consumerHash==key.consumerHash || it.identity.referenceHash==key.referenceHash ||
                it.identity.serialHash==key.serialHash
        }
        if(overlaps.isNotEmpty()) {
            val match=overlaps.singleOrNull()?.takeIf{it.identity==key}
            return if(match!=null) BillRoute(BillRouteStatus.MATCHED,match.slot) else BillRoute(BillRouteStatus.CONFLICT)
        }
        val free=(0..1).filter{slot->registered.none{it.slot==slot}}
        if(free.isEmpty()) return BillRoute(BillRouteStatus.FULL)
        if(explicitAssociation!=null) {
            return if(explicitAssociation in free) BillRoute(BillRouteStatus.REGISTER,explicitAssociation,true)
            else BillRoute(BillRouteStatus.CONFLICT)
        }
        if(free.any{it in occupied}) return BillRoute(BillRouteStatus.NEEDS_ASSOCIATION)
        return BillRoute(BillRouteStatus.REGISTER,free.first())
    }
}

/**
 * CP1-07: the account's authoritative, opaque identity on the installation's server. A salted digest of the three printed-identifier
 * hashes, salted with the installation's billing stream id, so a later controller can tell whether a bill belongs to the bound account
 * without the identifiers themselves or another phone's private table. Pseudonymous, not anonymous: kept off logs and exports.
 */
object BillAccountDigest {
    fun valid(v:String)=v.matches(Regex("[0-9a-f]{64}"))
    fun of(streamId:String,key:BillIdentityKey):String? {
        if(!streamId.matches(Regex("[0-9a-f]{32}")) || !key.valid()) return null
        return MessageDigest.getInstance("SHA-256").digest(("solar-master:account:v2|$streamId|${key.consumerHash}|${key.referenceHash}|${key.serialHash}")
            .toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}
    }
}
