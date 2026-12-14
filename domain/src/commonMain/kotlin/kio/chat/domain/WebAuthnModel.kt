package kio.chat.domain

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.CborLabel

@Serializable
data class WebAuthnRegistrationResponse(
    val id: String,
    val rawId: String? = null,
    val type: String = "public-key",
    val response: RegistrationAuthenticatorResponse,
)

@Serializable
data class RegistrationAuthenticatorResponse(
    val clientDataJSON: String,
    val attestationObject: String,
)

@Serializable
data class WebAuthnAuthenticationResponse(
    val id: String,
    val rawId: String? = null,
    val type: String = "public-key",
    val response: AuthenticationAuthenticatorResponse,
)

@Serializable
data class AuthenticationAuthenticatorResponse(
    val clientDataJSON: String,
    val authenticatorData: String,
    val signature: String,
    val userHandle: String? = null,
)

@Serializable
data class CollectedClientData(
    val type: String,
    val challenge: String,
    val origin: String,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
class AttestationObject(
    @ByteString val authData: ByteArray,
    val fmt: String = "none",
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
class CoseEc2Key(
    @CborLabel(1L) val kty: Long? = null,
    @CborLabel(3L) val alg: Long? = null,
    @CborLabel(-1L) val crv: Long? = null,
    @CborLabel(-2L) @ByteString val x: ByteArray? = null,
    @CborLabel(-3L) @ByteString val y: ByteArray? = null,
)
