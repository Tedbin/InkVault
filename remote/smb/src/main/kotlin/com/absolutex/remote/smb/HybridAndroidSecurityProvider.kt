package com.absolutex.remote.smb

import com.hierynomus.security.AEADBlockCipher
import com.hierynomus.security.Cipher
import com.hierynomus.security.DerivationFunction
import com.hierynomus.security.Mac
import com.hierynomus.security.MessageDigest
import com.hierynomus.security.SecurityException
import com.hierynomus.security.SecurityProvider
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.security.jce.JceSecurityProvider

/**
 * Hybrid SMBJ [SecurityProvider] that routes hardware-accelerated AEAD (`AES/GCM/NoPadding`)
 * and `AESCMAC` (when supported by the runtime JCE/Conscrypt provider, e.g. Android API 34+)
 * to the platform JCE provider, while transparently falling back to [BCSecurityProvider] for
 * `MD4`, `AES/CCM/NoPadding`, and any algorithm unavailable on the current platform.
 */
class HybridAndroidSecurityProvider(
    private val jceProvider: SecurityProvider = JceSecurityProvider(),
    private val bcProvider: SecurityProvider = BCSecurityProvider(),
) : SecurityProvider {

    override fun getDigest(name: String): MessageDigest =
        bcProvider.getDigest(name)

    override fun getCipher(name: String): Cipher =
        bcProvider.getCipher(name)

    override fun getDerivationFunction(name: String): DerivationFunction =
        bcProvider.getDerivationFunction(name)

    override fun getAEADBlockCipher(name: String): AEADBlockCipher {
        if (name.equals(AES_GCM_NO_PADDING, ignoreCase = true)) {
            return try {
                jceProvider.getAEADBlockCipher(name)
            } catch (_: SecurityException) {
                bcProvider.getAEADBlockCipher(name)
            } catch (_: RuntimeException) {
                bcProvider.getAEADBlockCipher(name)
            }
        }
        return bcProvider.getAEADBlockCipher(name)
    }

    override fun getMac(name: String): Mac {
        if (name.equals(AES_CMAC, ignoreCase = true)) {
            return try {
                jceProvider.getMac(name)
            } catch (_: SecurityException) {
                bcProvider.getMac(name)
            } catch (_: RuntimeException) {
                bcProvider.getMac(name)
            }
        }
        return bcProvider.getMac(name)
    }

    companion object {
        const val AES_GCM_NO_PADDING = "AES/GCM/NoPadding"
        const val AES_CCM_NO_PADDING = "AES/CCM/NoPadding"
        const val AES_CMAC = "AESCMAC"
    }
}
