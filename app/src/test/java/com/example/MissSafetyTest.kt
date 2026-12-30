package com.example

import com.example.protocol.miss.MissProtocol
import com.example.protocol.miss.PtzRateLimiter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MissSafetyTest {

    @Test
    fun allowlist_permitsExactEightVerifiedCommands() {
        val allowed = listOf(0x100, 0x101, 0x102, 0x103, 0x104, 0x105, 0x112, 0x113)
        for (cmd in allowed) {
            MissProtocol.enforceAllowlist(cmd)
        }
    }

    @Test
    fun allowlist_blocksRdtMiotOtaRebootAndUnknownOpcodes() {
        val blocked = listOf(0x00, 0x99, 0x106, 0x107, 0x110, 0x111, 0x114, 0x200, 0x300, 0x400, 0xFFF)
        val key = ByteArray(32)
        for (cmd in blocked) {
            var threwEnforce = false
            try {
                MissProtocol.enforceAllowlist(cmd)
            } catch (_: SecurityException) {
                threwEnforce = true
            }
            assertTrue("Expected SecurityException for enforceAllowlist(0x${cmd.toString(16)})", threwEnforce)

            var threwSeal = false
            try {
                MissProtocol.seal(cmd, key, byteArrayOf(1, 2))
            } catch (_: SecurityException) {
                threwSeal = true
            }
            assertTrue("Expected SecurityException for seal(0x${cmd.toString(16)})", threwSeal)
        }
    }

    @Test
    fun ptzRateLimiter_enforcesInFlightAnd350msCooldown() {
        var now = 1_000L
        val limiter = PtzRateLimiter(cooldownMs = 350L, clockMs = { now })

        assertTrue(limiter.tryAcquire("cam_a"))
        // Blocked while in flight
        assertFalse(limiter.tryAcquire("cam_a"))
        // Independent camera allowed
        assertTrue(limiter.tryAcquire("cam_b"))

        limiter.release("cam_a")
        // Blocked during 350ms cooldown window
        now += 200L
        assertFalse(limiter.tryAcquire("cam_a"))

        // Allowed once 350ms elapsed
        now += 150L
        assertTrue(limiter.tryAcquire("cam_a"))
    }
}
