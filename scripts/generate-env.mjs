#!/usr/bin/env node
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..');
const envPath = path.join(repoRoot, '.env');

if (fs.existsSync(envPath) && !process.argv.includes('--force')) {
  fs.chmodSync(envPath, 0o600);
  console.log(`[gen-env] ${envPath} already exists (ensured mode 600). Use --force to regenerate.`);
  process.exit(0);
}

const genToken = () => crypto.randomBytes(32).toString('hex');

const content = `# rmdroid local secrets (mode 600 — NEVER commit!)
RELAY_HOST=127.0.0.1
RELAY_PORT=8787
MCP_HOST=127.0.0.1
MCP_PORT=8788

PHONE_TOKEN=${genToken()}
RELAY_INTERNAL_TOKEN=${genToken()}
MCP_TOKEN=${genToken()}

# Optional: pin exact Device ID shown in the Android app (leave empty to lock on first pairing)
ALLOWED_DEVICE_ID=

APPROVAL_TIMEOUT_MS=30000
COMMAND_TIMEOUT_MS=45000

RELAY_BASE_URL=http://127.0.0.1:8787
AUDIT_LOG_PATH=./relay/logs/audit.jsonl
REGISTERED_DEVICE_PATH=./relay/data/registered-device.json
`;

fs.writeFileSync(envPath, content, { encoding: 'utf8', mode: 0o600 });
fs.chmodSync(envPath, 0o600);
console.log(`[gen-env] generated ${envPath} with strong random tokens (mode 600).`);
