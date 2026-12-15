import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import dotenv from 'dotenv';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const REPO_ROOT = path.resolve(__dirname, '..', '..');

export const NON_SENSITIVE_ACTIONS = new Set(['phone_status']);

export const SENSITIVE_ACTIONS = new Set([
  'phone_notifications',
  'phone_files',
  'phone_location',
  'phone_screenshot',
  'phone_ui_tree',
  'phone_tap',
  'phone_swipe',
  'phone_type',
  'phone_open_app',
]);

export const ALL_ACTIONS = new Set([
  ...NON_SENSITIVE_ACTIONS,
  ...SENSITIVE_ACTIONS,
]);

export function requiresApproval(action) {
  return !NON_SENSITIVE_ACTIONS.has(action);
}

export function loadEnvFile(customEnvPath) {
  const candidates = customEnvPath
    ? [customEnvPath]
    : [path.join(REPO_ROOT, '.env'), path.join(REPO_ROOT, 'relay', '.env')];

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

export function loadRelayConfig(overrides = {}) {
  if (!overrides.skipDotenv) {
    loadEnvFile(overrides.envPath);
  }
  const env = { ...process.env, ...overrides.env };

  const host = env.RELAY_HOST || '127.0.0.1';
  const port = Number(env.RELAY_PORT ?? 8787);
  const phoneToken = assertStrongToken('PHONE_TOKEN', env.PHONE_TOKEN);
  const internalToken = assertStrongToken(
    'RELAY_INTERNAL_TOKEN',
    env.RELAY_INTERNAL_TOKEN
  );

  const approvalTimeoutMs = Math.max(
    1000,
    Math.min(120000, Number(env.APPROVAL_TIMEOUT_MS ?? 30000))
  );
  const commandTimeoutMs = Math.max(
    approvalTimeoutMs + 2000,
    Math.min(180000, Number(env.COMMAND_TIMEOUT_MS ?? 45000))
  );

  const auditLogPath = path.resolve(
    REPO_ROOT,
    env.AUDIT_LOG_PATH || './relay/logs/audit.jsonl'
  );
  const registeredDevicePath = path.resolve(
    REPO_ROOT,
    env.REGISTERED_DEVICE_PATH || './relay/data/registered-device.json'
  );
  const pairStorePath = path.resolve(
    REPO_ROOT,
    env.PAIR_STORE_PATH || './relay/data/pair-codes.json'
  );
  const publicBaseUrl = (
    env.RELAY_PUBLIC_URL || 'https://rmdroid.i-o.my.id'
  )
    .trim()
    .replace(/\/+$/, '');
  const publicWsUrl = (
    env.RELAY_PUBLIC_WS_URL || 'wss://rmdroid.i-o.my.id/ws/phone'
  ).trim();
  const pairTtlMs = Math.max(
    1000,
    Math.min(3600000, Number(env.PAIR_TTL_MS ?? 600000))
  );

  return {
    host,
    port,
    phoneToken,
    internalToken,
    allowedDeviceId: (env.ALLOWED_DEVICE_ID || '').trim() || null,
    approvalTimeoutMs,
    commandTimeoutMs,
    auditLogPath,
    registeredDevicePath,
    pairStorePath,
    publicBaseUrl,
    publicWsUrl,
    pairTtlMs,
    heartbeatIntervalMs: Number(env.HEARTBEAT_INTERVAL_MS ?? 25000),
  };
}
