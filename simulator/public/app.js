const canvas = document.getElementById('mesh-canvas');
const ctx = canvas.getContext('2d');

const simClock = document.getElementById('sim-clock');
const btnPlayPause = document.getElementById('btn-play-pause');
const btnStep = document.getElementById('btn-step');
const btnFloodMode = document.getElementById('btn-flood-mode');
const btnDrainNode = document.getElementById('btn-drain-node');
const btnRunBench = document.getElementById('btn-run-bench');

const configForm = document.getElementById('config-form');
const selectScenario = document.getElementById('select-scenario');
const selectStrategy = document.getElementById('select-strategy');
const alertForm = document.getElementById('alert-form');
const selectNode = document.getElementById('select-node');
const inputDepth = document.getElementById('input-depth');
const depthValue = document.getElementById('depth-value');

const packetsTbody = document.getElementById('packets-tbody');
const benchTbody = document.getElementById('bench-tbody');
const eventLogEl = document.getElementById('event-log');

const hexDialog = document.getElementById('hex-dialog');
const hexDialogClose = document.getElementById('hex-dialog-close');
const hexDialogSummary = document.getElementById('hex-dialog-summary');
const hexDialogMedia = document.getElementById('hex-dialog-media');
const hexDialogBody = document.getElementById('hex-dialog-body');
const telemetryCanvas = document.getElementById('telemetry-chart');
const telemetryCtx = telemetryCanvas ? telemetryCanvas.getContext('2d') : null;

let latestSnapshot = null;
let selectedNodeId = null;
let floodDropMode = false;
let isRunning = true;

async function apiPost(path, body = {}) {
  const res = await fetch(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  return res.json();
}

function formatHexBreakdown(pkt) {
  const h = pkt.hex;
  const lines = [
    `Raw 24-Byte BLE Service Data (UUID 0xFD7A):`,
    h.match(/.{1,2}/g).join(' '),
    '',
    `[00]    Version & Type : 0x${h.slice(0, 2)}  -> ${pkt.typeName}`,
    `[01]    Priority/Flags : 0x${h.slice(2, 4)}  -> Priority ${pkt.priority}, BulkWiFi=${pkt.hasBulk}`,
    `[02-05] Message ID     : 0x${h.slice(4, 12)}`,
    `[06-07] Sender Tag     : 0x${h.slice(12, 16)} (${pkt.originNodeId})`,
    `[08]    Hops / MaxHops : 0x${h.slice(16, 18)}`,
    `[09-14] Lat/Lon (24b)  : 0x${h.slice(18, 30)} (~1.2m precision)`,
    `[15-16] Water Depth    : 0x${h.slice(30, 34)} (${pkt.waterDepthCm} cm)`,
    `[17]    Bat / People   : 0x${h.slice(34, 36)} (${pkt.peopleCount} trapped)`,
    `[18-21] Wi-Fi / Aux32  : 0x${h.slice(36, 44)}`,
    `[22-23] CRC-16/CCITT   : 0x${h.slice(44, 48)} (Verified)`,
  ];
  return lines.join('\n');
}

function openHexModal(pkt) {
  const sigText = pkt.signatureVerified ? ' · ECDSA P-256 Verified' : '';
  hexDialogSummary.textContent = `Packet ${pkt.messageIdHex} originated at ${pkt.originNodeId} (${pkt.typeName}${sigText}).`;
  hexDialogMedia.replaceChildren();

  if (pkt.mediaPreview || pkt.notePreview) {
    hexDialogMedia.hidden = false;
    if (pkt.mediaPreview?.mime?.startsWith('image/')) {
      const fig = document.createElement('figure');
      const img = document.createElement('img');
      img.src = pkt.mediaPreview.dataUrl;
      img.alt = `Flood scene uploaded from ${pkt.originNodeId}`;
      const cap = document.createElement('figcaption');
      cap.className = 'panel-hint';
      cap.textContent = `Verified field photo (${(pkt.mediaPreview.bytes / 1024).toFixed(1)} KB ${pkt.mediaPreview.mime})`;
      fig.append(img, cap);
      hexDialogMedia.append(fig);
    } else if (pkt.mediaPreview?.mime?.startsWith('audio/')) {
      const p = document.createElement('p');
      p.className = 'panel-hint';
      p.textContent = `Verified voice SOS recording (${(pkt.mediaPreview.bytes / 1024).toFixed(1)} KB)`;
      const audio = document.createElement('audio');
      audio.controls = true;
      audio.src = pkt.mediaPreview.dataUrl;
      hexDialogMedia.append(p, audio);
    }
    if (pkt.notePreview) {
      const noteEl = document.createElement('p');
      noteEl.textContent = `Field Note: ${pkt.notePreview}`;
      hexDialogMedia.append(noteEl);
    }
  } else {
    hexDialogMedia.hidden = true;
  }

  hexDialogBody.textContent = formatHexBreakdown(pkt);
  hexDialog.showModal();
}

function updateNodeOptions(nodes) {
  const previous = selectNode.value || selectedNodeId;
  selectNode.replaceChildren();
  for (const node of nodes) {
    const opt = document.createElement('option');
    opt.value = node.id;
    opt.textContent = `${node.id} (${node.role}, ${Math.round(node.batteryPct)}%)`;
    selectNode.append(opt);
  }
  if (previous && nodes.some((n) => n.id === previous)) {
    selectNode.value = previous;
    selectedNodeId = previous;
  } else if (nodes.length > 0) {
    selectNode.value = nodes[0].id;
    selectedNodeId = nodes[0].id;
  }
}

function updateKpis(summary) {
  document.getElementById('kpi-pdr').textContent = `${summary.sosPdrPct}% (${summary.sosDelivered}/${summary.sosTotal})`;
  document.getElementById('kpi-latency').textContent =
    summary.medianLatencySec !== null ? `${summary.medianLatencySec} s` : '--';
  document.getElementById('kpi-energy').textContent = `${summary.avgEnergyPerNodeMah} mAh`;
  document.getElementById('kpi-survival').textContent =
    summary.estimatedSurvivalHours !== null ? `${summary.estimatedSurvivalHours} h` : '--';
  document.getElementById('kpi-wifi-joins').textContent = String(summary.wifiHandshakesInitiated);
  document.getElementById('kpi-suppressed').textContent = String(summary.bleFramesSuppressedByCache);
  const cryptoEl = document.getElementById('kpi-crypto');
  if (cryptoEl) {
    cryptoEl.textContent = `${summary.cryptoVerifiedBundles ?? 0} verified`;
  }
  const prophetEl = document.getElementById('kpi-prophet');
  if (prophetEl) {
    prophetEl.textContent = Number(summary.avgGatewayPredictability ?? 0).toFixed(2);
  }
}

function createCell(label, content) {
  const td = document.createElement('td');
  td.dataset.label = label;
  if (typeof content === 'string') {
    td.textContent = content;
  } else {
    td.append(content);
  }
  return td;
}

function renderPacketsTable(packets) {
  packetsTbody.replaceChildren();
  if (packets.length === 0) {
    const tr = document.createElement('tr');
    const td = document.createElement('td');
    td.colSpan = 7;
    td.textContent = 'No active packets yet. Broadcast an SOS or Flood Alert to trace multi-hop routing.';
    tr.append(td);
    packetsTbody.append(tr);
    return;
  }

  for (const pkt of packets) {
    const tr = document.createElement('tr');

    const statusBadge = document.createElement('span');
    if (pkt.ackedByOriginTick !== null) {
      statusBadge.className = 'badge badge-ack';
      statusBadge.textContent = `ACKED (${pkt.deliveredLatencySec}s)`;
    } else if (pkt.deliveredToGatewayTick !== null) {
      statusBadge.className = 'badge badge-ack';
      statusBadge.textContent = `AT HQ (${pkt.deliveredLatencySec}s)`;
    } else {
      statusBadge.className = 'badge badge-transit';
      statusBadge.textContent = `IN MESH (${pkt.reachedCount} nodes)`;
    }

    const inspectBtn = document.createElement('button');
    inspectBtn.type = 'button';
    inspectBtn.className = 'btn';
    inspectBtn.textContent = 'Inspect 24B';
    inspectBtn.addEventListener('click', () => openHexModal(pkt));

    const routeText = pkt.deliveryPath
      ? `${pkt.deliveryHops} hops: ${pkt.deliveryPath.join(' -> ')}`
      : `Propagating (${pkt.reachedCount} peers)`;

    const typeLabel = pkt.cryptoSigned
      ? `${pkt.typeName} (P${pkt.priority} · ECDSA)`
      : `${pkt.typeName} (P${pkt.priority})`;

    tr.append(
      createCell('Packet ID', pkt.messageIdHex),
      createCell('Origin', pkt.originNodeId),
      createCell('Type (Priority)', typeLabel),
      createCell('Water / People', `${pkt.waterDepthCm} cm / ${pkt.peopleCount}`),
      createCell('Status', statusBadge),
      createCell('Hops & Route', routeText),
      createCell('24B BLE Frame', inspectBtn)
    );
    packetsTbody.append(tr);
  }
}

function renderBenchmarks(benchmarks) {
  if (!benchmarks?.results) return;
  benchTbody.replaceChildren();
  for (const row of benchmarks.results) {
    const tr = document.createElement('tr');
    tr.append(
      createCell('Scenario', row.scenarioLabel),
      createCell('Strategy', row.strategy),
      createCell('SOS PDR', `${row.sosPdrPct}%`),
      createCell('Energy / Node', `${row.avgEnergyPerNodeMah} mAh`),
      createCell('Survival', row.estimatedSurvivalHours ? `${row.estimatedSurvivalHours} h` : '--')
    );
    benchTbody.append(tr);
  }
}

function renderEvents(events) {
  eventLogEl.replaceChildren();
  for (const ev of events) {
    const li = document.createElement('li');
    li.className = 'event-item';
    li.textContent = `[t=${ev.tick}s] ${ev.kind}: ${ev.message}`;
    eventLogEl.append(li);
  }
}

function drawScene(snap) {
  const w = canvas.width;
  const h = canvas.height;
  ctx.clearRect(0, 0, w, h);

  // Background grid
  ctx.fillStyle = '#06101c';
  ctx.fillRect(0, 0, w, h);

  ctx.strokeStyle = 'rgba(56, 189, 248, 0.08)';
  ctx.lineWidth = 1;
  for (let gx = 0; gx <= w; gx += 80) {
    ctx.beginPath();
    ctx.moveTo(gx, 0);
    ctx.lineTo(gx, h);
    ctx.stroke();
  }
  for (let gy = 0; gy <= h; gy += 80) {
    ctx.beginPath();
    ctx.moveTo(0, gy);
    ctx.lineTo(w, gy);
    ctx.stroke();
  }

  // Flood zones
  for (const fz of snap.floodZones) {
    const grad = ctx.createRadialGradient(fz.x, fz.y, 12, fz.x, fz.y, fz.radiusM);
    grad.addColorStop(0, 'rgba(14, 165, 233, 0.36)');
    grad.addColorStop(1, 'rgba(14, 165, 233, 0.06)');
    ctx.fillStyle = grad;
    ctx.beginPath();
    ctx.arc(fz.x, fz.y, fz.radiusM, 0, Math.PI * 2);
    ctx.fill();

    ctx.strokeStyle = 'rgba(56, 189, 248, 0.5)';
    ctx.setLineDash([6, 6]);
    ctx.stroke();
    ctx.setLineDash([]);

    ctx.fillStyle = '#bae6fd';
    ctx.font = '600 13px system-ui, sans-serif';
    ctx.fillText(`${fz.name} (${fz.depthCm} cm)`, fz.x - 65, fz.y - fz.radiusM + 18);
  }

  // BLE range pulses
  for (const pulse of snap.activeBlePulses) {
    ctx.strokeStyle = 'rgba(34, 211, 238, 0.45)';
    ctx.lineWidth = 2;
    ctx.beginPath();
    ctx.arc(pulse.x, pulse.y, snap.world.bleRangeM, 0, Math.PI * 2);
    ctx.stroke();
  }

  // Active On-Demand Wi-Fi Direct high-bandwidth links
  const nodeById = new Map(snap.nodes.map((n) => [n.id, n]));
  for (const link of snap.activeWifiSessions) {
    const a = nodeById.get(link.fromId);
    const b = nodeById.get(link.toId);
    if (!a || !b) continue;
    ctx.strokeStyle = '#34d399';
    ctx.lineWidth = 3.5;
    ctx.beginPath();
    ctx.moveTo(a.x, a.y);
    ctx.lineTo(b.x, b.y);
    ctx.stroke();
  }

  // Nodes
  for (const node of snap.nodes) {
    const color =
      node.role === 'GATEWAY'
        ? '#4ade80'
        : node.role === 'BOAT'
          ? '#fbbf24'
          : node.role === 'VOLUNTEER'
            ? '#a78bfa'
            : '#38bdf8';

    if (node.hasActiveLocalSos) {
      ctx.strokeStyle = '#f87171';
      ctx.lineWidth = 2.5;
      ctx.beginPath();
      ctx.arc(node.x, node.y, 18, 0, Math.PI * 2);
      ctx.stroke();
    }

    if (node.id === selectedNodeId) {
      ctx.strokeStyle = '#ffffff';
      ctx.lineWidth = 2;
      ctx.beginPath();
      ctx.arc(node.x, node.y, 22, 0, Math.PI * 2);
      ctx.stroke();
    }

    ctx.fillStyle = color;
    ctx.beginPath();
    if (node.role === 'BOAT') {
      ctx.moveTo(node.x, node.y - 10);
      ctx.lineTo(node.x + 10, node.y + 8);
      ctx.lineTo(node.x - 10, node.y + 8);
      ctx.closePath();
    } else if (node.role === 'GATEWAY') {
      ctx.rect(node.x - 10, node.y - 10, 20, 20);
    } else {
      ctx.arc(node.x, node.y, 8, 0, Math.PI * 2);
    }
    ctx.fill();

    ctx.fillStyle = '#f8fafc';
    ctx.font = '600 12px system-ui, sans-serif';
    ctx.fillText(`${node.id} ${Math.round(node.batteryPct)}%`, node.x + 12, node.y - 4);

    if (node.queueSize > 0) {
      ctx.fillStyle = '#94a3b8';
      ctx.font = '11px system-ui, sans-serif';
      ctx.fillText(`Q:${node.queueSize}`, node.x + 12, node.y + 10);
    }
  }
}

function applyState(payload) {
  if (!payload?.snapshot) return;
  latestSnapshot = payload.snapshot;
  isRunning = payload.running ?? isRunning;
  btnPlayPause.textContent = isRunning ? 'Pause' : 'Resume';
  btnPlayPause.setAttribute('aria-pressed', String(isRunning));
  simClock.textContent = `Tick: ${latestSnapshot.tick}s (${latestSnapshot.strategy})`;

  selectScenario.value = latestSnapshot.scenario;
  selectStrategy.value = latestSnapshot.strategy;
  if (selectNode.options.length !== latestSnapshot.nodes.length) {
    updateNodeOptions(latestSnapshot.nodes);
  }
  updateKpis(latestSnapshot.summary);
  renderPacketsTable(latestSnapshot.packets);
  renderEvents(latestSnapshot.eventLog);
  drawScene(latestSnapshot);
  drawTelemetryChart(latestSnapshot.telemetryHistory || []);
}

function drawTelemetryChart(history) {
  if (!telemetryCtx || !telemetryCanvas) return;
  const w = telemetryCanvas.width;
  const h = telemetryCanvas.height;
  telemetryCtx.clearRect(0, 0, w, h);
  telemetryCtx.fillStyle = '#06101c';
  telemetryCtx.fillRect(0, 0, w, h);

  telemetryCtx.strokeStyle = 'rgba(148, 163, 184, 0.16)';
  telemetryCtx.lineWidth = 1;
  for (const pct of [25, 50, 75]) {
    const y = h - (pct / 100) * (h - 20) - 10;
    telemetryCtx.beginPath();
    telemetryCtx.moveTo(0, y);
    telemetryCtx.lineTo(w, y);
    telemetryCtx.stroke();
  }

  if (history.length < 2) {
    telemetryCtx.fillStyle = '#94a3b8';
    telemetryCtx.font = '12px system-ui, sans-serif';
    telemetryCtx.fillText('Collecting live battery, PDR, and PRoPHET samples...', 14, h / 2);
    return;
  }

  const plotLine = (selector, color, dashed = false) => {
    telemetryCtx.save();
    telemetryCtx.strokeStyle = color;
    telemetryCtx.lineWidth = 2.2;
    if (dashed) telemetryCtx.setLineDash([5, 4]);
    telemetryCtx.beginPath();
    history.forEach((pt, idx) => {
      const x = (idx / (history.length - 1)) * (w - 20) + 10;
      const val = Math.max(0, Math.min(100, selector(pt)));
      const y = h - (val / 100) * (h - 20) - 10;
      if (idx === 0) telemetryCtx.moveTo(x, y);
      else telemetryCtx.lineTo(x, y);
    });
    telemetryCtx.stroke();
    telemetryCtx.restore();
  };

  plotLine((p) => p.avgBatteryPct, '#38bdf8');
  plotLine((p) => p.sosPdrPct, '#4ade80');
  plotLine((p) => (p.avgPredictability ?? 0) * 100, '#fbbf24', true);
}

canvas.addEventListener('click', async (e) => {
  if (!latestSnapshot) return;
  const rect = canvas.getBoundingClientRect();
  const x = ((e.clientX - rect.left) / rect.width) * canvas.width;
  const y = ((e.clientY - rect.top) / rect.height) * canvas.height;

  if (floodDropMode) {
    const res = await apiPost('/api/flood-zone', {
      x: Math.round(x),
      y: Math.round(y),
      depthCm: Number(inputDepth.value),
      radiusM: 125,
    });
    applyState({ snapshot: res.snapshot });
    return;
  }

  let closest = null;
  let minD = 32;
  for (const node of latestSnapshot.nodes) {
    const d = Math.hypot(node.x - x, node.y - y);
    if (d < minD) {
      minD = d;
      closest = node;
    }
  }
  if (closest) {
    selectedNodeId = closest.id;
    selectNode.value = closest.id;
    drawScene(latestSnapshot);
  }
});

btnPlayPause.addEventListener('click', async () => {
  const res = await apiPost('/api/play-pause', { running: !isRunning });
  isRunning = res.running;
  btnPlayPause.textContent = isRunning ? 'Pause' : 'Resume';
  btnPlayPause.setAttribute('aria-pressed', String(isRunning));
});

btnStep.addEventListener('click', async () => {
  const res = await apiPost('/api/step', { ticks: 15 });
  applyState({ snapshot: res.snapshot });
});

btnFloodMode.addEventListener('click', () => {
  floodDropMode = !floodDropMode;
  btnFloodMode.setAttribute('aria-pressed', String(floodDropMode));
  btnFloodMode.textContent = floodDropMode ? 'Flood Mode: ON (Click Map)' : 'Drop Flood Surge';
});

inputDepth.addEventListener('input', () => {
  depthValue.textContent = inputDepth.value;
});

configForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  const res = await apiPost('/api/reset', {
    scenario: selectScenario.value,
    strategy: selectStrategy.value,
  });
  updateNodeOptions(res.snapshot.nodes);
  applyState({ snapshot: res.snapshot });
});

alertForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  const fd = new FormData(alertForm);
  const res = await apiPost('/api/alert', {
    nodeId: fd.get('nodeId'),
    type: Number(fd.get('type')),
    waterDepthCm: Number(fd.get('waterDepthCm')),
    peopleCount: Number(fd.get('peopleCount')),
    includeBulkMedia: document.getElementById('input-bulk').checked,
  });
  applyState({ snapshot: res.snapshot });
});

btnDrainNode.addEventListener('click', async () => {
  if (!selectNode.value) return;
  const res = await apiPost('/api/node-battery', { nodeId: selectNode.value, batteryPct: 15 });
  applyState({ snapshot: res.snapshot });
});

btnRunBench.addEventListener('click', async () => {
  btnRunBench.disabled = true;
  btnRunBench.textContent = 'Running Benchmarks...';
  try {
    const data = await apiPost('/api/run-benchmarks');
    renderBenchmarks(data);
  } finally {
    btnRunBench.disabled = false;
    btnRunBench.textContent = 'Re-Run Benchmark Suite';
  }
});

hexDialogClose.addEventListener('click', () => hexDialog.close());

async function init() {
  const res = await fetch('/api/state');
  const data = await res.json();
  applyState(data);
  renderBenchmarks(data.benchmarks);

  const es = new EventSource('/api/stream');
  es.onmessage = (event) => {
    const payload = JSON.parse(event.data);
    applyState(payload);
  };
  es.onerror = () => {
    document.getElementById('stream-badge').textContent = 'Reconnecting...';
  };
  es.onopen = () => {
    document.getElementById('stream-badge').textContent = 'Live Stream';
  };
}

init();
