package pk.nisar.solarmaster.core

/**
 * The words shown when a backup found on this phone is NOT continued after the phone is linked to a server.
 * The rule itself (an archive is only continued by the installation its authenticated manifests name) lives in ArchiveRepository
 * and is unchanged; this only says the TRUE reason. An archive made on this very phone before it was linked names no installation
 * (it is bound to the unlinked scope), which is not the same as belonging to a different installation.
 */
object ArchiveRefusal {
    /** [bound] is the installation the archive names; [unlinkedScope] is the scope the phone had before it was linked. */
    fun text(bound: String, unlinkedScope: String): String = when {
        bound.isEmpty() ->
            "The backup on this phone does not say which installation it belongs to, so it was not continued here. Set up backups for this installation."
        bound == unlinkedScope ->
            "The backup on this phone was made before the phone was linked to your server, so it is not continued here. Set up backups for this installation."
        else ->
            "The recovered backup belongs to another installation, so it was not continued here. Set up backups for this installation."
    }
}
