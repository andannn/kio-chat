package me.andannn.kio.chat.util

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

private const val KEYSTORE_PROVIDER = "AndroidKeyStore"

internal class EcPublicKeyCoordinates(
    val x: ByteArray,
    val y: ByteArray,
)

internal fun generateRandomBytes(size: Int): ByteArray =
    ByteArray(size).also { SecureRandom().nextBytes(it) }

internal fun sha256(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

internal fun generateHardwareEcKeyPair(alias: String): EcPublicKeyCoordinates {
    val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE_PROVIDER)
    val builder = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
        .setDigests(KeyProperties.DIGEST_SHA256)
        .setUserAuthenticationRequired(true)

    builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)

    kpg.initialize(builder.build())
    val publicKey = kpg.generateKeyPair().public as ECPublicKey
    return EcPublicKeyCoordinates(
        x = toUnsigned32Bytes(publicKey.w.affineX),
        y = toUnsigned32Bytes(publicKey.w.affineY),
    )
}

internal fun createEcdsaSignature(alias: String): Signature? {
    val privateKey = loadPrivateKey(alias) ?: return null
    return Signature.getInstance("SHA256withECDSA").apply {
        initSign(privateKey)
    }
}

internal fun signWithEcdsa(signature: Signature, data: ByteArray): ByteArray {
    signature.update(data)
    return signature.sign()
}

internal fun hasKeyStoreEntry(alias: String): Boolean =
    runCatching {
        loadKeyStore().containsAlias(alias)
    }.getOrDefault(false)

internal fun deleteKeyStoreEntry(alias: String) {
    runCatching {
        val ks = loadKeyStore()
        if (ks.containsAlias(alias)) {
            ks.deleteEntry(alias)
        }
    }
}

private fun loadKeyStore(): KeyStore =
    KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

private fun loadPrivateKey(alias: String): PrivateKey? =
    runCatching {
        loadKeyStore().getKey(alias, null) as? PrivateKey
    }.getOrNull()

private fun toUnsigned32Bytes(value: BigInteger): ByteArray {
    val raw = value.toByteArray()
    if (raw.size == 32) return raw
    if (raw.size > 32) return raw.copyOfRange(raw.size - 32, raw.size)
    val out = ByteArray(32)
    raw.copyInto(out, 32 - raw.size)
    return out
}
