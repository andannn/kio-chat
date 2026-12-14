package me.andannn.kio.chat

import android.content.Context
import android.os.Build
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber

private const val TAG = "PasskeyManager"

sealed interface PasskeyResult {
    data object Success : PasskeyResult
    data object Cancelled : PasskeyResult
    data object NoCredential : PasskeyResult
    data class Failed(val error: ApiError? = null, val message: String? = null) : PasskeyResult
}

class PasskeyManager(
    private val service: ChatService,
) {
    /**
     * Creates and registers a Passkey via Android CredentialManager (system / 3rd-party password manager).
     * [activityContext] must be an Activity Context so Credential Manager can display the system UI.
     */
    suspend fun createPasskey(
        activityContext: Context,
        label: String = Build.MODEL.orEmpty(),
    ): PasskeyResult {
        val (optionsJson, optionsError) = service.getPasskeyRegisterOptions()
        if (optionsError != null || optionsJson == null) {
            Timber.tag(TAG).w("Failed to fetch passkey register options: %s", optionsError)
            return PasskeyResult.Failed(error = optionsError)
        }

        val challenge = extractChallenge(optionsJson) ?: run {
            Timber.tag(TAG).w("Missing challenge in passkey register options")
            return PasskeyResult.Failed(message = "无效的注册参数")
        }

        val response = try {
            val credentialManager = CredentialManager.create(activityContext)
            val request = CreatePublicKeyCredentialRequest(requestJson = optionsJson)
            credentialManager.createCredential(activityContext, request) as? CreatePublicKeyCredentialResponse
        } catch (_: CreateCredentialCancellationException) {
            Timber.tag(TAG).d("Passkey creation cancelled by user")
            return PasskeyResult.Cancelled
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to create passkey")
            return PasskeyResult.Failed(message = "绑定通行密钥失败")
        } ?: return PasskeyResult.Failed(message = "未获取到通行密钥响应")

        val (_, verifyError) = service.verifyPasskeyRegister(
            challenge = challenge,
            responseJson = response.registrationResponseJson,
            label = label,
        )
        if (verifyError != null) {
            Timber.tag(TAG).w("Failed to verify passkey registration on server: %s", verifyError)
            return PasskeyResult.Failed(error = verifyError)
        }

        Timber.tag(TAG).d("Passkey registered successfully")
        return PasskeyResult.Success
    }

    /**
     * Prompts the user to sign in using a Passkey via Android CredentialManager.
     * [activityContext] must be an Activity Context so Credential Manager can display the system UI.
     */
    suspend fun signInWithPasskey(activityContext: Context): PasskeyResult {
        val (optionsJson, optionsError) = service.getPasskeyLoginOptions()
        if (optionsError != null || optionsJson == null) {
            Timber.tag(TAG).w("Failed to fetch passkey login options: %s", optionsError)
            return PasskeyResult.Failed(error = optionsError)
        }

        val challenge = extractChallenge(optionsJson) ?: run {
            Timber.tag(TAG).w("Missing challenge in passkey login options")
            return PasskeyResult.Failed(message = "无效的登录参数")
        }

        val credential = try {
            val credentialManager = CredentialManager.create(activityContext)
            val request = GetCredentialRequest(
                listOf(GetPublicKeyCredentialOption(optionsJson))
            )
            val result = credentialManager.getCredential(activityContext, request)
            result.credential as? PublicKeyCredential
        } catch (e: GetCredentialCancellationException) {
            Timber.tag(TAG).d(e, "Passkey sign-in cancelled: %s", e.errorMessage)
            return PasskeyResult.Cancelled
        } catch (_: NoCredentialException) {
            Timber.tag(TAG).d("No passkey found")
            return PasskeyResult.NoCredential
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to get passkey")
            return PasskeyResult.Failed(message = "获取通行密钥失败")
        } ?: return PasskeyResult.Failed(message = "未获取到通行密钥凭证")

        val (_, verifyError) = service.verifyPasskeyLogin(
            challenge = challenge,
            responseJson = credential.authenticationResponseJson,
        )
        if (verifyError != null) {
            Timber.tag(TAG).w("Failed to verify passkey login on server: %s", verifyError)
            return PasskeyResult.Failed(error = verifyError)
        }

        Timber.tag(TAG).d("Passkey sign-in succeeded")
        return PasskeyResult.Success
    }

    private fun extractChallenge(optionsJson: String): String? =
        runCatching {
            Json.parseToJsonElement(optionsJson).jsonObject["challenge"]?.jsonPrimitive?.content
        }.getOrNull()
}
