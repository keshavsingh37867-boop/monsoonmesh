/**
 * MonsoonMesh Adaptive Power & Duty-Cycle Policy Engine.
 * Mirrors Android Kotlin `com.monsoonmesh.protocol.PowerPolicyEngine`.
 */

export const PowerTier = Object.freeze({
  EMERGENCY_BURST: 'EMERGENCY_BURST',
  NORMAL_BALANCED: 'NORMAL_BALANCED',
  BATTERY_SAVER: 'BATTERY_SAVER',
  SURVIVAL_CRITICAL: 'SURVIVAL_CRITICAL',
});

export const RADIO_DRAW_MAH_PER_SEC = Object.freeze({
  CPU_SLEEP: 0.0006,
  BLE_ADVERTISE: 0.0038,
  BLE_SCAN: 0.0068,
  WIFI_DIRECT_IDLE_SCAN: 0.068,
  WIFI_DIRECT_ACTIVE_XFER: 0.095,
});

export const BATTERY_CAPACITY_MAH = 4500;

/**
 * Evaluate the duty-cycle and Wi-Fi Direct policy for a node at a given tick.
 * @param {object} state
 * @returns {object}
 */
export function evaluatePowerPolicy({
  batteryPct,
  hasActiveLocalSos = false,
  hasCriticalQueue = false,
  isResponderOrGateway = false,
  strategy = 'hybrid_adaptive',
  tickSec = 0,
}) {
  if (strategy === 'naive_wifi_always_on') {
    return {
      tier: 'NAIVE_ALWAYS_ON',
      scanWindowSec: 1,
      sleepWindowSec: 0,
      bleAdvertisingActive: true,
      bleScanningActive: true,
      wifiDirectAlwaysScanning: true,
      allowWifiDirectHandoff: true,
      maxRelaysPerTick: 8,
    };
  }

  if (strategy === 'ble_only_flood') {
    return {
      tier: 'BLE_UNFILTERED_FLOOD',
      scanWindowSec: 2,
      sleepWindowSec: 2,
      bleAdvertisingActive: true,
      bleScanningActive: tickSec % 4 < 2,
      wifiDirectAlwaysScanning: false,
      allowWifiDirectHandoff: false,
      maxRelaysPerTick: 6,
    };
  }

  // Responder boats & powered Gateways keep high-availability BLE listening
  if (isResponderOrGateway) {
    return {
      tier: 'RESPONDER_HIGH_DUTY',
      scanWindowSec: 3,
      sleepWindowSec: 1,
      bleAdvertisingActive: true,
      bleScanningActive: tickSec % 4 < 3,
      wifiDirectAlwaysScanning: false,
      allowWifiDirectHandoff: batteryPct > 5,
      maxRelaysPerTick: 5,
    };
  }

  // MonsoonMesh Hybrid Adaptive Policy
  let tier = PowerTier.NORMAL_BALANCED;
  let scanWindowSec = 2;
  let sleepWindowSec = 6;
  let allowWifiDirectHandoff = true;
  let maxRelaysPerTick = 3;

  if (hasActiveLocalSos) {
    tier = PowerTier.EMERGENCY_BURST;
    scanWindowSec = 2;
    sleepWindowSec = 3;
    allowWifiDirectHandoff = batteryPct > 5;
    maxRelaysPerTick = 4;
  } else if (batteryPct < 20) {
    tier = PowerTier.SURVIVAL_CRITICAL;
    scanWindowSec = 1;
    sleepWindowSec = 29;
    allowWifiDirectHandoff = hasCriticalQueue && batteryPct > 8;
    maxRelaysPerTick = 1;
  } else if (batteryPct < 50) {
    tier = PowerTier.BATTERY_SAVER;
    scanWindowSec = 2;
    sleepWindowSec = 13;
    allowWifiDirectHandoff = hasCriticalQueue;
    maxRelaysPerTick = 2;
  }

  const cycleLen = scanWindowSec + sleepWindowSec;
  const phase = tickSec % cycleLen;
  const bleScanningActive = phase < scanWindowSec;

  // Advertising bursts periodically (higher cadence when carrying critical SOS)
  const advCycle = hasActiveLocalSos ? 1 : hasCriticalQueue ? 2 : 4;
  const bleAdvertisingActive = tickSec % advCycle === 0;

  return {
    tier,
    scanWindowSec,
    sleepWindowSec,
    bleAdvertisingActive,
    bleScanningActive,
    wifiDirectAlwaysScanning: false,
    allowWifiDirectHandoff,
    maxRelaysPerTick,
  };
}

export function computeTickEnergyMah({
  bleAdvertisingActive,
  bleScanningActive,
  wifiDirectAlwaysScanning,
  wifiDirectTransferActive,
}) {
  let mah = RADIO_DRAW_MAH_PER_SEC.CPU_SLEEP;
  if (bleAdvertisingActive) mah += RADIO_DRAW_MAH_PER_SEC.BLE_ADVERTISE;
  if (bleScanningActive) mah += RADIO_DRAW_MAH_PER_SEC.BLE_SCAN;
  if (wifiDirectTransferActive) {
    mah += RADIO_DRAW_MAH_PER_SEC.WIFI_DIRECT_ACTIVE_XFER;
  } else if (wifiDirectAlwaysScanning) {
    mah += RADIO_DRAW_MAH_PER_SEC.WIFI_DIRECT_IDLE_SCAN;
  }
  return mah;
}
