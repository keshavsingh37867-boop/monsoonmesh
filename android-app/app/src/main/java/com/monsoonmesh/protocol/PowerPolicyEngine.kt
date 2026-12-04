package com.monsoonmesh.protocol

/**
 * Adaptive Monsoon Power Policy Engine.
 * Dynamically scales BLE scan/advertise duty cycles and gates high-drain Wi-Fi Direct
 * handoffs based on remaining battery level, active local SOS, and responder status.
 */
object PowerPolicyEngine {

    enum class PowerTier {
        EMERGENCY_BURST,
        RESPONDER_HIGH_DUTY,
        NORMAL_BALANCED,
        BATTERY_SAVER,
        SURVIVAL_CRITICAL
    }

    enum class BleScanProfile {
        LOW_LATENCY,
        BALANCED,
        LOW_POWER
    }

    data class RadioPolicy(
        val tier: PowerTier,
        val scanWindowMs: Long,
        val sleepWindowMs: Long,
        val advertiseIntervalMs: Long,
        val scanProfile: BleScanProfile,
        val allowWifiDirectHandoff: Boolean,
        val maxRelaysPerCycle: Int
    )

    fun evaluate(
        batteryPct: Int,
        hasActiveLocalSos: Boolean,
        hasCriticalQueue: Boolean,
        isResponderOrGateway: Boolean = false
    ): RadioPolicy {
        if (isResponderOrGateway) {
            return RadioPolicy(
                tier = PowerTier.RESPONDER_HIGH_DUTY,
                scanWindowMs = 3000L,
                sleepWindowMs = 1000L,
                advertiseIntervalMs = 1000L,
                scanProfile = BleScanProfile.LOW_LATENCY,
                allowWifiDirectHandoff = batteryPct > 5,
                maxRelaysPerCycle = 5
            )
        }

        if (hasActiveLocalSos) {
            return RadioPolicy(
                tier = PowerTier.EMERGENCY_BURST,
                scanWindowMs = 2000L,
                sleepWindowMs = 3000L,
                advertiseIntervalMs = 1000L,
                scanProfile = BleScanProfile.BALANCED,
                allowWifiDirectHandoff = batteryPct > 5,
                maxRelaysPerCycle = 4
            )
        }

        return when {
            batteryPct < 20 -> RadioPolicy(
                tier = PowerTier.SURVIVAL_CRITICAL,
                scanWindowMs = 1000L,
                sleepWindowMs = 29000L,
                advertiseIntervalMs = 4000L,
                scanProfile = BleScanProfile.LOW_POWER,
                allowWifiDirectHandoff = hasCriticalQueue && batteryPct > 8,
                maxRelaysPerCycle = 1
            )
            batteryPct < 50 -> RadioPolicy(
                tier = PowerTier.BATTERY_SAVER,
                scanWindowMs = 2000L,
                sleepWindowMs = 13000L,
                advertiseIntervalMs = 2500L,
                scanProfile = BleScanProfile.LOW_POWER,
                allowWifiDirectHandoff = hasCriticalQueue,
                maxRelaysPerCycle = 2
            )
            else -> RadioPolicy(
                tier = PowerTier.NORMAL_BALANCED,
                scanWindowMs = 2000L,
                sleepWindowMs = 6000L,
                advertiseIntervalMs = 2000L,
                scanProfile = BleScanProfile.BALANCED,
                allowWifiDirectHandoff = true,
                maxRelaysPerCycle = 3
            )
        }
    }
}
