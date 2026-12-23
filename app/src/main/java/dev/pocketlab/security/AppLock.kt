package dev.pocketlab.security

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Optional app lock (Settings → Security → Fingerprint lock). Locked when the app starts and after
 * [GRACE_MS] in the background. Fingerprint or face, with the phone's PIN/pattern as the fallback,
 * so a failed sensor never locks you out of your own lab.
 */
object AppLock {
    const val GRACE_MS = 60_000L
    private const val ALLOWED = BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    private val _locked = MutableStateFlow(false)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()
    @Volatile private var backgroundAt = 0L

    /** Process start: locked if the lock is on. */
    fun start(enabled: Boolean) { _locked.value = enabled }

    fun wentToBackground(now: Long = System.currentTimeMillis()) { backgroundAt = now }

    /** Back in front: lock again if it was away longer than the grace period. */
    fun cameToForeground(enabled: Boolean, now: Long = System.currentTimeMillis()) {
        if (enabled && backgroundAt > 0 && now - backgroundAt > GRACE_MS) _locked.value = true
        backgroundAt = 0
    }

    fun unlock() { _locked.value = false }

    /** Turning the lock off unlocks; turning it on doesn't lock (you just proved it's you). */
    fun setEnabled(enabled: Boolean) { if (!enabled) _locked.value = false }

    /** Null when the phone can prompt; otherwise why not, in plain words. */
    fun unavailableReason(context: Context): String? = when (BiometricManager.from(context).canAuthenticate(ALLOWED)) {
        BiometricManager.BIOMETRIC_SUCCESS -> null
        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> "Set up a fingerprint, face or screen lock in the phone's settings first."
        BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE, BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> "This phone has no fingerprint or screen lock available."
        BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> "The phone needs a security update before it can use the fingerprint sensor."
        else -> "The phone can't confirm it's you right now."
    }

    /** Shows the system prompt. [onResult] gets true on success, or false with the reason (null if cancelled). */
    fun prompt(activity: FragmentActivity, title: String, subtitle: String, onResult: (Boolean, String?) -> Unit) {
        val p = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onResult(true, null)
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                val cancelled = errorCode == BiometricPrompt.ERROR_USER_CANCELED || errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                    errorCode == BiometricPrompt.ERROR_CANCELED
                onResult(false, if (cancelled) null else errString.toString())
            }
        })
        p.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle(title).setSubtitle(subtitle).setAllowedAuthenticators(ALLOWED).build())
    }
}
