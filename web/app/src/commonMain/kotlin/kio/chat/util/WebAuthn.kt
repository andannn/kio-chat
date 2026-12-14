package kio.chat.util

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDSA
import dev.whyoleg.cryptography.algorithms.SHA256 as CryptoSHA256
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.cbor.CborLabel
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.io.encoding.Base64

internal val Base64UrlNoPadding = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

internal val webAuthnJson = Json { ignoreUnknownKeys = true }

@Serializable
internal data class WebAuthnRegistrationResponse(
    val id: String,
    val rawId: String? = null,
    val type: String = "public-key",
    val response: RegistrationAuthenticatorResponse,
)

@Serializable
internal data class RegistrationAuthenticatorResponse(
    val clientDataJSON: String,
    val attestationObject: String,
)

@Serializable
internal data class WebAuthnAuthenticationResponse(
    val id: String,
    val rawId: String? = null,
    val type: String = "public-key",
    val response: AuthenticationAuthenticatorResponse,
)

@Serializable
internal data class AuthenticationAuthenticatorResponse(
    val clientDataJSON: String,
    val authenticatorData: String,
    val signature: String,
    val userHandle: String? = null,
)

@Serializable
internal data class CollectedClientData(
    val type: String,
    val challenge: String,
    val origin: String,
)

internal data class VerifiedRegistration(
    val credentialId: String,
    val publicKeyXHex: String,
    val publicKeyYHex: String,
    val signCount: Long,
)

internal fun sha256(data: ByteArray): ByteArray {
    val digest = SHA256()
    digest.update(data)
    return digest.digest()
}

internal fun decodeBase64Url(value: String): ByteArray = Base64UrlNoPadding.decode(value)

internal fun encodeBase64Url(bytes: ByteArray): String = Base64UrlNoPadding.encode(bytes)

@OptIn(ExperimentalSerializationApi::class)
private val webAuthnCbor = Cbor {
    ignoreUnknownKeys = true
    preferCborLabelsOverNames = true
    alwaysUseByteString = true
}

@Serializable
private class AttestationObject(
    val authData: ByteArray,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private class CoseEc2Key(
    @CborLabel(1L) val kty: Long? = null,
    @CborLabel(3L) val alg: Long? = null,
    @CborLabel(-1L) val crv: Long? = null,
    @CborLabel(-2L) val x: ByteArray? = null,
    @CborLabel(-3L) val y: ByteArray? = null,
)

/**
 * Verifies a WebAuthn registration response (Passkey).
 */
@OptIn(ExperimentalSerializationApi::class)
internal fun verifyRegistrationResponse(
    registrationResponseJson: String,
    expectedChallenge: String,
    expectedRpId: String,
    allowedOrigins: Set<String> = emptySet(),
    requireUserVerification: Boolean = false,
): VerifiedRegistration {
    val reg = webAuthnJson.decodeFromString<WebAuthnRegistrationResponse>(registrationResponseJson)
    val clientDataBytes = decodeBase64Url(reg.response.clientDataJSON)
    val clientData = webAuthnJson.decodeFromString<CollectedClientData>(clientDataBytes.decodeToString())

    require(clientData.type == "webauthn.create") { "Invalid clientData type: ${clientData.type}" }
    require(clientData.challenge == expectedChallenge) { "Challenge mismatch" }
    if (allowedOrigins.isNotEmpty()) {
        require(clientData.origin in allowedOrigins) { "Origin not allowed: ${clientData.origin}" }
    }

    val attestationBytes = decodeBase64Url(reg.response.attestationObject)
    val authData = webAuthnCbor.decodeFromByteArray<AttestationObject>(attestationBytes).authData

    require(authData.size >= 37) { "authData too short" }
    val rpIdHash = authData.copyOfRange(0, 32)
    require(rpIdHash.contentEquals(sha256(expectedRpId.encodeToByteArray()))) { "rpIdHash mismatch" }

    val flags = authData[32].toInt() and 0xFF
    val isUserPresent = (flags and 0x01) != 0
    require(isUserPresent) { "User present flag not set" }
    if (requireUserVerification) {
        val isUserVerified = (flags and 0x04) != 0
        require(isUserVerified) { "User verification flag not set" }
    }
    val hasAttestedCredData = (flags and 0x40) != 0
    require(hasAttestedCredData) { "Missing attested credential data flag" }

    val signCount = readUint32BE(authData, 33)

    // Attested credential data starts at offset 37:
    // 16 bytes AAGUID + 2 bytes credentialIdLength + credentialId + COSE public key
    require(authData.size >= 55) { "authData missing attested credential header" }
    val credIdLen = ((authData[53].toInt() and 0xFF) shl 8) or (authData[54].toInt() and 0xFF)
    require(authData.size >= 55 + credIdLen) { "authData truncated before credentialId" }
    val credIdBytes = authData.copyOfRange(55, 55 + credIdLen)
    val credIdB64 = encodeBase64Url(credIdBytes)

    val coseKeyBytes = authData.copyOfRange(55 + credIdLen, authData.size)
    val coseKey = webAuthnCbor.decodeFromByteArray<CoseEc2Key>(coseKeyBytes)

    require(coseKey.kty == 2L && coseKey.alg == -7L && coseKey.crv == 1L) {
        "Unsupported COSE key parameters: kty=${coseKey.kty}, alg=${coseKey.alg}, crv=${coseKey.crv} (expected ES256/P-256)"
    }

    val x = coseKey.x ?: error("Missing COSE x coordinate")
    val y = coseKey.y ?: error("Missing COSE y coordinate")
    require(x.size == 32 && y.size == 32) { "Invalid P-256 coordinate length" }

    return VerifiedRegistration(
        credentialId = credIdB64,
        publicKeyXHex = x.toHexString(),
        publicKeyYHex = y.toHexString(),
        signCount = signCount,
    )
}

/**
 * Verifies a WebAuthn authentication assertion (Passkey).
 * Returns the new signCount on success.
 */
internal suspend fun verifyAuthenticationResponse(
    authResponse: WebAuthnAuthenticationResponse,
    expectedChallenge: String,
    expectedRpId: String,
    publicKeyXHex: String,
    publicKeyYHex: String,
    previousSignCount: Long,
    allowedOrigins: Set<String> = emptySet(),
    requireUserVerification: Boolean = false,
): Long {
    val clientDataBytes = decodeBase64Url(authResponse.response.clientDataJSON)
    val clientData = webAuthnJson.decodeFromString<CollectedClientData>(clientDataBytes.decodeToString())

    require(clientData.type == "webauthn.get") { "Invalid clientData type: ${clientData.type}" }
    require(clientData.challenge == expectedChallenge) { "Challenge mismatch" }
    if (allowedOrigins.isNotEmpty()) {
        require(clientData.origin in allowedOrigins) { "Origin not allowed: ${clientData.origin}" }
    }

    val authData = decodeBase64Url(authResponse.response.authenticatorData)
    require(authData.size >= 37) { "authenticatorData too short" }

    val rpIdHash = authData.copyOfRange(0, 32)
    require(rpIdHash.contentEquals(sha256(expectedRpId.encodeToByteArray()))) { "rpIdHash mismatch" }

    val flags = authData[32].toInt() and 0xFF
    val isUserPresent = (flags and 0x01) != 0
    require(isUserPresent) { "User present flag not set" }
    if (requireUserVerification) {
        val isUserVerified = (flags and 0x04) != 0
        require(isUserVerified) { "User verification flag not set" }
    }

    val signCount = readUint32BE(authData, 33)
    if (previousSignCount > 0 && signCount > 0) {
        require(signCount > previousSignCount) { "Sign count did not advance" }
    }

    val clientDataHash = sha256(clientDataBytes)
    val signedData = ByteArray(authData.size + clientDataHash.size)
    authData.copyInto(signedData, 0)
    clientDataHash.copyInto(signedData, authData.size)

    val signatureDer = decodeBase64Url(authResponse.response.signature)
    val x = publicKeyXHex.hexToByteArray()
    val y = publicKeyYHex.hexToByteArray()

    require(verifyEs256Signature(x, y, signedData, signatureDer)) {
        "Invalid ES256 signature"
    }

    return signCount
}

private fun readUint32BE(bytes: ByteArray, offset: Int): Long {
    return ((bytes[offset].toLong() and 0xFF) shl 24) or
        ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
        ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
        (bytes[offset + 3].toLong() and 0xFF)
}

internal suspend fun verifyEs256Signature(
    publicKeyX: ByteArray,
    publicKeyY: ByteArray,
    data: ByteArray,
    derSignature: ByteArray,
): Boolean {
    val x = normalize32(publicKeyX)
    val y = normalize32(publicKeyY)
    // Uncompressed EC point format: 0x04 || X (32 bytes) || Y (32 bytes)
    val rawPublicKey = ByteArray(65).apply {
        this[0] = 0x04
        x.copyInto(this, 1)
        y.copyInto(this, 33)
    }

    return runCatching {
        val ecdsa = CryptographyProvider.Default.get(ECDSA)
        val publicKey = ecdsa.publicKeyDecoder(EC.Curve.P256)
            .decodeFromByteArray(EC.PublicKey.Format.RAW, rawPublicKey)
        publicKey.signatureVerifier(digest = CryptoSHA256, format = ECDSA.SignatureFormat.DER)
            .tryVerifySignature(data, derSignature)
    }.getOrDefault(false)
}

private fun normalize32(bytes: ByteArray): ByteArray {
    var start = 0
    while (start < bytes.size - 1 && bytes[start] == 0.toByte()) start++
    val trimmed = bytes.copyOfRange(start, bytes.size)
    if (trimmed.size == 32) return trimmed
    if (trimmed.size > 32) return trimmed.copyOfRange(trimmed.size - 32, trimmed.size)
    val out = ByteArray(32)
    trimmed.copyInto(out, 32 - trimmed.size)
    return out
}
