#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '..');

function readDotEnv(envPath) {
  const vars = {};
  if (!fs.existsSync(envPath)) return vars;
  for (const line of fs.readFileSync(envPath, 'utf8').split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const eq = trimmed.indexOf('=');
    if (eq === -1) continue;
    const key = trimmed.slice(0, eq).trim();
    const val = trimmed.slice(eq + 1).trim();
    vars[key] = val;
  }
  return vars;
}

function parseArgs(argv) {
  const out = {
    relayUrl: null,
    outPath: path.join(REPO_ROOT, 'pair-url.txt'),
    ttlSec: null,
  };
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === '--relay-url' && argv[i + 1]) {
      out.relayUrl = argv[++i];
    } else if (argv[i] === '--out' && argv[i + 1]) {
      out.outPath = path.resolve(argv[++i]);
    } else if (argv[i] === '--ttl-sec' && argv[i + 1]) {
      const parsed = Number(argv[++i]);
      if (Number.isFinite(parsed) && parsed > 0) {
        out.ttlSec = parsed;
      }
    }
  }
  return out;
}

const args = parseArgs(process.argv.slice(2));
const dotEnv = readDotEnv(path.join(REPO_ROOT, '.env'));
const env = { ...dotEnv, ...process.env };

const internalToken = env.RELAY_INTERNAL_TOKEN;
if (!internalToken) {
  console.error('Error: RELAY_INTERNAL_TOKEN not found in .env or environment');
  process.exit(1);
}

const publishPort = env.RELAY_PUBLISH_PORT || '8789';
const relayBaseUrl = (args.relayUrl || `http://127.0.0.1:${publishPort}`).replace(/\/+$/, '');
const payload = args.ttlSec ? { ttlMs: Math.round(args.ttlSec * 1000) } : {};

const res = await fetch(`${relayBaseUrl}/api/pair/create`, {
  method: 'POST',
  headers: {
    Authorization: `Bearer ${internalToken}`,
    'Content-Type': 'application/json',
  },
  body: JSON.stringify(payload),
  signal: AbortSignal.timeout(5000),
});

if (!res.ok) {
  console.error(`Error: relay returned HTTP ${res.status}`);
  process.exit(1);
}

const data = await res.json();
if (!data || typeof data.pairUrl !== 'string' || !data.pairUrl || typeof data.code !== 'string') {
  console.error('Error: unexpected response from relay');
  process.exit(1);
}

// Verify the shared bind-mounted pair-codes.json reflects the created code when talking to local relay
if (!args.relayUrl) {
  const storePath = path.resolve(REPO_ROOT, env.PAIR_STORE_PATH || './relay/data/pair-codes.json');
  try {
    const store = JSON.parse(fs.readFileSync(storePath, 'utf8'));
    if (!store || !Array.isArray(store.entries) || store.entries.length === 0) {
      console.error(
        `Warning: ${storePath} has 0 entries after /api/pair/create — check container volume mount (./relay/data:/app/relay/data).`
      );
      process.exit(1);
    }
  } catch (err) {
    console.error(`Warning: failed to verify shared store ${storePath}: ${err.message}`);
    process.exit(1);
  }
}

fs.writeFileSync(args.outPath, `${data.pairUrl}\n`, { mode: 0o600 });
fs.chmodSync(args.outPath, 0o600);

const ttlMin = Math.round((Number(data.ttlSec) || 900) / 60);
console.log(`Pair URL written (mode 600): ${args.outPath}`);
console.log(`Pairing Code: ${data.code}`);
console.log(`Pair URL: ${data.pairUrl}`);
console.log(`Expires at: ${data.expiresAt} (${data.ttlSec}s / ~${ttlMin} min, reusable until paired or expired)`);
