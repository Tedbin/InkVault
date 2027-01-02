package com.inkvault.model

import org.junit.Assert.assertEquals
import org.junit.Test

class RemotePerfConfigTest {

    private val gib = 1024L * 1024L * 1024L

    @Test
    fun flagshipRamGetsAggressiveStreamingProfile() {
        val cfg = recommendedRemotePerfConfig(totalRamBytes = 12L * gib, cpuCores = 8)
        assertEquals(1024, cfg.smbReadBufferKb)
        assertEquals(128, cfg.pdfRemoteCacheMb)
        assertEquals(128L * 1024L * 1024L, cfg.remotePageResidentBytes)
        assertEquals(1024, cfg.pdfPrefetchChunkKb)
        assertEquals(4, cfg.coverConcurrency)
        assertEquals(2, cfg.pdfCoverConcurrency)
        assertEquals(1024 * 1024, cfg.smbBufferBytes(encrypted = false))
        assertEquals(512 * 1024, cfg.smbBufferBytes(encrypted = true))
    }

    @Test
    fun midrangeRamGetsBalancedProfile() {
        val cfg = recommendedRemotePerfConfig(totalRamBytes = 8L * gib, cpuCores = 8)
        assertEquals(512, cfg.smbReadBufferKb)
        assertEquals(64, cfg.pdfRemoteCacheMb)
        assertEquals(64L * 1024L * 1024L, cfg.remotePageResidentBytes)
        assertEquals(1024, cfg.pdfPrefetchChunkKb)
        assertEquals(3, cfg.coverConcurrency)
        assertEquals(2, cfg.pdfCoverConcurrency)
    }

    @Test
    fun lowRamGetsConservativeProfile() {
        val cfg = recommendedRemotePerfConfig(totalRamBytes = 4L * gib, cpuCores = 4)
        assertEquals(256, cfg.smbReadBufferKb)
        assertEquals(32, cfg.pdfRemoteCacheMb)
        assertEquals(32L * 1024L * 1024L, cfg.remotePageResidentBytes)
        assertEquals(512, cfg.pdfPrefetchChunkKb)
        assertEquals(2, cfg.coverConcurrency)
        assertEquals(1, cfg.pdfCoverConcurrency)
        assertEquals(256 * 1024, cfg.smbBufferBytes(encrypted = false))
        assertEquals(256 * 1024, cfg.smbBufferBytes(encrypted = true))
    }
}
