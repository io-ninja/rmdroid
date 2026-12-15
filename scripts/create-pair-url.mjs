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
  };
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === '--relay-url' && argv[i + 1]) {
      out.relayUrl = argv[++i];
    } else if (argv[i] === '--out' && argv[i + 1]) {
      out.outPath = path.resolve(argv[++i]);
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

const res = await fetch(`${relayBaseUrl}/api/pair/create`, {
  method: 'POST',
  headers: {
    Authorization: `Bearer ${internalToken}`,
    'Content-Type': 'application/json',
  },
  body: '{}',
  signal: AbortSignal.timeout(5000),
});

if (!res.ok) {
  console.error(`Error: relay returned HTTP ${res.status}`);
  process.exit(1);
}

const data = await res.json();
if (!data || typeof data.pairUrl !== 'string' || !data.pairUrl) {
  console.error('Error: unexpected response from relay');
  process.exit(1);
}

fs.writeFileSync(args.outPath, `${data.pairUrl}\n`, { mode: 0o600 });
fs.chmodSync(args.outPath, 0o600);

console.log(`Pair URL written (mode 600): ${args.outPath}`);
console.log(`Pair URL: ${data.pairUrl}`);
console.log(`Expires at: ${data.expiresAt} (${data.ttlSec}s)`);
