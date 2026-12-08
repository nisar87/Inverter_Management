package pk.nisar.solarmaster.data

/** Do not overwrite a more recent encrypted credential on retry. */
object SecretMigration {
    private val keys = setOf("api_key","gh_token","tuya_id","tuya_key","pin","load_generation")

    fun missing(encrypted: Map<String, *>, legacy: Map<String, *>): Map<String,String> {
        val result = mutableMapOf<String,String>()
        for (key in keys) {
            require(key !in encrypted || encrypted[key] is String)
            if (key !in encrypted && key in legacy) {
                result[key] = legacy[key] as? String ?: error("Invalid stored credential")
            }
        }
        return result
    }
}
