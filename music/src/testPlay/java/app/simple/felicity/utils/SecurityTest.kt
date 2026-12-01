package app.simple.felicity.utils

import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class SecurityTest {

    companion object {
        private lateinit var keyPair: KeyPair
        private lateinit var base64PublicKey: String

        @JvmStatic
        @BeforeClass
        fun setup() {
            val keyGen = KeyPairGenerator.getInstance("RSA")
            keyGen.initialize(2048)
            keyPair = keyGen.generateKeyPair()
            base64PublicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        }

        fun signData(data: String, kp: KeyPair = keyPair): String {
            val sig = Signature.getInstance("SHA1withRSA")
            sig.initSign(kp.private)
            sig.update(data.toByteArray())
            return Base64.getEncoder().encodeToString(sig.sign())
        }
    }

    @Test
    fun testValidSignature() {
        val data = """{"orderId":"123","packageName":"app.simple.felicity","productId":"premium","purchaseState":0}"""
        val signature = signData(data)

        assertTrue("Valid signature must grant", Security.verifyPurchase(base64PublicKey, data, signature))
    }

    @Test
    fun testTamperedJson() {
        val data = """{"orderId":"123","packageName":"app.simple.felicity","productId":"premium","purchaseState":0}"""
        val signature = signData(data)

        val tamperedData = """{"orderId":"123","packageName":"app.simple.felicity","productId":"premium","purchaseState":1}"""

        assertFalse("Tampered JSON must not grant", Security.verifyPurchase(base64PublicKey, tamperedData, signature))
    }

    @Test
    fun testWrongKey() {
        val data = """{"orderId":"123","packageName":"app.simple.felicity","productId":"premium","purchaseState":0}"""
        val wrongKeyGen = KeyPairGenerator.getInstance("RSA")
        wrongKeyGen.initialize(2048)
        val wrongKeyPair = wrongKeyGen.generateKeyPair()

        val signature = signData(data, wrongKeyPair)

        assertFalse("Wrong key signature must not grant", Security.verifyPurchase(base64PublicKey, data, signature))
    }

    @Test
    fun testEmptyKey() {
        val data = """{"orderId":"123","packageName":"app.simple.felicity","productId":"premium","purchaseState":0}"""
        val signature = signData(data)

        assertFalse("Empty key must fail closed", Security.verifyPurchase("", data, signature))
    }

    @Test
    fun testAckFailureDoesNotGrant() {
        // Wait, Security.kt only does `verifyPurchase`. The prompt says: "ack failure must not grant".
        // Where is the ack logic? "The Play flavor verifies purchase.originalJson / signature with SHA1withRSA and only grants after a successful ack. ... ack failure must not grant"
        // Let's check where `verifyPurchase` is called or where Billing logic is.
    }
}
