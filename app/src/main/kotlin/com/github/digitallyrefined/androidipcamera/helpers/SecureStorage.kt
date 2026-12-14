// androidx.security:security-crypto 1.1.0 deprecates EncryptedSharedPreferences
// and MasterKey. Replacing them with a Tink/DataStore setup is a separate
// migration; suppress the warnings until then so -PstrictChecks stays green.
@file:Suppress("DEPRECATION")

package com.github.digitallyrefined.androidipcamera.helpers

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Narrow view of the encrypted preference file.
 *
 * Keeping this separate from [SecureStorage] lets unit tests inject a store that fails the way a
 * broken or unavailable keystore does, without an Android runtime.
 */
internal interface SecureStore {
    fun get(key: String): String?
    fun put(key: String, value: String?): Boolean
    fun remove(key: String)
    fun contains(key: String): Boolean
}

private class SharedPreferencesStore(private val prefs: SharedPreferences) : SecureStore {
    override fun get(key: String): String? = prefs.getString(key, null)

    @SuppressLint("UseKtx")
    override fun put(key: String, value: String?): Boolean =
        prefs.edit().putString(key, value).commit()

    override fun remove(key: String) {
        prefs.edit { remove(key) }
    }

    override fun contains(key: String): Boolean = prefs.contains(key)
}

/** Default failure reporter: app log for the UI, logcat for developers. Never gets secret values. */
private fun reportSecureStorageFailure(message: String, error: Throwable?) {
    AppLog.record(AppLogSource.APP, message)
    if (error != null) {
        Log.e("SecureStorage", message, error)
    } else {
        Log.w("SecureStorage", message)
    }
}

/**
 * Retries opening encrypted storage without clearing the existing encrypted file or keystore key.
 * A transient keystore failure must not destroy credentials; only the final fail-closed result is
 * reported through [report].
 */
internal class SecureStoreOpener(
    private val openStorage: () -> SecureStore,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val warn: (String, Exception) -> Unit = { message, error ->
        Log.w("SecureStorage", message, error)
    },
    private val report: (String, Throwable?) -> Unit = ::reportSecureStorageFailure,
) {
    fun open(): SecureStore? {
        var lastException: Exception? = null
        for ((attempt, delayMs) in RETRY_DELAYS_MS.withIndex()) {
            if (delayMs > 0L) {
                try {
                    sleep(delayMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    lastException = e
                    break
                }
            }
            try {
                return openStorage()
            } catch (e: Exception) {
                lastException = e
                warn(
                    "Failed to open encrypted preferences (attempt ${attempt + 1}/${RETRY_DELAYS_MS.size})",
                    e,
                )
            }
        }
        report(
            "Secure storage unavailable: existing credentials were left untouched; " +
                "authentication stays enforced and rejects connections until it recovers",
            lastException,
        )
        return null
    }

    companion object {
        /** Initial attempt followed by short backoffs for a busy keystore. */
        val RETRY_DELAYS_MS: List<Long> = listOf(0L, 100L, 200L, 300L)
    }
}

/**
 * Credential storage that fails closed.
 *
 * When the encrypted preference file cannot be opened, or a read/write throws because the keystore
 * key is gone or invalid, this class reports the failure and behaves as if no credential is
 * configured. It never falls back to plaintext SharedPreferences and never deletes the encrypted
 * preferences or keystore key on a transient failure: credentials are either stored encrypted or
 * not stored at all.
 */
class SecureStorage internal constructor(
    private val store: SecureStore?,
    private val report: (String, Throwable?) -> Unit = ::reportSecureStorageFailure,
) {
    constructor(context: Context) : this(createEncryptedStore(context))

    /** False when encrypted storage could not be opened; credentials are then neither read nor written. */
    val isAvailable: Boolean get() = store != null

    private var unavailableReported = false
    private var readFailureReported = false

    companion object {
        private const val TAG = "SecureStorage"
        private val initializationLock = Any()

        // Keys for sensitive data
        const val KEY_USERNAME = "secure_username"
        const val KEY_PASSWORD = "secure_password"
        const val KEY_VIEW_ONLY_USERNAME = "secure_view_only_username"
        const val KEY_VIEW_ONLY_PASSWORD = "secure_view_only_password"
        const val KEY_CERT_PASSWORD = "secure_cert_password"
        const val KEY_JWT_SECRET = "secure_jwt_secret"
        const val KEY_FTP_PASSWORD = "secure_ftp_password"

        private fun openEncryptedPreferences(context: Context): SharedPreferences {
            // minSdk 24 means AndroidX Security (API 23+) is always available.
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            return EncryptedSharedPreferences.create(
                context,
                "secure_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }

        private fun createEncryptedStore(context: Context): SecureStore? = synchronized(initializationLock) {
            // Never delete secure_prefs.xml or the master key here: an unavailable/locked keystore
            // can fail transiently, and wiping it would permanently destroy saved credentials.
            SecureStoreOpener(
                openStorage = { SharedPreferencesStore(openEncryptedPreferences(context)) },
            ).open()
        }
    }

    // Store sensitive data securely
    // KTX's edit() helper cannot surface commit()'s Boolean result, but callers depend on it.
    @SuppressLint("UseKtx")
    fun putSecureString(key: String, value: String?): Boolean {
        val target = store ?: run {
            reportUnavailable(key)
            return false
        }
        return try {
            target.put(key, value)
        } catch (e: Exception) {
            // Never log the value: key names only.
            report("Secure storage write failed for $key; the credential was not saved", e)
            false
        }
    }

    // Retrieve sensitive data securely
    fun getSecureString(key: String, defaultValue: String? = null): String? {
        val target = store ?: run {
            reportUnavailable(key)
            return defaultValue
        }
        return try {
            val stored = target.get(key)
            if (stored != null && stored.isNotEmpty()) stored else defaultValue
        } catch (e: Exception) {
            // Treat unreadable credentials as "not configured" so servers reject clients instead
            // of authenticating against an empty or guessed value. Never log the value.
            if (!readFailureReported) {
                readFailureReported = true
                report("Secure storage read failed; credentials are treated as not configured", e)
            }
            defaultValue
        }
    }

    // Remove sensitive data
    fun removeSecureString(key: String) {
        val target = store ?: run {
            reportUnavailable(key)
            return
        }
        try {
            target.remove(key)
        } catch (e: Exception) {
            report("Secure storage removal failed for $key", e)
        }
    }

    // Check if secure storage contains a key
    fun containsSecureString(key: String): Boolean {
        val target = store ?: run {
            reportUnavailable(key)
            return false
        }
        return try {
            target.contains(key)
        } catch (e: Exception) {
            report("Secure storage lookup failed for $key; treating it as absent", e)
            false
        }
    }

    /** Reports once per instance; the app log collapses repeated identical lines. */
    private fun reportUnavailable(key: String) {
        if (!unavailableReported) {
            unavailableReported = true
            report("Secure storage unavailable; refusing to access $key", null)
        }
    }
}
