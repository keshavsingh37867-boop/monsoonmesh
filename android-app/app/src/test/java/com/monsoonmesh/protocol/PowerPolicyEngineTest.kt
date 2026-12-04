package com.monsoonmesh.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerPolicyEngineTest {

    @Test
    fun `policy transitions cleanly across battery tiers and SOS overrides`() {
        val normal = PowerPolicyEngine.evaluate(batteryPct = 75, hasActiveLocalSos = false, hasCriticalQueue = false)
        assertEquals(PowerPolicyEngine.PowerTier.NORMAL_BALANCED, normal.tier)
        assertTrue(normal.allowWifiDirectHandoff)

        val saver = PowerPolicyEngine.evaluate(batteryPct = 35, hasActiveLocalSos = false, hasCriticalQueue = false)
        assertEquals(PowerPolicyEngine.PowerTier.BATTERY_SAVER, saver.tier)
        assertFalse(saver.allowWifiDirectHandoff)

        val critical = PowerPolicyEngine.evaluate(batteryPct = 14, hasActiveLocalSos = false, hasCriticalQueue = true)
        assertEquals(PowerPolicyEngine.PowerTier.SURVIVAL_CRITICAL, critical.tier)
        assertTrue(critical.sleepWindowMs > saver.sleepWindowMs)
        assertTrue(critical.allowWifiDirectHandoff)

        val burst = PowerPolicyEngine.evaluate(batteryPct = 14, hasActiveLocalSos = true, hasCriticalQueue = true)
        assertEquals(PowerPolicyEngine.PowerTier.EMERGENCY_BURST, burst.tier)
        assertEquals(1000L, burst.advertiseIntervalMs)
    }
}
