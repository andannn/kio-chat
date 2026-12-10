package me.andannn.kio.chat

import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CreateRestoreCredentialRequest
import androidx.credentials.CreateRestoreCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetRestoreCredentialOption
import androidx.credentials.RestoreCredential
import androidx.credentials.exceptions.NoCredentialException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import androidx.core.content.edit

private const val TAG = "RestoreCredentialMgr"
private const val PREFS_NAME = "restore_credential"
private const val KEY_HAS_RESTORE_KEY = "has_restore_key"

class RestoreCredentialManager(
    private val context: Context,
    private val service: ChatService,
) {
    private val credentialManager by lazy { CredentialManager.create(context) }
    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    /**
     * Ensures a Restore Key exists for an already signed-in user (e.g. after app upgrade).
     * Skips immediately if one has already been registered on this device.
     */
    suspend fun ensureRestoreKey() {
        if (prefs.getBoolean(KEY_HAS_RESTORE_KEY, false)) return
        createRestoreKey()
    }

    /**
     * Creates and registers a Restore Key for the currently signed-in user.
     * Best-effort: failures are logged and never block normal sign-in flow.
     */
    suspend fun createRestoreKey() {
        val (optionsJson, optionsError) = service.getRestoreRegisterOptions()
        if (optionsError != null || optionsJson == null) {
            Timber.tag(TAG).w("Failed to fetch restore register options: %s", optionsError)
            return
        }

        val challenge = extractChallenge(optionsJson) ?: run {
            Timber.tag(TAG).w("Missing challenge in restore register options")
            return
        }

        val response = try {
            val request = CreateRestoreCredentialRequest(
                requestJson = optionsJson,
                isCloudBackupEnabled = true,
            )
            credentialManager.createCredential(context, request) as? CreateRestoreCredentialResponse
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to create restore credential")
            return
        } ?: return

        val (_, verifyError) = service.verifyRestoreRegister(
            challenge = challenge,
            responseJson = response.responseJson,
        )
        if (verifyError != null) {
            Timber.tag(TAG).w("Failed to verify restore credential on server: %s", verifyError)
        } else {
            prefs.edit { putBoolean(KEY_HAS_RESTORE_KEY, true) }
            Timber.tag(TAG).d("Restore credential registered successfully")
        }
    }

    /**
     * Attempts zero-tap sign-in restoration on app launch when no valid session cookie exists.
     * Returns true if a new session cookie was successfully established.
     */
    suspend fun tryRestoreSignIn(): Boolean {
        val (optionsJson, optionsError) = service.getRestoreLoginOptions()
        if (optionsError != null || optionsJson == null) {
            Timber.tag(TAG).w("Failed to fetch restore login options: %s", optionsError)
            return false
        }

        val challenge = extractChallenge(optionsJson) ?: return false

        val credential = try {
            val request = GetCredentialRequest(
                listOf(GetRestoreCredentialOption(optionsJson))
            )
            val result = credentialManager.getCredential(context, request)
            result.credential as? RestoreCredential
        } catch (_: NoCredentialException) {
            Timber.tag(TAG).d("No restore credential found on device")
            return false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to get restore credential")
            return false
        } ?: return false

        val (_, verifyError) = service.verifyRestoreLogin(
            challenge = challenge,
            responseJson = credential.authenticationResponseJson,
        )
        if (verifyError != null) {
            Timber.tag(TAG).w("Failed to verify restore login on server: %s", verifyError)
            return false
        }

        prefs.edit { putBoolean(KEY_HAS_RESTORE_KEY, true) }
        Timber.tag(TAG).d("Zero-tap sign-in restoration succeeded")
        return true
    }

    /**
     * Clears the locally stored Restore Key on explicit user sign-out.
     */
    suspend fun clearRestoreKey() {
        prefs.edit { putBoolean(KEY_HAS_RESTORE_KEY, false) }
        try {
            credentialManager.clearCredentialState(
                ClearCredentialStateRequest(
                    ClearCredentialStateRequest.TYPE_CLEAR_RESTORE_CREDENTIAL
                )
            )
            Timber.tag(TAG).d("Restore credential cleared")
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to clear restore credential")
        }
    }

    private fun extractChallenge(optionsJson: String): String? =
        runCatching {
            Json.parseToJsonElement(optionsJson).jsonObject["challenge"]?.jsonPrimitive?.content
        }.getOrNull()
}
