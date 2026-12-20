package app.simple.felicity.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/**
 * JVM-only coverage for the Play flavour's licence check.
 *
 * [Security.verifyPurchase] is the gate that decides whether a purchase is
 * trusted before the billing layer acknowledges it, so every failure mode has
 * to fail closed.
 */
class SecurityTest {

    companion object {
        private lateinit var keyPair: KeyPair
        private lateinit var publicKey: String

        @JvmStatic
        @BeforeClass
        fun generateKeys() {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(2048)
            keyPair = generator.generateKeyPair()
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        }

        private fun sign(data: String, keys: KeyPair = keyPair): String {
            val signature = Signature.getInstance("SHA1withRSA")
            signature.initSign(keys.private)
            signature.update(data.toByteArray())
            return Base64.getEncoder().encodeToString(signature.sign())
        }
    }

    @Test
    fun `valid signature grants the licence`() {
        val json = """{"orderId":"123","packageName":"app.simple.felicity","productId":"felicity_full_version","purchaseState":0}"""

        assertTrue(Security.verifyPurchase(publicKey, json, sign(json)))
    }

    @Test
    fun `tampered json is rejected`() {
        val json = """{"orderId":"123","packageName":"app.simple.felicity","productId":"felicity_full_version","purchaseState":0}"""
        val tampered = json.replace("\"purchaseState\":0", "\"purchaseState\":1")

        assertFalse(Security.verifyPurchase(publicKey, tampered, sign(json)))
    }

    @Test
    fun `signature from a different key is rejected`() {
        val json = """{"orderId":"123","packageName":"app.simple.felicity","productId":"felicity_full_version","purchaseState":0}"""
        val otherGenerator = KeyPairGenerator.getInstance("RSA")
        otherGenerator.initialize(2048)

        assertFalse(Security.verifyPurchase(publicKey, json, sign(json, otherGenerator.generateKeyPair())))
    }

    @Test
    fun `empty key fails closed`() {
        val json = """{"orderId":"123","packageName":"app.simple.felicity","productId":"felicity_full_version","purchaseState":0}"""

        assertFalse(Security.verifyPurchase("", json, sign(json)))
    }
}
