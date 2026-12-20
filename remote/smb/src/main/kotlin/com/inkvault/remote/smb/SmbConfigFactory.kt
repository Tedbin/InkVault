package com.inkvault.remote.smb

import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.smbj.SmbConfig
import java.util.concurrent.TimeUnit

/**
 * The single SmbConfig construction site, so the signing/encryption posture is pinned in one
 * place and in one test. Signatures verified against smbj-0.15.0 (javap over the Central jar,
 * 2026-09-15) rather than docs.
 *
 * Default is SMB3-only dialects with signing and encryption required: someone on the path can
 * otherwise rewrite READ responses and attacker bytes reach the ZIP parser and image decoders.
 * [SmbLocation.allowUnsigned] is the explicit per-server opt-out for guest and legacy shares
 * (and trusted LAN NAS deployments that want maximum throughput without software encryption).
 */
internal object SmbConfigFactory {

    // A LAN NAS answers in milliseconds; these bound a stalled server (dead Wi-Fi, sleeping
    // NAS) instead of pinning a decode thread indefinitely. The TCP handshake gets its own
    // bound via TimeoutSocketFactory: smbj connects with SocketFactory.createSocket(host,
    // port), which is unbounded, and only sets soTimeout afterwards — none of the
    // SmbConfig timeouts below cover it.
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val SYNC_TIMEOUT_SECONDS = 30L
    // 0 = infinite idle socket read timeout on the background PacketReader thread so reading
    // a single page for >30s never drops the TCP session (issue #17). Active connects and
    // operations remain bounded by CONNECT_TIMEOUT_MS and SYNC_TIMEOUT_SECONDS.
    private const val SOCKET_TIMEOUT_SECONDS = 0L

    // 1 MiB read/write buffers: lets SMB2/3 Large MTU satisfy multi-block prefetches in fewer
    // wire round trips instead of slicing at 64 KiB.
    // 256 KiB read/write buffers: matches BlockCache.DEFAULT_BLOCK_SIZE and keeps Conscrypt's
    // OpenSSLAeadCipher transient decryption buffer at <=512 KiB instead of 2 MiB (issue #18).
    private const val SMB_BUFFER_SIZE_BYTES = 256 * 1024

    fun build(allowUnsigned: Boolean): SmbConfig = build(
        if (allowUnsigned) SmbSecurityMode.COMPAT_UNSIGNED else SmbSecurityMode.ENCRYPTED_SMB3,
    )

    fun build(securityMode: SmbSecurityMode): SmbConfig {
        val builder = SmbConfig.builder()
            .withSecurityProvider(HybridAndroidSecurityProvider())
            .withSocketFactory(TimeoutSocketFactory(CONNECT_TIMEOUT_MS))
            .withTimeout(SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withSoTimeout(SOCKET_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withReadTimeout(SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withWriteTimeout(SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withTransactTimeout(SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withBufferSize(SMB_BUFFER_SIZE_BYTES)
            .withMultiProtocolNegotiate(true)
        when (securityMode) {
            SmbSecurityMode.ENCRYPTED_SMB3 -> builder.withDialects(
                SMB2Dialect.SMB_3_0,
                SMB2Dialect.SMB_3_0_2,
                SMB2Dialect.SMB_3_1_1,
            )
                .withSigningRequired(true)
                .withEncryptData(true)

            SmbSecurityMode.COMPAT_SIGNED -> builder.withDialects(
                SMB2Dialect.SMB_2_1,
                SMB2Dialect.SMB_3_0,
                SMB2Dialect.SMB_3_0_2,
                SMB2Dialect.SMB_3_1_1,
            )
                .withSigningRequired(true)
                .withEncryptData(false)

            SmbSecurityMode.COMPAT_UNSIGNED -> builder.withDialects(
                SMB2Dialect.SMB_2_1,
                SMB2Dialect.SMB_3_0,
                SMB2Dialect.SMB_3_0_2,
                SMB2Dialect.SMB_3_1_1,
            )
                .withSigningRequired(false)
                .withEncryptData(false)
        }
        return builder.build()
    }
}
