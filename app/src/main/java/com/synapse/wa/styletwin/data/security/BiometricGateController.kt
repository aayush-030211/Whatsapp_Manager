package com.synapse.wa.styletwin.data.security

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.synapse.wa.crypto.CryptoError
import com.synapse.wa.crypto.CryptoResult
import com.synapse.wa.crypto.KeyManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.crypto.Cipher
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/** Result returned by [BiometricGateController.authenticate]. */
sealed interface BiometricAuthResult {
    data object Authenticated : BiometricAuthResult

    data object Cancelled : BiometricAuthResult

    data object Unavailable : BiometricAuthResult

    data class Error(
        val errorCode: Int,
        val reason: String,
    ) : BiometricAuthResult
}

/** Result returned by [BiometricGateController.authenticateWithCryptoObject]. */
sealed interface BiometricCryptoAuthResult {
    data class Authenticated(
        val cryptoObject: BiometricPrompt.CryptoObject?,
    ) : BiometricCryptoAuthResult

    data object Cancelled : BiometricCryptoAuthResult

    data object Unavailable : BiometricCryptoAuthResult

    data object KeyInvalidated : BiometricCryptoAuthResult

    data class Error(
        val errorCode: Int,
        val reason: String,
    ) : BiometricCryptoAuthResult
}

/**
 * Hardware-backed biometric / device credential authentication gate using `KEK_BIOMETRIC`
 * and `BiometricPrompt.CryptoObject` when strong biometrics are enrolled, with clean
 * invalidation handling and device-credential fallback.
 */
@Singleton
class BiometricGateController private constructor(
    private val context: Context,
    private val keyManager: KeyManager?,
    marker: Int,
) {
    init {
        check(marker == 0)
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
        keyManager: KeyManager,
    ) : this(context, keyManager, 0)

    /** Convenience constructor for isolated unit tests without Hilt/KeyManager wiring. */
    constructor(context: Context) : this(context, null, 0)

    fun canAuthenticate(): Boolean {
        val mgr = BiometricManager.from(context)
        return mgr.canAuthenticate(ALLOWED_AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun canAuthenticateStrong(): Boolean {
        val mgr = BiometricManager.from(context)
        return mgr.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
            BiometricManager.BIOMETRIC_SUCCESS
    }

    suspend fun authenticate(
        activity: FragmentActivity,
        title: String = "UNLOCK STYLE TWIN DATA",
        subtitle: String = "Verify device identity to inspect encrypted Style DNA",
    ): BiometricAuthResult {
        val mgr = BiometricManager.from(activity)
        if (mgr.canAuthenticate(ALLOWED_AUTHENTICATORS) != BiometricManager.BIOMETRIC_SUCCESS) {
            return BiometricAuthResult.Unavailable
        }

        val km = keyManager
        if (km != null && canAuthenticateStrong()) {
            when (val cipherRes = km.createBiometricUnlockCipher()) {
                is CryptoResult.Success -> {
                    return when (
                        val cryptoRes =
                            authenticateWithCryptoObject(
                                activity = activity,
                                cipher = cipherRes.value,
                                title = title,
                                subtitle = subtitle,
                            )
                    ) {
                        is BiometricCryptoAuthResult.Authenticated -> BiometricAuthResult.Authenticated
                        BiometricCryptoAuthResult.Cancelled -> BiometricAuthResult.Cancelled
                        BiometricCryptoAuthResult.Unavailable -> BiometricAuthResult.Unavailable
                        BiometricCryptoAuthResult.KeyInvalidated ->
                            BiometricAuthResult.Error(
                                BIOMETRIC_ERROR_KEY_INVALIDATED,
                                "Biometric key invalidated; re-provision required",
                            )
                        is BiometricCryptoAuthResult.Error ->
                            BiometricAuthResult.Error(cryptoRes.errorCode, cryptoRes.reason)
                    }
                }
                is CryptoResult.Failure -> {
                    val err = cipherRes.error
                    if (err is CryptoError.KeyInvalidated) {
                        return BiometricAuthResult.Error(
                            BIOMETRIC_ERROR_KEY_INVALIDATED,
                            "Biometric key invalidated; re-authenticate to recover",
                        )
                    }
                }
            }
        }

        return authenticateCredentialFallback(activity, title, subtitle)
    }

    /**
     * Prompts the user with a hardware-bound `BiometricPrompt.CryptoObject(cipher)` so OS
     * keystore authorization is cryptographically required to unlock sensitive operations.
     */
    suspend fun authenticateWithCryptoObject(
        activity: FragmentActivity,
        cipher: Cipher,
        title: String = "AUTHORIZE CRYPTOGRAPHIC OPERATION",
        subtitle: String = "Hardware biometric confirmation required",
    ): BiometricCryptoAuthResult {
        val mgr = BiometricManager.from(activity)
        if (mgr.canAuthenticate(STRONG_OR_CREDENTIAL) != BiometricManager.BIOMETRIC_SUCCESS) {
            return BiometricCryptoAuthResult.Unavailable
        }

        return suspendCancellableCoroutine { cont ->
            val executor = ContextCompat.getMainExecutor(activity)
            val callback =
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (cont.isActive) {
                            cont.resume(BiometricCryptoAuthResult.Authenticated(result.cryptoObject))
                        }
                    }

                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence,
                    ) {
                        if (!cont.isActive) return
                        if (errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                            errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                        ) {
                            cont.resume(BiometricCryptoAuthResult.Cancelled)
                        } else {
                            cont.resume(BiometricCryptoAuthResult.Error(errorCode, errString.toString()))
                        }
                    }
                }

            val prompt = BiometricPrompt(activity, executor, callback)
            val info =
                BiometricPrompt.PromptInfo.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setAllowedAuthenticators(STRONG_OR_CREDENTIAL)
                    .build()

            cont.invokeOnCancellation { prompt.cancelAuthentication() }
            runCatching {
                prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
            }.onFailure {
                if (cont.isActive) {
                    cont.resume(BiometricCryptoAuthResult.KeyInvalidated)
                }
            }
        }
    }

    private suspend fun authenticateCredentialFallback(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
    ): BiometricAuthResult =
        suspendCancellableCoroutine { cont ->
            val executor = ContextCompat.getMainExecutor(activity)
            val callback =
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (cont.isActive) cont.resume(BiometricAuthResult.Authenticated)
                    }

                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence,
                    ) {
                        if (!cont.isActive) return
                        if (errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                            errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                        ) {
                            cont.resume(BiometricAuthResult.Cancelled)
                        } else {
                            cont.resume(BiometricAuthResult.Error(errorCode, errString.toString()))
                        }
                    }
                }

            val prompt = BiometricPrompt(activity, executor, callback)
            val info =
                BiometricPrompt.PromptInfo.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setAllowedAuthenticators(ALLOWED_AUTHENTICATORS)
                    .build()

            cont.invokeOnCancellation { prompt.cancelAuthentication() }
            prompt.authenticate(info)
        }

    companion object {
        const val BIOMETRIC_ERROR_KEY_INVALIDATED = -1001

        const val STRONG_OR_CREDENTIAL =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL

        const val ALLOWED_AUTHENTICATORS =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
    }
}
