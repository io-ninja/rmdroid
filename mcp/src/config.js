import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import dotenv from 'dotenv';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const REPO_ROOT = path.resolve(__dirname, '..', '..');

export function loadEnvFile(customEnvPath) {
  const candidates = customEnvPath
    ? [customEnvPath]
    : [path.join(REPO_ROOT, '.env'), path.join(REPO_ROOT, 'mcp', '.env')];
  for (const envPath of candidates) {
    if (fs.existsSync(envPath)) {
      dotenv.config({ path: envPath });
      return envPath;
    }
  }
  return null;
}

function assertStrongToken(name, value) {
  if (!value || typeof value !== 'string') {
    throw new Error(`Missing required environment variable: ${name}`);
  }
  if (value.startsWith('REPLACE_WITH_') || value.length < 24) {
    throw new Error(
      `Insecure ${name}: must be a strong random token (>= 24 chars, not a placeholder).`
    );
  }
  return value;
}

export function verifyBearerHeader(authHeader, expectedToken) {
  if (typeof authHeader !== 'string') return false;
  const match = authHeader.match(/^Bearer\s+(.+)$/i);
  if (!match) return false;
  const provided = Buffer.from(match[1].trim(), 'utf8');
  const expected = Buffer.from(expectedToken, 'utf8');
  if (provided.length !== expected.length) {
    crypto.timingSafeEqual(provided, provided);
    return false;
  }
  return crypto.timingSafeEqual(provided, expected);
}

export function loadMcpConfig(overrides = {}) {
  if (!overrides.skipDotenv) {
    loadEnvFile(overrides.envPath);
  }
  const env = { ...process.env, ...overrides.env };

  return {
    host: env.MCP_HOST || '127.0.0.1',
    port: Number(env.MCP_PORT ?? 8788),
    mcpToken: assertStrongToken('MCP_TOKEN', env.MCP_TOKEN),
    relayInternalToken: assertStrongToken(
      'RELAY_INTERNAL_TOKEN',
      env.RELAY_INTERNAL_TOKEN
    ),
    relayBaseUrl: (env.RELAY_BASE_URL || 'http://127.0.0.1:8787').replace(
      /\/+$/,
      ''
    ),
    commandTimeoutMs: Math.max(
      5000,
      Math.min(180000, Number(env.COMMAND_TIMEOUT_MS ?? 45000))
    ),
  };
}
