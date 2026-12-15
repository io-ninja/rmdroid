import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import QRCode from 'qrcode';

export const PAIR_CODE_REGEX = /^\d{6}$/;
export const DEFAULT_PAIR_TTL_MS = 15 * 60 * 1000; // 15 minutes
const MAX_PAIR_TTL_MS = 60 * 60 * 1000; // 1 hour upper bound
const MIN_PAIR_TTL_MS = 1000; // 1 second lower bound (useful for tests)

function sha256Hex(value) {
  return crypto.createHash('sha256').update(value, 'utf8').digest('hex');
}

export function normalizePairCode(raw) {
  if (typeof raw !== 'string') return '';
  return raw.trim().replace(/[\s-]+/g, '');
}

function escapeHtml(str) {
  return String(str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function escapeScriptJson(value) {
  return JSON.stringify(value)
    .replace(/</g, '\\u003c')
    .replace(/>/g, '\\u003e')
    .replace(/&/g, '\\u0026')
    .replace(/\u2028/g, '\\u2028')
    .replace(/\u2029/g, '\\u2029');
}

function formatSixDigitCode(code) {
  const clean = normalizePairCode(code);
  if (clean.length === 6) {
    return `${clean.slice(0, 3)} ${clean.slice(3)}`;
  }
  return clean;
}

export class PairRateLimiter {
  constructor({
    maxIpFailures = 5,
    ipWindowMs = 5 * 60 * 1000,
    ipBlockMs = 15 * 60 * 1000,
    maxGlobalFailures = 25,
    globalWindowMs = 15 * 60 * 1000,
    globalBlockMs = 5 * 60 * 1000,
    maxTrackedIps = 2048,
  } = {}) {
    this.maxIpFailures = Math.max(1, Number(maxIpFailures) || 5);
    this.ipWindowMs = Math.max(1000, Number(ipWindowMs) || 5 * 60 * 1000);
    this.ipBlockMs = Math.max(1000, Number(ipBlockMs) || 15 * 60 * 1000);
    this.maxGlobalFailures = Math.max(1, Number(maxGlobalFailures) || 25);
    this.globalWindowMs = Math.max(1000, Number(globalWindowMs) || 15 * 60 * 1000);
    this.globalBlockMs = Math.max(1000, Number(globalBlockMs) || 5 * 60 * 1000);
    this.maxTrackedIps = maxTrackedIps;

    /** @type {Map<string, { timestamps: number[], blockedUntil: number }>} */
    this.ipRecords = new Map();
    /** @type {number[]} */
    this.globalTimestamps = [];
    this.globalBlockedUntil = 0;
  }

  #normalizeKey(clientIp) {
    const clean = String(clientIp || 'unknown').trim().slice(0, 64);
    return clean || 'unknown';
  }

  #pruneGlobal(now) {
    const cutoff = now - this.globalWindowMs;
    while (this.globalTimestamps.length > 0 && this.globalTimestamps[0] <= cutoff) {
      this.globalTimestamps.shift();
    }
    if (this.globalBlockedUntil <= now) {
      this.globalBlockedUntil = 0;
    }
  }

  #pruneIp(key, now) {
    const rec = this.ipRecords.get(key);
    if (!rec) return null;
    const cutoff = now - this.ipWindowMs;
    while (rec.timestamps.length > 0 && rec.timestamps[0] <= cutoff) {
      rec.timestamps.shift();
    }
    if (rec.blockedUntil <= now) {
      rec.blockedUntil = 0;
    }
    if (rec.timestamps.length === 0 && rec.blockedUntil === 0) {
      this.ipRecords.delete(key);
      return null;
    }
    return rec;
  }

  check(clientIp, now = Date.now()) {
    const key = this.#normalizeKey(clientIp);
    this.#pruneGlobal(now);
    if (this.globalBlockedUntil > now) {
      return {
        allowed: false,
        scope: 'global',
        retryAfterSec: Math.max(1, Math.ceil((this.globalBlockedUntil - now) / 1000)),
      };
    }

    const rec = this.#pruneIp(key, now);
    if (rec && rec.blockedUntil > now) {
      return {
        allowed: false,
        scope: 'ip',
        retryAfterSec: Math.max(1, Math.ceil((rec.blockedUntil - now) / 1000)),
      };
    }

    return { allowed: true };
  }

  recordFailure(clientIp, now = Date.now()) {
    const key = this.#normalizeKey(clientIp);
    this.#pruneGlobal(now);
    let rec = this.#pruneIp(key, now);
    if (!rec) {
      if (this.ipRecords.size >= this.maxTrackedIps) {
        const oldestKey = this.ipRecords.keys().next().value;
        this.ipRecords.delete(oldestKey);
      }
      rec = { timestamps: [], blockedUntil: 0 };
      this.ipRecords.set(key, rec);
    }

    rec.timestamps.push(now);
    this.globalTimestamps.push(now);

    if (this.globalTimestamps.length >= this.maxGlobalFailures) {
      this.globalBlockedUntil = Math.max(this.globalBlockedUntil, now + this.globalBlockMs);
      this.globalTimestamps.length = 0;
      return {
        blocked: true,
        scope: 'global',
        retryAfterSec: Math.max(1, Math.ceil((this.globalBlockedUntil - now) / 1000)),
        attemptsRemaining: 0,
      };
    }

    if (rec.timestamps.length >= this.maxIpFailures) {
      rec.blockedUntil = Math.max(rec.blockedUntil, now + this.ipBlockMs);
      rec.timestamps.length = 0;
      return {
        blocked: true,
        scope: 'ip',
        retryAfterSec: Math.max(1, Math.ceil((rec.blockedUntil - now) / 1000)),
        attemptsRemaining: 0,
      };
    }

    return {
      blocked: false,
      attemptsRemaining: Math.max(0, this.maxIpFailures - rec.timestamps.length),
    };
  }

  recordSuccess(clientIp) {
    const key = this.#normalizeKey(clientIp);
    this.ipRecords.delete(key);
  }
}

export class PairingManager {
  constructor({
    ttlMs = DEFAULT_PAIR_TTL_MS,
    storePath = null,
    maxActiveCodes = 32,
    hashSecret = '',
  } = {}) {
    this.defaultTtlMs = this.#clampTtl(ttlMs);
    this.storePath = storePath;
    this.maxActiveCodes = maxActiveCodes;
    this.hashSecret = typeof hashSecret === 'string' ? hashSecret : '';
    /** @type {Map<string, { createdAt: number, expiresAt: number }>} */
    this.codes = new Map();
    this.lastStatSig = null;
    this.#loadFromDisk();
  }

  #clampTtl(ttlMs) {
    const num = Number(ttlMs);
    if (!Number.isFinite(num) || num <= 0) return DEFAULT_PAIR_TTL_MS;
    return Math.max(MIN_PAIR_TTL_MS, Math.min(MAX_PAIR_TTL_MS, Math.floor(num)));
  }

  #hashCode(code) {
    if (this.hashSecret) {
      return crypto
        .createHmac('sha256', this.hashSecret)
        .update(code, 'utf8')
        .digest('hex');
    }
    return sha256Hex(code);
  }

  #statSignature() {
    if (!this.storePath) return null;
    try {
      const st = fs.statSync(this.storePath);
      return `${st.ino}:${st.size}:${st.mtimeMs}`;
    } catch {
      return null;
    }
  }

  #syncFromDiskIfChanged() {
    if (!this.storePath) return;
    const currentSig = this.#statSignature();
    if (currentSig === this.lastStatSig) return;
    this.#loadFromDisk();
  }

  #pruneExpired(now = Date.now()) {
    let changed = false;
    for (const [hash, entry] of this.codes.entries()) {
      if (!entry || entry.expiresAt <= now) {
        this.codes.delete(hash);
        changed = true;
      }
    }
    return changed;
  }

  #loadFromDisk() {
    if (!this.storePath) return;
    const sig = this.#statSignature();
    this.lastStatSig = sig;
    if (!sig) {
      this.codes.clear();
      return;
    }
    try {
      const raw = fs.readFileSync(this.storePath, 'utf8');
      const parsed = JSON.parse(raw);
      this.codes.clear();
      if (!parsed || !Array.isArray(parsed.entries)) return;
      const now = Date.now();
      for (const item of parsed.entries) {
        if (
          item &&
          typeof item.hash === 'string' &&
          /^[a-f0-9]{64}$/.test(item.hash) &&
          typeof item.expiresAt === 'number' &&
          item.expiresAt > now
        ) {
          this.codes.set(item.hash, {
            createdAt: Number(item.createdAt) || now,
            expiresAt: item.expiresAt,
          });
        }
      }
    } catch {
      // Ignore corrupt store file and keep in-memory state
    }
  }

  #saveToDisk() {
    if (!this.storePath) return;
    try {
      const dir = path.dirname(this.storePath);
      fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
      const entries = [];
      for (const [hash, entry] of this.codes.entries()) {
        entries.push({
          hash,
          createdAt: entry.createdAt,
          expiresAt: entry.expiresAt,
        });
      }
      const payload = JSON.stringify({ entries }, null, 2) + '\n';
      const tmpPath = `${this.storePath}.tmp.${process.pid}.${Date.now()}`;
      fs.writeFileSync(tmpPath, payload, { mode: 0o600 });
      fs.chmodSync(tmpPath, 0o600);
      fs.renameSync(tmpPath, this.storePath);
      this.lastStatSig = this.#statSignature();
    } catch (err) {
      console.error('[pairing] failed to persist pair store:', err.message);
    }
  }

  /**
   * Generates a 6-digit numeric pairing code valid for 15 minutes by default.
   * Only the keyed SHA-256 hash is stored in memory and on disk.
   */
  create(customTtlMs) {
    this.#syncFromDiskIfChanged();
    const now = Date.now();
    this.#pruneExpired(now);

    const ttlMs = customTtlMs !== undefined ? this.#clampTtl(customTtlMs) : this.defaultTtlMs;

    let code = '';
    let hash = '';
    for (let attempt = 0; attempt < 16; attempt += 1) {
      code = String(crypto.randomInt(0, 1_000_000)).padStart(6, '0');
      hash = this.#hashCode(code);
      if (!this.codes.has(hash)) break;
    }

    const expiresAt = now + ttlMs;
    this.codes.set(hash, { createdAt: now, expiresAt });

    // Evict oldest entries if cap exceeded
    while (this.codes.size > this.maxActiveCodes) {
      const oldestKey = this.codes.keys().next().value;
      this.codes.delete(oldestKey);
    }

    this.#saveToDisk();

    return {
      code,
      codeId: hash.slice(0, 12),
      createdAt: new Date(now).toISOString(),
      expiresAt: new Date(expiresAt).toISOString(),
      ttlMs,
    };
  }

  /**
   * Validates a 6-digit pairing code WITHOUT consuming it.
   * Allows opening/refreshing /pair/<code> multiple times until expiry or successful pairing.
   */
  verify(rawCode) {
    const clean = normalizePairCode(rawCode);
    if (!PAIR_CODE_REGEX.test(clean)) {
      return { ok: false, reason: 'invalid_format' };
    }

    this.#syncFromDiskIfChanged();
    const now = Date.now();
    const pruned = this.#pruneExpired(now);
    const hash = this.#hashCode(clean);
    const entry = this.codes.get(hash);

    if (!entry) {
      if (pruned) this.#saveToDisk();
      return { ok: false, reason: 'not_found_or_expired' };
    }

    if (entry.expiresAt <= now) {
      this.codes.delete(hash);
      this.#saveToDisk();
      return { ok: false, reason: 'expired' };
    }

    if (pruned) this.#saveToDisk();

    return {
      ok: true,
      code: clean,
      codeId: hash.slice(0, 12),
      createdAt: entry.createdAt,
      expiresAt: entry.expiresAt,
    };
  }

  /**
   * Validates and consumes a 6-digit pairing code once pairing succeeds.
   */
  consume(rawCode) {
    const clean = normalizePairCode(rawCode);
    if (!PAIR_CODE_REGEX.test(clean)) {
      return { ok: false, reason: 'invalid_format' };
    }

    this.#syncFromDiskIfChanged();
    const now = Date.now();
    const pruned = this.#pruneExpired(now);
    const hash = this.#hashCode(clean);
    const entry = this.codes.get(hash);

    if (!entry) {
      if (pruned) this.#saveToDisk();
      return { ok: false, reason: 'not_found_or_expired' };
    }

    this.codes.delete(hash);
    this.#saveToDisk();

    if (entry.expiresAt <= now) {
      return { ok: false, reason: 'expired' };
    }

    return {
      ok: true,
      code: clean,
      codeId: hash.slice(0, 12),
      createdAt: entry.createdAt,
      expiresAt: entry.expiresAt,
    };
  }

  clearAll() {
    this.#syncFromDiskIfChanged();
    if (this.codes.size === 0) return 0;
    const count = this.codes.size;
    this.codes.clear();
    this.#saveToDisk();
    return count;
  }

  activeCount() {
    this.#syncFromDiskIfChanged();
    const pruned = this.#pruneExpired(Date.now());
    if (pruned) this.#saveToDisk();
    return this.codes.size;
  }
}

export function renderPairingEntryPage() {
  return `<!DOCTYPE html>
<html lang="id">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="robots" content="noindex, nofollow, noarchive">
  <title>rmdroid — Pairing</title>
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      padding: 28px 14px;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      background: #0f172a;
      color: #e2e8f0;
      display: flex;
      justify-content: center;
    }
    .card {
      width: 100%;
      max-width: 420px;
      background: #1e293b;
      border: 1px solid #334155;
      border-radius: 16px;
      padding: 24px 20px;
      box-shadow: 0 12px 32px rgba(0, 0, 0, 0.35);
    }
    h1 { margin: 0 0 8px; font-size: 22px; color: #f8fafc; }
    p { margin: 0 0 18px; font-size: 13.5px; color: #94a3b8; line-height: 1.5; }
    input {
      width: 100%;
      background: #0f172a;
      border: 1px solid #334155;
      border-radius: 10px;
      padding: 14px 16px;
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
      font-size: 26px;
      letter-spacing: 0.28em;
      text-align: center;
      color: #f8fafc;
      margin-bottom: 12px;
    }
    button {
      width: 100%;
      cursor: pointer;
      border: 0;
      border-radius: 10px;
      padding: 12px 16px;
      font-size: 14px;
      font-weight: 600;
      background: #38bdf8;
      color: #082f49;
    }
    .err {
      min-height: 18px;
      margin-top: 10px;
      font-size: 12.5px;
      color: #f87171;
      text-align: center;
    }
  </style>
</head>
<body>
  <main class="card">
    <h1>Pairing rmdroid</h1>
    <p>Masukkan kode pairing 6 digit untuk menampilkan QR code dan info koneksi, atau langsung ketik kode 6 digit di aplikasi Android <strong>rmdroid</strong>.</p>
    <form id="pairForm" autocomplete="off">
      <input id="codeInput" type="text" inputmode="numeric" maxlength="7" placeholder="000000" aria-label="Kode Pairing 6 Digit" required>
      <button type="submit">Buka Halaman Pairing</button>
      <div class="err" id="errMsg" role="alert"></div>
    </form>
  </main>
  <script>
    (function () {
      var form = document.getElementById('pairForm');
      var input = document.getElementById('codeInput');
      var err = document.getElementById('errMsg');
      form.addEventListener('submit', function (e) {
        e.preventDefault();
        var code = (input.value || '').replace(/[^0-9]/g, '');
        if (!/^\\d{6}$/.test(code)) {
          err.textContent = 'Kode harus tepat 6 digit angka.';
          return;
        }
        window.location.href = '/pair/' + code;
      });
    })();
  </script>
</body>
</html>
`;
}

export function renderPairingErrorPage({ title, message, showRetryLink = true }) {
  const safeTitle = escapeHtml(title);
  const safeMsg = escapeHtml(message);
  return `<!DOCTYPE html>
<html lang="id">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="robots" content="noindex, nofollow, noarchive">
  <title>rmdroid — ${safeTitle}</title>
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      padding: 28px 14px;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      background: #0f172a;
      color: #e2e8f0;
      display: flex;
      justify-content: center;
    }
    .card {
      width: 100%;
      max-width: 420px;
      background: #1e293b;
      border: 1px solid #334155;
      border-radius: 16px;
      padding: 24px 20px;
      box-shadow: 0 12px 32px rgba(0, 0, 0, 0.35);
    }
    h1 { margin: 0 0 10px; font-size: 20px; color: #f8fafc; }
    p { margin: 0 0 16px; font-size: 13.5px; color: #cbd5e1; line-height: 1.5; }
    a {
      display: inline-block;
      text-decoration: none;
      background: #38bdf8;
      color: #082f49;
      font-weight: 600;
      font-size: 13.5px;
      padding: 10px 14px;
      border-radius: 10px;
    }
  </style>
</head>
<body>
  <main class="card">
    <h1>${safeTitle}</h1>
    <p>${safeMsg}</p>
    ${showRetryLink ? '<a href="/pair">Masukkan Kode Lain</a>' : ''}
  </main>
</body>
</html>
`;
}

export async function renderPairingPage({ pairCode, relayWsUrl, phoneToken, expiresAt }) {
  const cleanCode = normalizePairCode(pairCode);
  const displayCode = formatSixDigitCode(cleanCode);
  const payload = {
    relay_url: relayWsUrl,
    phone_token: phoneToken,
    pair_code: cleanCode,
  };
  const payloadJson = JSON.stringify(payload);

  const qrSvg = await QRCode.toString(payloadJson, {
    type: 'svg',
    errorCorrectionLevel: 'M',
    margin: 2,
    width: 280,
    color: {
      dark: '#000000',
      light: '#ffffff',
    },
  });

  const safeCode = escapeHtml(displayCode);
  const safeUrl = escapeHtml(relayWsUrl);
  const safeToken = escapeHtml(phoneToken);
  const safeJson = escapeHtml(payloadJson);
  const expiresAtMs = typeof expiresAt === 'number' ? expiresAt : Date.parse(expiresAt || '') || Date.now() + DEFAULT_PAIR_TTL_MS;
  const remainingSec = Math.max(0, Math.ceil((expiresAtMs - Date.now()) / 1000));
  const remMin = Math.floor(remainingSec / 60);
  const remSec = remainingSec % 60;
  const initialCountdown = `${String(remMin).padStart(2, '0')}:${String(remSec).padStart(2, '0')}`;

  return `<!DOCTYPE html>
<html lang="id">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="robots" content="noindex, nofollow, noarchive">
  <title>rmdroid — Pairing</title>
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      padding: 20px 14px 40px;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      background: #0f172a;
      color: #e2e8f0;
      display: flex;
      justify-content: center;
    }
    .card {
      width: 100%;
      max-width: 480px;
      background: #1e293b;
      border: 1px solid #334155;
      border-radius: 16px;
      padding: 22px 20px;
      box-shadow: 0 12px 32px rgba(0, 0, 0, 0.35);
    }
    h1 {
      margin: 0 0 6px;
      font-size: 22px;
      color: #f8fafc;
    }
    .subtitle {
      margin: 0 0 14px;
      font-size: 13px;
      color: #94a3b8;
      line-height: 1.45;
    }
    .info {
      background: rgba(56, 189, 248, 0.12);
      border: 1px solid rgba(56, 189, 248, 0.4);
      color: #bae6fd;
      border-radius: 10px;
      padding: 10px 12px;
      font-size: 12.5px;
      line-height: 1.45;
      margin-bottom: 16px;
    }
    .code-box {
      background: #0f172a;
      border: 1px solid #38bdf8;
      border-radius: 12px;
      padding: 16px 14px;
      text-align: center;
      margin-bottom: 16px;
    }
    .code-label {
      font-size: 11.5px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.08em;
      color: #94a3b8;
      margin-bottom: 6px;
    }
    .code-digits {
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
      font-size: 38px;
      font-weight: 800;
      letter-spacing: 0.16em;
      color: #f8fafc;
      margin-bottom: 10px;
      user-select: all;
      -webkit-user-select: all;
    }
    .qr-wrap {
      background: #ffffff;
      border-radius: 12px;
      padding: 14px;
      display: flex;
      justify-content: center;
      align-items: center;
      margin: 0 auto 16px;
      max-width: 308px;
    }
    .qr-wrap svg {
      width: 100%;
      max-width: 280px;
      height: auto;
      display: block;
    }
    .actions {
      display: flex;
      gap: 8px;
      margin-bottom: 18px;
    }
    button {
      cursor: pointer;
      border: 0;
      border-radius: 10px;
      padding: 11px 14px;
      font-size: 13.5px;
      font-weight: 600;
      transition: opacity 0.15s ease;
    }
    button:active { opacity: 0.8; }
    .btn-primary {
      flex: 1;
      background: #38bdf8;
      color: #082f49;
    }
    .btn-secondary {
      background: #334155;
      color: #f1f5f9;
      padding: 8px 12px;
      font-size: 12.5px;
      white-space: nowrap;
    }
    .field {
      margin-bottom: 14px;
    }
    .field label {
      display: block;
      font-size: 12px;
      font-weight: 600;
      color: #94a3b8;
      margin-bottom: 6px;
      text-transform: uppercase;
      letter-spacing: 0.04em;
    }
    .copy-row {
      display: flex;
      gap: 8px;
      align-items: stretch;
    }
    .mono {
      flex: 1;
      background: #0f172a;
      border: 1px solid #334155;
      border-radius: 10px;
      padding: 10px 12px;
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
      font-size: 12.5px;
      color: #f8fafc;
      word-break: break-all;
      user-select: all;
      -webkit-user-select: all;
    }
    .status {
      min-height: 18px;
      font-size: 12.5px;
      color: #4ade80;
      text-align: center;
      margin-top: 6px;
    }
    details {
      margin-top: 8px;
      border-top: 1px solid #334155;
      padding-top: 12px;
    }
    summary {
      cursor: pointer;
      font-size: 12.5px;
      color: #94a3b8;
    }
    pre {
      background: #0f172a;
      border: 1px solid #334155;
      border-radius: 10px;
      padding: 10px;
      font-size: 11.5px;
      overflow-x: auto;
      white-space: pre-wrap;
      word-break: break-all;
      color: #cbd5e1;
      user-select: all;
    }
  </style>
</head>
<body>
  <main class="card">
    <h1>Pairing rmdroid</h1>
    <p class="subtitle">Buka aplikasi Android <strong>rmdroid</strong>, lalu ketik <strong>kode 6 digit</strong> di bawah dan tekan <strong>Pair</strong> — atau scan QR code.</p>

    <div class="info">
      <strong>Sisa waktu: <span id="countdown">${initialCountdown}</span></strong> &middot; Halaman ini boleh dibuka atau di-refresh beberapa kali sampai pairing berhasil atau kedaluwarsa (15 menit).
    </div>

    <div class="code-box">
      <div class="code-label">Kode Pairing 6 Digit</div>
      <div class="code-digits" id="valPairCode">${safeCode}</div>
      <button type="button" class="btn-primary" id="btnCopyCode" style="width:100%;">Salin Kode 6 Digit</button>
    </div>

    <div class="qr-wrap" aria-label="QR Code Pairing rmdroid">
      ${qrSvg}
    </div>

    <div class="actions">
      <button type="button" class="btn-secondary" id="btnCopyJson" style="flex:1;padding:11px 14px;font-size:13.5px;">Salin JSON Pairing (Alternatif)</button>
    </div>

    <div class="status" id="copyStatus" role="status" aria-live="polite"></div>

    <details>
      <summary>Salin manual (Relay URL, Token, JSON)</summary>
      <div class="field" style="margin-top:12px;">
        <label>Relay URL</label>
        <div class="copy-row">
          <div class="mono" id="valRelayUrl">${safeUrl}</div>
          <button type="button" class="btn-secondary" id="btnCopyUrl">Salin</button>
        </div>
      </div>

      <div class="field">
        <label>PHONE_TOKEN</label>
        <div class="copy-row">
          <div class="mono" id="valPhoneToken">${safeToken}</div>
          <button type="button" class="btn-secondary" id="btnCopyToken">Salin</button>
        </div>
      </div>

      <pre id="valPayloadJson">${safeJson}</pre>
    </details>
  </main>

  <script>
    (function () {
      var PAIR_CODE = ${escapeScriptJson(cleanCode)};
      var PAIR_JSON = ${escapeScriptJson(payloadJson)};
      var RELAY_URL = ${escapeScriptJson(relayWsUrl)};
      var PHONE_TOKEN = ${escapeScriptJson(phoneToken)};
      var EXPIRES_AT_MS = ${Number(expiresAtMs)};
      var statusEl = document.getElementById('copyStatus');
      var countdownEl = document.getElementById('countdown');

      function updateCountdown() {
        var left = Math.max(0, Math.ceil((EXPIRES_AT_MS - Date.now()) / 1000));
        if (left <= 0) {
          countdownEl.textContent = 'Kedaluwarsa';
          return;
        }
        var m = Math.floor(left / 60);
        var s = left % 60;
        countdownEl.textContent = String(m).padStart(2, '0') + ':' + String(s).padStart(2, '0');
      }
      updateCountdown();
      setInterval(updateCountdown, 1000);

      function showStatus(msg) {
        statusEl.textContent = msg;
        clearTimeout(showStatus._t);
        showStatus._t = setTimeout(function () { statusEl.textContent = ''; }, 3000);
      }

      function copyText(text, label) {
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(text).then(function () {
            showStatus(label + ' berhasil disalin.');
          }).catch(function () {
            fallbackCopy(text, label);
          });
        } else {
          fallbackCopy(text, label);
        }
      }

      function fallbackCopy(text, label) {
        var ta = document.createElement('textarea');
        ta.value = text;
        ta.setAttribute('readonly', '');
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        try {
          document.execCommand('copy');
          showStatus(label + ' berhasil disalin.');
        } catch (e) {
          showStatus('Gagal menyalin otomatis — tahan teks lalu pilih Salin.');
        }
        document.body.removeChild(ta);
      }

      document.getElementById('btnCopyCode').addEventListener('click', function () {
        copyText(PAIR_CODE, 'Kode 6 digit');
      });
      document.getElementById('btnCopyJson').addEventListener('click', function () {
        copyText(PAIR_JSON, 'JSON pairing');
      });
      document.getElementById('btnCopyUrl').addEventListener('click', function () {
        copyText(RELAY_URL, 'Relay URL');
      });
      document.getElementById('btnCopyToken').addEventListener('click', function () {
        copyText(PHONE_TOKEN, 'PHONE_TOKEN');
      });
    })();
  </script>
</body>
</html>
`;
}
