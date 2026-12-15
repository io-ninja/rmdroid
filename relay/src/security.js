import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

const DEVICE_ID_REGEX = /^[a-zA-Z0-9._:-]{4,128}$/;

export function timingSafeStringEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const bufA = Buffer.from(a, 'utf8');
  const bufB = Buffer.from(b, 'utf8');
  if (bufA.length !== bufB.length) {
    // Perform dummy comparison to keep timing behavior uniform
    crypto.timingSafeEqual(bufA, bufA);
    return false;
  }
  return crypto.timingSafeEqual(bufA, bufB);
}

export function verifyBearerHeader(authHeader, expectedToken) {
  if (typeof authHeader !== 'string') return false;
  const match = authHeader.match(/^Bearer\s+(.+)$/i);
  if (!match) return false;
  return timingSafeStringEqual(match[1].trim(), expectedToken);
}

export function isValidDeviceId(deviceId) {
  return typeof deviceId === 'string' && DEVICE_ID_REGEX.test(deviceId);
}

export class DeviceRegistry {
  constructor({ allowedDeviceId, storePath }) {
    this.pinnedFromEnv = allowedDeviceId || null;
    this.storePath = storePath;
    this.registeredDeviceId = this.pinnedFromEnv || this.#loadFromDisk();
  }

  #loadFromDisk() {
    try {
      if (!this.storePath || !fs.existsSync(this.storePath)) return null;
      const raw = fs.readFileSync(this.storePath, 'utf8');
      const parsed = JSON.parse(raw);
      return isValidDeviceId(parsed.deviceId) ? parsed.deviceId : null;
    } catch {
      return null;
    }
  }

  #saveToDisk(deviceId) {
    if (!this.storePath) return;
    const dir = path.dirname(this.storePath);
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    const payload = JSON.stringify(
      {
        deviceId,
        registeredAt: new Date().toISOString(),
      },
      null,
      2
    );
    fs.writeFileSync(this.storePath, payload + '\n', { mode: 0o600 });
    fs.chmodSync(this.storePath, 0o600);
  }

  getRegisteredDeviceId() {
    return this.registeredDeviceId;
  }

  /**
   * Enforces the single-registered-phone invariant.
   * - If ALLOWED_DEVICE_ID is set in .env, only that exact deviceId is accepted.
   * - Otherwise, the first authenticated device is locked and persisted to disk,
   *   and all other deviceIds are rejected until an admin removes the lock file.
   */
  authorize(deviceId) {
    if (!isValidDeviceId(deviceId)) {
      return { ok: false, reason: 'invalid_device_id' };
    }

    if (this.pinnedFromEnv) {
      if (timingSafeStringEqual(deviceId, this.pinnedFromEnv)) {
        return { ok: true, newlyRegistered: false };
      }
      return { ok: false, reason: 'device_not_allowed' };
    }

    if (!this.registeredDeviceId) {
      this.registeredDeviceId = deviceId;
      this.#saveToDisk(deviceId);
      return { ok: true, newlyRegistered: true };
    }

    if (timingSafeStringEqual(deviceId, this.registeredDeviceId)) {
      return { ok: true, newlyRegistered: false };
    }

    return { ok: false, reason: 'another_device_already_registered' };
  }
}

export function sanitizeForAudit(value, depth = 0) {
  if (depth > 5) return '[max-depth]';
  if (value === null || value === undefined) return value;
  if (typeof value === 'string') {
    if (value.length > 512) {
      return `${value.slice(0, 120)}...[truncated ${value.length} chars]`;
    }
    return value;
  }
  if (Array.isArray(value)) {
    const sliced = value.slice(0, 20).map((item) => sanitizeForAudit(item, depth + 1));
    if (value.length > 20) {
      sliced.push(`[+${value.length - 20} more items]`);
    }
    return sliced;
  }
  if (typeof value === 'object') {
    const out = {};
    for (const [k, v] of Object.entries(value)) {
      const lower = k.toLowerCase();
      if (
        lower.includes('token') ||
        lower.includes('secret') ||
        lower.includes('password') ||
        lower === 'authorization'
      ) {
        out[k] = '[REDACTED]';
      } else if (lower === 'imagebase64' || lower === 'data' && typeof v === 'string' && v.length > 512) {
        out[k] = `[base64 ${typeof v === 'string' ? v.length : 0} chars]`;
      } else {
        out[k] = sanitizeForAudit(v, depth + 1);
      }
    }
    return out;
  }
  return value;
}
