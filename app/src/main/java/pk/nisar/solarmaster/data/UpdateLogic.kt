package pk.nisar.solarmaster.data

import java.security.MessageDigest

/** Pure helpers of the in-app update, kept apart from Android so they can be unit tested. */
object UpdateLogic {
    /** Release tags look like v1.0.17; the last number is the build number (the app's versionCode). */
    fun parseBuild(tag: String): Int? =
        Regex("""^v?\d+\.\d+\.(\d+)$""").find(tag.trim())?.groupValues?.get(1)?.toIntOrNull()

    fun isNewer(remote: Int, installed: Int) = remote > installed

    /** The workflow writes a line "sha256: <64 hex digits>" into the release notes. */
    fun parseSha(notes: String): String? =
        Regex("""sha256:\s*([0-9a-fA-F]{64})""", RegexOption.IGNORE_CASE).find(notes)?.groupValues?.get(1)?.lowercase()

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
