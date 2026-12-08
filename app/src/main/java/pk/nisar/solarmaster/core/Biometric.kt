package pk.nisar.solarmaster.core

import android.content.Context
import android.content.ContextWrapper
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/** Fingerprint / face unlock for inverter changes. The passcode always remains as the fallback. */
object Biometric {
    private const val AUTH = BiometricManager.Authenticators.BIOMETRIC_STRONG

    fun available(ctx: Context): Boolean =
        BiometricManager.from(ctx).canAuthenticate(AUTH) == BiometricManager.BIOMETRIC_SUCCESS

    private fun activity(ctx: Context): FragmentActivity? {
        var c: Context? = ctx
        while (c is ContextWrapper) { if (c is FragmentActivity) return c; c = c.baseContext }
        return null
    }

    /** Shows the system prompt. [onFail] is called when the user cancels or it is not possible. */
    fun prompt(ctx: Context, onOk: () -> Unit, onFail: () -> Unit) {
        val act = activity(ctx) ?: return onFail()
        val cb = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onOk()
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onFail()
        }
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Confirm it is you")
            .setSubtitle("Needed to change inverter settings")
            .setAllowedAuthenticators(AUTH)
            .setNegativeButtonText("Use passcode")
            .build()
        BiometricPrompt(act, ContextCompat.getMainExecutor(ctx), cb).authenticate(info)
    }
}
