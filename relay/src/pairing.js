import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import QRCode from 'qrcode';

export const PAIR_CODE_REGEX = /^[a-f0-9]{32}$/;
export const DEFAULT_PAIR_TTL_MS = 10 * 60 * 1000; // 10 minutes
const MAX_PAIR_TTL_MS = 60 * 60 * 1000; // 1 hour upper bound
const MIN_PAIR_TTL_MS = 1000; // 1 second lower bound (useful for tests)

function sha256Hex(value) {
  return crypto.createHash('sha256').update(value, 'utf8').digest('hex');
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

export class PairingManager {
  constructor({ ttlMs = DEFAULT_PAIR_TTL_MS, storePath = null, maxActiveCodes = 32 } = {}) {
    this.defaultTtlMs = this.#clampTtl(ttlMs);
    this.storePath = storePath;
    this.maxActiveCodes = maxActiveCodes;
    /** @type {Map<string, { createdAt: number, expiresAt: number }>} */
    this.codes = new Map();
    this.#loadFromDisk();
  }

  #clampTtl(ttlMs) {
    const num = Number(ttlMs);
    if (!Number.isFinite(num) || num <= 0) return DEFAULT_PAIR_TTL_MS;
    return Math.max(MIN_PAIR_TTL_MS, Math.min(MAX_PAIR_TTL_MS, Math.floor(num)));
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
    if (!this.storePath || !fs.existsSync(this.storePath)) return;
    try {
      const raw = fs.readFileSync(this.storePath, 'utf8');
      const parsed = JSON.parse(raw);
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
      // Ignore corrupt store file and start clean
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
      const tmpPath = `${this.storePath}.tmp.${process.pid}`;
      fs.writeFileSync(tmpPath, payload, { mode: 0o600 });
      fs.chmodSync(tmpPath, 0o600);
      fs.renameSync(tmpPath, this.storePath);
    } catch (err) {
      console.error('[pairing] failed to persist pair store:', err.message);
    }
  }

  /**
   * Generates a 128-bit random one-time pairing code (32 lowercase hex chars).
   * Only the SHA-256 hash is stored in memory/disk.
   */
  create(customTtlMs) {
    const now = Date.now();
    this.#pruneExpired(now);

    const ttlMs = customTtlMs !== undefined ? this.#clampTtl(customTtlMs) : this.defaultTtlMs;
    const code = crypto.randomBytes(16).toString('hex'); // 128-bit random
    const hash = sha256Hex(code);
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
   * Atomically validates and consumes a one-time pairing code.
   * Any subsequent call with the same code returns { ok: false }.
   */
  consume(rawCode) {
    if (typeof rawCode !== 'string' || !PAIR_CODE_REGEX.test(rawCode)) {
      return { ok: false, reason: 'invalid_format' };
    }

    const now = Date.now();
    const pruned = this.#pruneExpired(now);
    const hash = sha256Hex(rawCode);
    const entry = this.codes.get(hash);

    if (!entry) {
      if (pruned) this.#saveToDisk();
      return { ok: false, reason: 'not_found_or_expired' };
    }

    // Consume immediately (single-use)
    this.codes.delete(hash);
    this.#saveToDisk();

    if (entry.expiresAt <= now) {
      return { ok: false, reason: 'expired' };
    }

    return {
      ok: true,
      codeId: hash.slice(0, 12),
      createdAt: entry.createdAt,
      expiresAt: entry.expiresAt,
    };
  }

  activeCount() {
    const pruned = this.#pruneExpired(Date.now());
    if (pruned) this.#saveToDisk();
    return this.codes.size;
  }
}

export async function renderPairingPage({ relayWsUrl, phoneToken }) {
  const payload = {
    relay_url: relayWsUrl,
    phone_token: phoneToken,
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

  const safeUrl = escapeHtml(relayWsUrl);
  const safeToken = escapeHtml(phoneToken);
  const safeJson = escapeHtml(payloadJson);

  return `<!DOCTYPE html>
<html lang="id">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="robots" content="noindex, nofollow, noarchive">
  <title>rmdroid — Pairing Sekali Pakai</title>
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
    .warn {
      background: rgba(245, 158, 11, 0.14);
      border: 1px solid rgba(245, 158, 11, 0.45);
      color: #fde68a;
      border-radius: 10px;
      padding: 10px 12px;
      font-size: 12.5px;
      line-height: 1.45;
      margin-bottom: 18px;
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
    <p class="subtitle">Scan QR di bawah dari aplikasi Android <strong>rmdroid</strong> (tombol <em>Scan QR Pairing</em>), atau salin JSON / token secara manual.</p>

    <div class="warn">
      <strong>Sekali pakai:</strong> Tautan pairing ini sudah langsung hangus setelah dibuka. Jangan tutup atau refresh halaman sebelum selesai menyalin atau memindai QR.
    </div>

    <div class="qr-wrap" aria-label="QR Code Pairing rmdroid">
      ${qrSvg}
    </div>

    <div class="actions">
      <button type="button" class="btn-primary" id="btnCopyJson">Salin JSON Pairing (untuk Paste di App)</button>
    </div>

    <div class="field">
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

    <div class="status" id="copyStatus" role="status" aria-live="polite"></div>

    <details>
      <summary>Lihat payload JSON QR</summary>
      <pre id="valPayloadJson">${safeJson}</pre>
    </details>
  </main>

  <script>
    (function () {
      var PAIR_JSON = ${escapeScriptJson(payloadJson)};
      var RELAY_URL = ${escapeScriptJson(relayWsUrl)};
      var PHONE_TOKEN = ${escapeScriptJson(phoneToken)};
      var statusEl = document.getElementById('copyStatus');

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
