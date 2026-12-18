import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdir, mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { preview } from '../frontend/node_modules/vite/dist/node/index.js';

const profile = await mkdtemp(join(tmpdir(), 'reconrail-orbit-'));
let server;
try {
  server = await preview({
    root: fileURLToPath(new URL('../frontend/', import.meta.url)),
    build: { outDir: fileURLToPath(new URL('../target/classes/static/', import.meta.url)) },
    preview: { host: '127.0.0.1', port: 0, strictPort: true },
  });
  const { port } = server.httpServer.address();
  const evidenceDir = fileURLToPath(new URL('../harness/evidence/orbit/', import.meta.url));
  await mkdir(evidenceDir, { recursive: true });
  const screenshots = await mkdtemp(join(evidenceDir, 'render-'));
  console.log('Orbit screenshots: ' + screenshots);
  const browser = spawn(
    process.execPath, [fileURLToPath(new URL('./verify_findings_browser.mjs', import.meta.url))],
    { stdio: ['pipe', 'inherit', 'inherit'], windowsHide: true },
  );
  const closed = once(browser, 'close');
  browser.stdin.end(JSON.stringify({ origin: `http://127.0.0.1:${port}`, orbit: true, profile, screenshots }));
  const [status] = await closed;
  process.exitCode = status ?? 1;
} finally {
  await server?.close();
  await rm(profile, { recursive: true, maxRetries: 6, retryDelay: 250 });
}
