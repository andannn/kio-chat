package me.andannn.kio.chat

import android.content.Context
import android.os.Build
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.fragment.app.FragmentActivity
import kio.chat.domain.AttestationObject
import kio.chat.domain.AuthenticationAuthenticatorResponse
import kio.chat.domain.CollectedClientData
import kio.chat.domain.CoseEc2Key
import kio.chat.domain.RegistrationAuthenticatorResponse
import kio.chat.domain.WebAuthnAuthenticationResponse
import kio.chat.domain.WebAuthnRegistrationResponse
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.andannn.kio.chat.util.EcPublicKeyCoordinates
import me.andannn.kio.chat.util.createEcdsaSignature
import me.andannn.kio.chat.util.deleteKeyStoreEntry
import me.andannn.kio.chat.util.generateHardwareEcKeyPair
import me.andannn.kio.chat.util.generateRandomBytes
import me.andannn.kio.chat.util.hasKeyStoreEntry
import me.andannn.kio.chat.util.sha256
import me.andannn.kio.chat.util.signWithEcdsa
import timber.log.Timber
import java.security.Signature
import kotlin.coroutines.resume

private const val TAG = "PasskeyManager"
private const val KEY_ALIAS_PREFIX = "kio_passkey_"
private const val PREFS_NAME = "kio_passkeys"
private const val KEY_CREDENTIAL_IDS = "credential_ids"
private const val KEY_SIGN_COUNT_PREFIX = "sign_count_"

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
     * Creates and registers a hardware-backed Passkey using AndroidKeyStore + BiometricPrompt.
     */
    suspend fun createPasskey(
        activityContext: Context,
        label: String = Build.MODEL.orEmpty(),
    ): PasskeyResult {
        val activity = activityContext as? FragmentActivity
            ?: return PasskeyResult.Failed(message = "当前界面不支持生物识别验证")

        val biometricError = checkBiometricAvailable(activity)
        if (biometricError != null) {
            return PasskeyResult.Failed(message = biometricError)
        }

        val (optionsJson, optionsError) = service.getPasskeyRegisterOptions()
        if (optionsError != null || optionsJson == null) {
            Timber.tag(TAG).w("Failed to fetch passkey register options: %s", optionsError)
            return PasskeyResult.Failed(error = optionsError)
        }

        val (challenge, rpId) = parseRegisterOptions(optionsJson) ?: run {
            Timber.tag(TAG).w("Invalid passkey register options")
            return PasskeyResult.Failed(message = "无效的注册参数")
        }

        val authenticated = authenticateBiometric(
            activity = activity,
            title = "绑定通行密钥",
            subtitle = "验证生物识别以在本地安全芯片生成通行密钥",
            cryptoObject = null,
        )
        if (!authenticated) {
            return PasskeyResult.Cancelled
        }

        val credentialIdBytes = generateRandomBytes(32)
        val credentialId = encodeBase64Url(credentialIdBytes)

        val registrationJson = try {
            val publicKey = generateHardwareEcKeyPair(KEY_ALIAS_PREFIX + credentialId)
            buildRegistrationResponseJson(
                credentialId = credentialId,
                credentialIdBytes = credentialIdBytes,
                challenge = challenge,
                rpId = rpId,
                publicKey = publicKey,
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to generate hardware passkey")
            deleteKeyStoreEntry(KEY_ALIAS_PREFIX + credentialId)
            return PasskeyResult.Failed(message = "生成通行密钥失败")
        }

        val (_, verifyError) = service.verifyPasskeyRegister(
            challenge = challenge,
            responseJson = registrationJson,
            label = label,
        )
        if (verifyError != null) {
            Timber.tag(TAG).w("Failed to verify passkey registration on server: %s", verifyError)
            deleteKeyStoreEntry(KEY_ALIAS_PREFIX + credentialId)
            return PasskeyResult.Failed(error = verifyError)
        }

        saveLocalCredentialId(activity, credentialId)
        Timber.tag(TAG).d("Hardware passkey registered successfully")
        return PasskeyResult.Success
    }

    /**
     * Prompts BiometricPrompt to sign the login challenge using the locally stored hardware Passkey.
     */
    suspend fun signInWithPasskey(activityContext: Context): PasskeyResult {
        val activity = activityContext as? FragmentActivity
            ?: return PasskeyResult.Failed(message = "当前界面不支持生物识别验证")

        val credentialId = findAvailableLocalCredentialId(activity)
            ?: return PasskeyResult.NoCredential

        val biometricError = checkBiometricAvailable(activity)
        if (biometricError != null) {
            return PasskeyResult.Failed(message = biometricError)
        }

        val signature = try {
            createEcdsaSignature(KEY_ALIAS_PREFIX + credentialId)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to initialize ECDSA signature")
            return PasskeyResult.Failed(message = "初始化通行密钥签名失败")
        } ?: run {
            removeLocalPasskey(activity, credentialId)
            return PasskeyResult.NoCredential
        }

        val (optionsJson, optionsError) = service.getPasskeyLoginOptions()
        if (optionsError != null || optionsJson == null) {
            Timber.tag(TAG).w("Failed to fetch passkey login options: %s", optionsError)
            return PasskeyResult.Failed(error = optionsError)
        }

        val (challenge, rpId) = parseLoginOptions(optionsJson) ?: run {
            Timber.tag(TAG).w("Invalid passkey login options")
            return PasskeyResult.Failed(message = "无效的登录参数")
        }

        val verifiedSignature = authenticateBiometricWithCrypto(
            activity = activity,
            title = "通行密钥登录",
            subtitle = "验证生物识别以登录 Kio Chat",
            cryptoObject = BiometricPrompt.CryptoObject(signature),
        ) ?: return PasskeyResult.Cancelled

        val nextSignCount = incrementLocalSignCount(activity, credentialId)
        val authResponseJson = try {
            buildAuthenticationResponseJson(
                credentialId = credentialId,
                challenge = challenge,
                rpId = rpId,
                signCount = nextSignCount,
                signature = verifiedSignature,
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to sign passkey assertion")
            return PasskeyResult.Failed(message = "通行密钥签名失败")
        }

        val (_, verifyError) = service.verifyPasskeyLogin(
            challenge = challenge,
            responseJson = authResponseJson,
        )
        if (verifyError != null) {
            Timber.tag(TAG).w("Failed to verify passkey login on server: %s", verifyError)
            return PasskeyResult.Failed(error = verifyError)
        }

        Timber.tag(TAG).d("Hardware passkey sign-in succeeded")
        return PasskeyResult.Success
    }

    fun removeLocalPasskey(context: Context, credentialId: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getStringSet(KEY_CREDENTIAL_IDS, emptySet()).orEmpty().toMutableSet()
        current.remove(credentialId)
        prefs.edit {
            putStringSet(KEY_CREDENTIAL_IDS, current)
            remove(KEY_SIGN_COUNT_PREFIX + credentialId)
        }
        deleteKeyStoreEntry(KEY_ALIAS_PREFIX + credentialId)
    }

    private fun checkBiometricAvailable(context: Context): String? {
        val manager = BiometricManager.from(context)
        return when (manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS -> null
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> "当前设备不支持强生物识别"
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> "请先在系统设置中录入指纹或面容"
            else -> "生物识别暂不可用"
        }
    }

    private fun saveLocalCredentialId(context: Context, credentialId: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getStringSet(KEY_CREDENTIAL_IDS, emptySet()).orEmpty().toMutableSet()
        current.add(credentialId)
        prefs.edit { putStringSet(KEY_CREDENTIAL_IDS, current) }
    }

    private fun findAvailableLocalCredentialId(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(KEY_CREDENTIAL_IDS, emptySet()).orEmpty()
        return ids.lastOrNull { hasKeyStoreEntry(KEY_ALIAS_PREFIX + it) }
    }

    private fun incrementLocalSignCount(context: Context, credentialId: String): Long {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = prefs.getLong(KEY_SIGN_COUNT_PREFIX + credentialId, 0L) + 1L
        prefs.edit { putLong(KEY_SIGN_COUNT_PREFIX + credentialId, next) }
        return next
    }

    private fun parseRegisterOptions(optionsJson: String): Pair<String, String>? =
        runCatching {
            val obj = Json.parseToJsonElement(optionsJson).jsonObject
            val challenge = obj["challenge"]?.jsonPrimitive?.content ?: return null
            val rpId = obj["rp"]?.jsonObject?.get("id")?.jsonPrimitive?.content ?: return null
            challenge to rpId
        }.getOrNull()

    private fun parseLoginOptions(optionsJson: String): Pair<String, String>? =
        runCatching {
            val obj = Json.parseToJsonElement(optionsJson).jsonObject
            val challenge = obj["challenge"]?.jsonPrimitive?.content ?: return null
            val rpId = obj["rpId"]?.jsonPrimitive?.content ?: return null
            challenge to rpId
        }.getOrNull()
}

private suspend fun authenticateBiometricWithCrypto(
    activity: FragmentActivity,
    title: String,
    subtitle: String,
    cryptoObject: BiometricPrompt.CryptoObject,
): Signature? = suspendCancellableCoroutine { cont ->
    val executor = ContextCompat.getMainExecutor(activity)
    val prompt = BiometricPrompt(
        activity,
        executor,
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (cont.isActive) cont.resume(result.cryptoObject?.signature)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                Timber.tag(TAG).d("Biometric error (%d): %s", errorCode, errString)
                if (cont.isActive) cont.resume(null)
            }
        },
    )
    val info = BiometricPrompt.PromptInfo.Builder()
        .setTitle(title)
        .setSubtitle(subtitle)
        .setNegativeButtonText("取消")
        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        .build()
    prompt.authenticate(info, cryptoObject)
}

private suspend fun authenticateBiometric(
    activity: FragmentActivity,
    title: String,
    subtitle: String,
    cryptoObject: BiometricPrompt.CryptoObject?,
): Boolean = suspendCancellableCoroutine { cont ->
    val executor = ContextCompat.getMainExecutor(activity)
    val prompt = BiometricPrompt(
        activity,
        executor,
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (cont.isActive) cont.resume(true)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                Timber.tag(TAG).d("Biometric error (%d): %s", errorCode, errString)
                if (cont.isActive) cont.resume(false)
            }
        },
    )
    val info = BiometricPrompt.PromptInfo.Builder()
        .setTitle(title)
        .setSubtitle(subtitle)
        .setNegativeButtonText("取消")
        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        .build()
    if (cryptoObject != null) {
        prompt.authenticate(info, cryptoObject)
    } else {
        prompt.authenticate(info)
    }
}

@OptIn(ExperimentalSerializationApi::class)
private fun buildRegistrationResponseJson(
    credentialId: String,
    credentialIdBytes: ByteArray,
    challenge: String,
    rpId: String,
    publicKey: EcPublicKeyCoordinates,
): String {
    val clientData = CollectedClientData(
        type = "webauthn.create",
        challenge = challenge,
        origin = "https://$rpId",
    )
    val clientDataBytes = Json.encodeToString(clientData).encodeToByteArray()

    val coseKeyBytes = Cbor.encodeToByteArray(
        CoseEc2Key(
            kty = 2L,
            alg = -7L,
            crv = 1L,
            x = publicKey.x,
            y = publicKey.y,
        )
    )

    val rpIdHash = sha256(rpId.encodeToByteArray())
    val authData = ByteArray(37 + 16 + 2 + credentialIdBytes.size + coseKeyBytes.size)
    rpIdHash.copyInto(authData, 0)
    authData[32] = 0x45.toByte() // UP (0x01) | UV (0x04) | AT (0x40)
    // signCount [33..36] = 0, AAGUID [37..52] = 0
    authData[53] = ((credentialIdBytes.size shr 8) and 0xFF).toByte()
    authData[54] = (credentialIdBytes.size and 0xFF).toByte()
    credentialIdBytes.copyInto(authData, 55)
    coseKeyBytes.copyInto(authData, 55 + credentialIdBytes.size)

    val attestationBytes = Cbor.encodeToByteArray(AttestationObject(authData = authData))

    val payload = WebAuthnRegistrationResponse(
        id = credentialId,
        rawId = credentialId,
        response = RegistrationAuthenticatorResponse(
            clientDataJSON = encodeBase64Url(clientDataBytes),
            attestationObject = encodeBase64Url(attestationBytes),
        ),
    )
    return Json.encodeToString(payload)
}

private fun buildAuthenticationResponseJson(
    credentialId: String,
    challenge: String,
    rpId: String,
    signCount: Long,
    signature: Signature,
): String {
    val clientData = CollectedClientData(
        type = "webauthn.get",
        challenge = challenge,
        origin = "https://$rpId",
    )
    val clientDataBytes = Json.encodeToString(clientData).encodeToByteArray()
    val clientDataHash = sha256(clientDataBytes)

    val rpIdHash = sha256(rpId.encodeToByteArray())
    val authData = ByteArray(37)
    rpIdHash.copyInto(authData, 0)
    authData[32] = 0x05.toByte() // UP (0x01) | UV (0x04)
    authData[33] = ((signCount shr 24) and 0xFF).toByte()
    authData[34] = ((signCount shr 16) and 0xFF).toByte()
    authData[35] = ((signCount shr 8) and 0xFF).toByte()
    authData[36] = (signCount and 0xFF).toByte()

    val derSig = signWithEcdsa(signature, authData + clientDataHash)

    val payload = WebAuthnAuthenticationResponse(
        id = credentialId,
        rawId = credentialId,
        response = AuthenticationAuthenticatorResponse(
            clientDataJSON = encodeBase64Url(clientDataBytes),
            authenticatorData = encodeBase64Url(authData),
            signature = encodeBase64Url(derSig),
        ),
    )
    return Json.encodeToString(payload)
}

private fun encodeBase64Url(bytes: ByteArray): String =
    Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)