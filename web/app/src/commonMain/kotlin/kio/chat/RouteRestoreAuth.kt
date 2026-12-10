package kio.chat

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kio.chat.domain.Repository
import kio.chat.domain.RestoreCredentialRecord
import kio.chat.util.Config
import kio.chat.util.WebAuthnAuthenticationResponse
import kio.chat.util.encodeBase64Url
import kio.chat.util.verifyAuthenticationResponse
import kio.chat.util.verifyRegistrationResponse
import kio.chat.util.webAuthnJson
import kio.http.CallContext
import kio.http.Route
import kio.http.appendCookie
import kio.http.get
import kio.http.post
import kio.http.receiveFormParameters
import kio.http.respond
import kio.http.respondText
import kio.http.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.random.Random

context(_: Repository)
fun Route.restoreAuthPublicRoutes() {
    get("/.well-known/assetlinks.json") { call -> call.handleAssetLinks() }
    route("auth/restore/login") {
        post("options") { call -> call.handleRestoreLoginOptions() }
        post("verify") { call -> call.handleRestoreLoginVerify() }
    }
}

context(_: Repository)
fun Route.restoreAuthProtectedRoutes() {
    route("auth/restore/register") {
        post("options") { call -> call.handleRestoreRegisterOptions() }
        post("verify") { call -> call.handleRestoreRegisterVerify() }
    }
}

private suspend fun CallContext.handleAssetLinks() {
    val statements = listOf(
        AssetLinkStatement(
            relation = listOf(
                "delegate_permission/common.handle_all_urls",
                "delegate_permission/common.get_login_creds",
            ),
            target = AssetLinkStatement.AssetLinkTarget(
                namespace = "android_app",
                package_name = Config.ANDROID_PACKAGE_NAME,
                sha256_cert_fingerprints = Config.ANDROID_SHA256_CERT_FINGERPRINTS,
            ),
        )
    )
    respondText(
        Json.encodeToString(statements),
        contentType = ContentType.Application.Json,
        configHeaders = { append(HttpHeaders.CacheControl, "public, max-age=3600") },
    )
}

context(repo: Repository)
private suspend fun CallContext.handleRestoreLoginOptions() {
    val challenge = encodeBase64Url(Random.nextBytes(CHALLENGE_BYTES))
    repo.createRestoreChallenge(challenge, userId = null)
    val options = AuthenticationOptionsJson(
        challenge = challenge,
        rpId = Config.WEBAUTHN_RP_ID,
    )
    respondText(
        Json.encodeToString(options),
        contentType = ContentType.Application.Json,
        configHeaders = { append(HttpHeaders.CacheControl, "no-store") },
    )
}

context(repo: Repository)
private suspend fun CallContext.handleRestoreRegisterOptions() {
    val session = requireSession()
    val user = repo.findUserById(session.userId)
    if (user == null) {
        respond(HttpStatusCode.Unauthorized)
        return
    }

    val challenge = encodeBase64Url(Random.nextBytes(CHALLENGE_BYTES))
    repo.createRestoreChallenge(challenge, userId = user.id)
    val options = RegistrationOptionsJson(
        challenge = challenge,
        rp = RegistrationOptionsJson.RpEntity(id = Config.WEBAUTHN_RP_ID, name = Config.WEBAUTHN_RP_NAME),
        user = RegistrationOptionsJson.UserEntity(
            id = encodeBase64Url(user.id.toString().encodeToByteArray()),
            name = user.username,
            displayName = user.nickname,
        ),
        pubKeyCredParams = listOf(RegistrationOptionsJson.PubKeyCredParam(type = "public-key", alg = -7)), // ES256
    )
    respondText(
        Json.encodeToString(options),
        contentType = ContentType.Application.Json,
        configHeaders = { append(HttpHeaders.CacheControl, "no-store") },
    )
}

private const val CHALLENGE_BYTES = 32

@Serializable
private data class AssetLinkStatement(
    val relation: List<String>,
    val target: AssetLinkTarget,
) {
    @Serializable
    data class AssetLinkTarget(
        val namespace: String,
        val package_name: String,
        val sha256_cert_fingerprints: List<String>,
    )
}

@Serializable
private data class RegistrationOptionsJson(
    val challenge: String,
    val rp: RpEntity,
    val user: UserEntity,
    val pubKeyCredParams: List<PubKeyCredParam>,
    val timeout: Long = 60000,
    val attestation: String = "none",
    val authenticatorSelection: AuthenticatorSelection = AuthenticatorSelection(),
) {
    @Serializable
    data class AuthenticatorSelection(
        val residentKey: String = "required",
        val userVerification: String = "preferred",
    )

    @Serializable
    data class PubKeyCredParam(val type: String, val alg: Int)

    @Serializable
    data class RpEntity(val id: String, val name: String)

    @Serializable
    data class UserEntity(val id: String, val name: String, val displayName: String)
}

@Serializable
private data class AuthenticationOptionsJson(
    val challenge: String,
    val rpId: String,
    val timeout: Long = 60000,
    val userVerification: String = "preferred",
)

private fun allowedAndroidOrigins(): Set<String> {
    val fingerprints = Config.ANDROID_SHA256_CERT_FINGERPRINTS
    if (fingerprints.isEmpty()) return emptySet()
    return buildSet {
        add("https://${Config.WEBAUTHN_RP_ID}")
        for (fp in fingerprints) {
            val hex = fp.replace(":", "")
            if (hex.length == 64) {
                val b64 = encodeBase64Url(hex.hexToByteArray())
                add("android:apk-key-hash:$b64")
            }
        }
    }
}

context(repo: Repository)
private suspend fun CallContext.handleRestoreRegisterVerify() {
    val session = requireSession()
    val params = receiveFormParameters()
    val challenge = params["challenge"]
    val responseJson = params["responseJson"]
    if (challenge.isNullOrBlank() || responseJson.isNullOrBlank()) {
        respondText("Invalid request body", status = HttpStatusCode.BadRequest)
        return
    }

    if (!repo.consumeRestoreChallenge(challenge, expectedUserId = session.userId)) {
        respondText("Invalid or expired challenge", status = HttpStatusCode.BadRequest)
        return
    }

    val verified = runCatching {
        verifyRegistrationResponse(
            registrationResponseJson = responseJson,
            expectedChallenge = challenge,
            expectedRpId = Config.WEBAUTHN_RP_ID,
            allowedOrigins = allowedAndroidOrigins(),
        )
    }.getOrElse { e ->
        respondText("Registration verification failed: ${e.message}", status = HttpStatusCode.BadRequest)
        return
    }

    repo.saveRestoreCredential(
        RestoreCredentialRecord(
            credentialId = verified.credentialId,
            userId = session.userId,
            publicKeyX = verified.publicKeyXHex,
            publicKeyY = verified.publicKeyYHex,
            signCount = verified.signCount,
        )
    )
    respond(HttpStatusCode.OK)
}

context(repo: Repository)
private suspend fun CallContext.handleRestoreLoginVerify() {
    val params = receiveFormParameters()
    val challenge = params["challenge"]
    val responseJson = params["responseJson"]
    if (challenge.isNullOrBlank() || responseJson.isNullOrBlank()) {
        respondText("Invalid request body", status = HttpStatusCode.BadRequest)
        return
    }

    if (!repo.consumeRestoreChallenge(challenge)) {
        respondText("Invalid or expired challenge", status = HttpStatusCode.Unauthorized)
        return
    }

    val authResponse = runCatching {
        webAuthnJson.decodeFromString<WebAuthnAuthenticationResponse>(responseJson)
    }.getOrNull()
    if (authResponse == null) {
        respondText("Invalid authentication response", status = HttpStatusCode.BadRequest)
        return
    }

    val stored = repo.getRestoreCredential(authResponse.id)
    if (stored == null) {
        respondText("Unknown credential", status = HttpStatusCode.Unauthorized)
        return
    }

    val newSignCount = runCatching {
        verifyAuthenticationResponse(
            authResponse = authResponse,
            expectedChallenge = challenge,
            expectedRpId = Config.WEBAUTHN_RP_ID,
            publicKeyXHex = stored.publicKeyX,
            publicKeyYHex = stored.publicKeyY,
            previousSignCount = stored.signCount,
            allowedOrigins = allowedAndroidOrigins(),
        )
    }.getOrElse { e ->
        respondText("Authentication verification failed: ${e.message}", status = HttpStatusCode.Unauthorized)
        return
    }

    if (newSignCount > stored.signCount) {
        repo.updateRestoreCredentialSignCount(stored.credentialId, newSignCount)
    }

    val sessionId = repo.createSession(stored.userId)
    respond(
        HttpStatusCode.OK,
        configHeaders = {
            appendCookie(sessionCookie(sessionId))
        },
    )
}
