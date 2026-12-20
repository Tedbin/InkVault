package com.absolutex.remote.smb

import com.hierynomus.security.AEADBlockCipher
import com.hierynomus.security.Cipher
import com.hierynomus.security.DerivationFunction
import com.hierynomus.security.Mac
import com.hierynomus.security.MessageDigest
import com.hierynomus.security.SecurityException
import com.hierynomus.security.SecurityProvider
import com.hierynomus.security.bc.BCSecurityProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.spec.GCMParameterSpec

class HybridAndroidSecurityProviderTest {

    private class RecordingProvider(
        private val delegate: SecurityProvider,
        private val throwOnAead: Boolean = false,
        private val throwOnMac: Boolean = false,
    ) : SecurityProvider {
        val aeadCalls = mutableListOf<String>()
        val macCalls = mutableListOf<String>()
        val digestCalls = mutableListOf<String>()

        override fun getDigest(name: String): MessageDigest {
            digestCalls.add(name)
            return delegate.getDigest(name)
        }

        override fun getMac(name: String): Mac {
            macCalls.add(name)
            if (throwOnMac) throw SecurityException("mac unavailable: $name")
            return delegate.getMac(name)
        }

        override fun getCipher(name: String): Cipher = delegate.getCipher(name)

        override fun getAEADBlockCipher(name: String): AEADBlockCipher {
            aeadCalls.add(name)
            if (throwOnAead) throw SecurityException("aead unavailable: $name")
            return delegate.getAEADBlockCipher(name)
        }

        override fun getDerivationFunction(name: String): DerivationFunction =
            delegate.getDerivationFunction(name)
    }

    @Test fun `AES-GCM round trip uses default hybrid provider`() {
        val provider = HybridAndroidSecurityProvider()
        val key = ByteArray(16) { (it + 1).toByte() }
        val nonce = ByteArray(12) { (it + 10).toByte() }
        val aad = "smb3-header".toByteArray()
        val plaintext = "hello hardware aes-gcm!".toByteArray()

        val enc = provider.getAEADBlockCipher(HybridAndroidSecurityProvider.AES_GCM_NO_PADDING)
        enc.init(Cipher.CryptMode.ENCRYPT, key, GCMParameterSpec(128, nonce))
        enc.updateAAD(aad, 0, aad.size)
        val ciphertext = enc.doFinal(plaintext, 0, plaintext.size)

        val dec = provider.getAEADBlockCipher(HybridAndroidSecurityProvider.AES_GCM_NO_PADDING)
        dec.init(Cipher.CryptMode.DECRYPT, key, GCMParameterSpec(128, nonce))
        dec.updateAAD(aad, 0, aad.size)
        val decrypted = dec.doFinal(ciphertext, 0, ciphertext.size)

        assertArrayEquals(plaintext, decrypted)
    }

    @Test fun `MD4 digest works via BC fallback`() {
        val provider = HybridAndroidSecurityProvider()
        val md4 = provider.getDigest("MD4")
        md4.update("abc".toByteArray())
        val digest = md4.digest()
        // RFC 1320 test vector: MD4("abc") = a448017aaf21d8525fc10ae87aa6729d
        val hex = digest.joinToString("") { "%02x".format(it) }
        assertEquals("a448017aaf21d8525fc10ae87aa6729d", hex)
    }

    @Test fun `AES-GCM falls back to BC when JCE throws SecurityException`() {
        val jce = RecordingProvider(BCSecurityProvider(), throwOnAead = true)
        val bc = RecordingProvider(BCSecurityProvider())
        val provider = HybridAndroidSecurityProvider(jceProvider = jce, bcProvider = bc)

        provider.getAEADBlockCipher(HybridAndroidSecurityProvider.AES_GCM_NO_PADDING)
        assertEquals(listOf("AES/GCM/NoPadding"), jce.aeadCalls)
        assertEquals(listOf("AES/GCM/NoPadding"), bc.aeadCalls)
    }

    @Test fun `AESCMAC tries JCE first and falls back to BC when unsupported`() {
        val jce = RecordingProvider(BCSecurityProvider(), throwOnMac = true)
        val bc = RecordingProvider(BCSecurityProvider())
        val provider = HybridAndroidSecurityProvider(jceProvider = jce, bcProvider = bc)

        val mac = provider.getMac(HybridAndroidSecurityProvider.AES_CMAC)
        mac.init(ByteArray(16) { 0x42 })
        mac.update("smb3-sign".toByteArray())
        val tag = mac.doFinal()
        assertTrue(tag.size == 16)
        assertEquals(listOf("AESCMAC"), jce.macCalls)
        assertEquals(listOf("AESCMAC"), bc.macCalls)
    }

    @Test fun `AES-CCM and MD4 bypass JCE and delegate directly to BC`() {
        val jce = RecordingProvider(BCSecurityProvider())
        val bc = RecordingProvider(BCSecurityProvider())
        val provider = HybridAndroidSecurityProvider(jceProvider = jce, bcProvider = bc)

        provider.getAEADBlockCipher(HybridAndroidSecurityProvider.AES_CCM_NO_PADDING)
        provider.getDigest("MD4")

        assertTrue(jce.aeadCalls.isEmpty())
        assertTrue(jce.digestCalls.isEmpty())
        assertEquals(listOf("AES/CCM/NoPadding"), bc.aeadCalls)
        assertEquals(listOf("MD4"), bc.digestCalls)
    }
}
