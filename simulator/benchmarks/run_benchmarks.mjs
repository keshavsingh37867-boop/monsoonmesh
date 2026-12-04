import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { MeshSimulation, ScenarioPreset } from '../src/meshEngine.mjs';
import { MessageType } from '../src/packetCodec.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

const STRATEGIES = [
  { key: 'naive_wifi_always_on', label: 'Naive Always-On Wi-Fi Direct' },
  { key: 'ble_only_flood', label: 'BLE-Only Flood (No Bulk Handoff)' },
  { key: 'hybrid_adaptive', label: 'MonsoonMesh (Hybrid + Adaptive)' },
];

const SCENARIOS = [
  { key: ScenarioPreset.URBAN_BLACKOUT, label: 'Urban Monsoon Blackout (Multi-Hop)', durationSec: 900 },
  { key: ScenarioPreset.FLOODED_ARCHIPELAGO_SCF, label: 'Flooded Gap Store-Carry-Forward (Boat Relay)', durationSec: 900 },
  { key: ScenarioPreset.LOW_BATTERY_ENDURANCE, label: 'Low-Battery Survival Endurance (1800s)', durationSec: 1800 },
];

function runSingleBenchmark(scenarioCfg, strategyKey) {
  const sim = new MeshSimulation({
    seed: 20260715,
    scenario: scenarioCfg.key,
    strategy: strategyKey,
  });

  // Inject realistic emergency workload: critical SOS, medical urgent, and flood depth pins
  sim.triggerAlert({ nodeId: 'C-1', type: MessageType.SOS_CRITICAL, waterDepthCm: 190, peopleCount: 4, includeBulkMedia: true });
  sim.triggerAlert({ nodeId: 'C-3', type: MessageType.FLOOD_ALERT, waterDepthCm: 145, peopleCount: 0, includeBulkMedia: true });
  sim.advance(25);
  sim.triggerAlert({ nodeId: 'C-2', type: MessageType.MEDICAL_URGENT, waterDepthCm: 165, peopleCount: 2, needsMedical: true, includeBulkMedia: true });
  sim.advance(45);
  sim.triggerAlert({ nodeId: 'C-5', type: MessageType.SOS_CRITICAL, waterDepthCm: 215, peopleCount: 6, includeBulkMedia: true });
  sim.advance(50);
  sim.triggerAlert({ nodeId: 'C-4', type: MessageType.HEARTBEAT, waterDepthCm: 0, peopleCount: 1, includeBulkMedia: false });

  const remaining = Math.max(0, scenarioCfg.durationSec - sim.tick);
  sim.advance(remaining);

  const summary = sim.getSummaryMetrics();
  const packets = Array.from(sim.packetsRegistry.values());
  const bulkAlerts = packets.filter((p) => p.hasBulk);
  const bulkDelivered = packets.filter((p) => p.hasBulk && p.bulkDeliveredToGatewayTick !== null);

  return {
    scenario: scenarioCfg.key,
    scenarioLabel: scenarioCfg.label,
    strategy: strategyKey,
    durationSec: sim.tick,
    pdrPct: summary.pdrPct,
    sosPdrPct: summary.sosPdrPct,
    p95SosLatencySec: summary.p95SosLatencySec,
    medianLatencySec: summary.medianLatencySec,
    bulkDeliveredCount: bulkDelivered.length,
    bulkTotalCount: bulkAlerts.length,
    avgEnergyPerNodeMah: summary.avgEnergyPerNodeMah,
    estimatedSurvivalHours: summary.estimatedSurvivalHours,
    depletedNodes: summary.depletedNodes,
    wifiHandshakes: summary.wifiHandshakesInitiated,
    suppressedFrames: summary.bleFramesSuppressedByCache,
    ackClearedCount: packets.filter((p) => p.ackedByOriginTick !== null).length,
  };
}

export function runAllBenchmarks() {
  const results = [];
  for (const sc of SCENARIOS) {
    for (const st of STRATEGIES) {
      results.push(runSingleBenchmark(sc, st.key));
    }
  }
  return results;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const results = runAllBenchmarks();
  console.log('\n=== MonsoonMesh Protocol & Power Efficiency Benchmark ===\n');
  for (const sc of SCENARIOS) {
    console.log(`Scenario: ${sc.label}`);
    const rows = results
      .filter((r) => r.scenario === sc.key)
      .map((r) => ({
        Strategy: r.strategy,
        'SOS PDR %': r.sosPdrPct,
        'P95 SOS (s)': r.p95SosLatencySec ?? 'N/A',
        'Bulk Media': `${r.bulkDeliveredCount}/${r.bulkTotalCount}`,
        'Energy/Node (mAh)': r.avgEnergyPerNodeMah,
        'Est. Survival (h)': r.estimatedSurvivalHours ?? 'N/A',
        'WiFi Joins': r.wifiHandshakes,
        'Cache Suppressed': r.suppressedFrames,
        'ACKs Returned': r.ackClearedCount,
      }));
    console.table(rows);
  }

  const outPath = path.join(__dirname, 'latest-results.json');
  fs.writeFileSync(outPath, JSON.stringify({ generatedAt: new Date().toISOString(), results }, null, 2) + '\n');
  console.log(`Saved benchmark report to ${outPath}`);
}
