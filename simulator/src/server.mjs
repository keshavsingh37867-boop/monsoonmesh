import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { MeshSimulation, ScenarioPreset } from './meshEngine.mjs';
import { MessageType } from './packetCodec.mjs';
import { runAllBenchmarks } from '../benchmarks/run_benchmarks.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PUBLIC_DIR = path.resolve(__dirname, '../public');
const BENCH_RESULTS_PATH = path.resolve(__dirname, '../benchmarks/latest-results.json');

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
};

export function createSimulatorServer({ port = Number(process.env.PORT ?? 8787) } = {}) {
  let sim = new MeshSimulation({
    scenario: ScenarioPreset.URBAN_BLACKOUT,
    strategy: 'hybrid_adaptive',
  });
  // Seed one initial alert so the dashboard opens with live activity immediately
  sim.triggerAlert({
    nodeId: 'C-1',
    type: MessageType.SOS_CRITICAL,
    waterDepthCm: 185,
    peopleCount: 4,
    needsMedical: true,
    includeBulkMedia: true,
    note: 'Stranded on 2nd floor terrace, water rising',
  });

  let running = true;
  let speedTicksPerSec = 1;
  const sseClients = new Set();

  function loadCachedBenchmarks() {
    try {
      if (fs.existsSync(BENCH_RESULTS_PATH)) {
        return JSON.parse(fs.readFileSync(BENCH_RESULTS_PATH, 'utf8'));
      }
    } catch {
      // Fallback to computing benchmarks on demand
    }
    const results = runAllBenchmarks();
    return { generatedAt: new Date().toISOString(), results };
  }

  let cachedBenchmarks = loadCachedBenchmarks();

  function broadcastSnapshot() {
    if (sseClients.size === 0) return;
    const payload = JSON.stringify({
      running,
      speedTicksPerSec,
      snapshot: sim.getSnapshot(),
    });
    const frame = `data: ${payload}\n\n`;
    for (const res of sseClients) {
      res.write(frame);
    }
  }

  const loopHandle = setInterval(() => {
    if (!running) return;
    sim.advance(speedTicksPerSec);
    broadcastSnapshot();
  }, 1000);

  async function readJsonBody(req) {
    const chunks = [];
    for await (const chunk of req) {
      chunks.push(chunk);
    }
    const raw = Buffer.concat(chunks).toString('utf8').trim();
    return raw ? JSON.parse(raw) : {};
  }

  function sendJson(res, statusCode, data) {
    res.writeHead(statusCode, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify(data));
  }

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url ?? '/', `http://${req.headers.host ?? 'localhost'}`);
    const pathname = url.pathname;

    try {
      if (req.method === 'GET' && pathname === '/api/stream') {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream',
          'Cache-Control': 'no-cache',
          Connection: 'keep-alive',
        });
        sseClients.add(res);
        res.write(
          `data: ${JSON.stringify({ running, speedTicksPerSec, snapshot: sim.getSnapshot() })}\n\n`
        );
        req.on('close', () => sseClients.delete(res));
        return;
      }

      if (req.method === 'GET' && pathname === '/api/state') {
        return sendJson(res, 200, {
          running,
          speedTicksPerSec,
          snapshot: sim.getSnapshot(),
          benchmarks: cachedBenchmarks,
        });
      }

      if (req.method === 'POST' && pathname === '/api/play-pause') {
        const body = await readJsonBody(req);
        running = typeof body.running === 'boolean' ? body.running : !running;
        if (typeof body.speedTicksPerSec === 'number') {
          speedTicksPerSec = Math.max(1, Math.min(10, body.speedTicksPerSec));
        }
        broadcastSnapshot();
        return sendJson(res, 200, { running, speedTicksPerSec });
      }

      if (req.method === 'POST' && pathname === '/api/step') {
        const body = await readJsonBody(req);
        const ticks = Math.max(1, Math.min(300, Number(body.ticks ?? 5)));
        sim.advance(ticks);
        broadcastSnapshot();
        return sendJson(res, 200, { snapshot: sim.getSnapshot() });
      }

      if (req.method === 'POST' && pathname === '/api/reset') {
        const body = await readJsonBody(req);
        sim = new MeshSimulation({
          scenario: body.scenario ?? sim.scenario,
          strategy: body.strategy ?? sim.strategy,
          rainAttenuation: body.rainAttenuation ?? 0.85,
        });
        broadcastSnapshot();
        return sendJson(res, 200, { snapshot: sim.getSnapshot() });
      }

      if (req.method === 'POST' && pathname === '/api/alert') {
        const body = await readJsonBody(req);
        const rec = sim.triggerAlert({
          nodeId: body.nodeId || null,
          type: Number(body.type ?? MessageType.SOS_CRITICAL),
          waterDepthCm: Number(body.waterDepthCm ?? 180),
          peopleCount: Number(body.peopleCount ?? 3),
          needsMedical: Boolean(body.needsMedical),
          includeBulkMedia: body.includeBulkMedia !== false,
          note: String(body.note ?? 'Emergency SOS triggered from field node'),
        });
        broadcastSnapshot();
        return sendJson(res, 200, { packet: rec, snapshot: sim.getSnapshot() });
      }

      if (req.method === 'POST' && pathname === '/api/flood-zone') {
        const body = await readJsonBody(req);
        const zone = {
          id: `fz-${sim.floodZones.length + 1}`,
          name: String(body.name ?? `Flash Surge #${sim.floodZones.length + 1}`),
          x: Number(body.x ?? 500),
          y: Number(body.y ?? 360),
          radiusM: Number(body.radiusM ?? 130),
          depthCm: Number(body.depthCm ?? 190),
        };
        sim.floodZones.push(zone);
        sim._log('FLOOD_SURGE', `Water rose to ${zone.depthCm} cm at ${zone.name}`);
        broadcastSnapshot();
        return sendJson(res, 200, { zone, snapshot: sim.getSnapshot() });
      }

      if (req.method === 'POST' && pathname === '/api/node-battery') {
        const body = await readJsonBody(req);
        const node = sim.nodes.find((n) => n.id === body.nodeId);
        if (!node) return sendJson(res, 404, { error: 'Node not found' });
        const pct = Math.max(1, Math.min(100, Number(body.batteryPct ?? 15)));
        node.batteryPct = pct;
        node.batteryMahRemaining = (pct / 100) * 4500;
        broadcastSnapshot();
        return sendJson(res, 200, { snapshot: sim.getSnapshot() });
      }

      if (req.method === 'POST' && pathname === '/api/run-benchmarks') {
        const results = runAllBenchmarks();
        cachedBenchmarks = { generatedAt: new Date().toISOString(), results };
        return sendJson(res, 200, cachedBenchmarks);
      }

      if (req.method === 'POST' && pathname === '/api/gateway/ingest') {
        const body = await readJsonBody(req);
        const result = sim.ingestExternalGatewayUpload(body);
        broadcastSnapshot();
        return sendJson(res, 200, result);
      }

      // Static asset serving
      const safeRelPath = pathname === '/' ? 'index.html' : pathname.replace(/^\/+/, '');
      const fullPath = path.resolve(PUBLIC_DIR, safeRelPath);
      if (!fullPath.startsWith(PUBLIC_DIR) || !fs.existsSync(fullPath)) {
        res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
        res.end('Not found');
        return;
      }
      const ext = path.extname(fullPath);
      res.writeHead(200, { 'Content-Type': MIME_TYPES[ext] ?? 'application/octet-stream' });
      fs.createReadStream(fullPath).pipe(res);
    } catch (err) {
      sendJson(res, 400, { error: err.message });
    }
  });

  server.on('close', () => clearInterval(loopHandle));
  return { server, port };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const { server, port } = createSimulatorServer();
  server.listen(port, '127.0.0.1', () => {
    console.log(`MonsoonMesh Simulator Dashboard running at http://127.0.0.1:${port}`);
  });
}
