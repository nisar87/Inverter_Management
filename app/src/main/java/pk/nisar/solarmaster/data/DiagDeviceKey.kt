package pk.nisar.solarmaster.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import pk.nisar.solarmaster.core.DiagSigner
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Audit item 5: this phone's diagnostic signing key, an EC P-256 key in the Android Keystore. It never leaves the phone and is not
 * used for anything else (not for archives, the vault, the server or updates). Null when the Keystore is unavailable: then nothing
 * is sealed, and diagnostics stay in the bounded spool.
 */
object DiagDeviceKey {
    private const val ALIAS = "solar_master_diag_device"

    fun signer(): DiagSigner? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(ALIAS)) KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256).build())
        }.generateKeyPair()
        val priv = ks.getKey(ALIAS, null) as PrivateKey
        val pub = ks.getCertificate(ALIAS).publicKey.encoded
        object : DiagSigner {
            override val publicKey: ByteArray = pub
            override fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run { initSign(priv); update(data); sign() }
        }
    }.getOrNull()
}
