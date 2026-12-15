#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';

const target = process.argv[2];
if (target !== 'relay' && target !== 'mcp') {
  process.exit(1);
}

function readEnvToken(key) {
  if (process.env[key]) return process.env[key];
  const envPath = path.resolve('/app/.env');
  if (!fs.existsSync(envPath)) return '';
  for (const line of fs.readFileSync(envPath, 'utf8').split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const eq = trimmed.indexOf('=');
    if (eq === -1) continue;
    if (trimmed.slice(0, eq).trim() === key) {
      return trimmed.slice(eq + 1).trim();
    }
  }
  return '';
}

const url =
  target === 'relay'
    ? `http://127.0.0.1:${process.env.RELAY_PORT || 8787}/api/health`
    : `http://127.0.0.1:${process.env.MCP_PORT || 8788}/health`;
const tokenKey = target === 'relay' ? 'RELAY_INTERNAL_TOKEN' : 'MCP_TOKEN';
const token = readEnvToken(tokenKey);

if (!token) process.exit(1);

try {
  const res = await fetch(url, {
    headers: { Authorization: `Bearer ${token}` },
    signal: AbortSignal.timeout(4000),
  });
  process.exit(res.ok ? 0 : 1);
} catch {
  process.exit(1);
}
