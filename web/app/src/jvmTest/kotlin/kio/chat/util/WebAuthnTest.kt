package kio.chat.util

import kotlinx.coroutines.runBlocking
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebAuthnTest {
    @Test
    fun verifyEs256Signature_matchesJdkEcdsa() = runBlocking {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val pub = kp.public as ECPublicKey
        val x = pub.w.affineX.toByteArray()
        val y = pub.w.affineY.toByteArray()

        val message = "kio-chat-webauthn-test-payload".encodeToByteArray()
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(kp.private)
        signer.update(message)
        val derSig = signer.sign()

        assertTrue(verifyEs256Signature(x, y, message, derSig))
        assertFalse(verifyEs256Signature(x, y, "tampered-payload".encodeToByteArray(), derSig))
    }
}
