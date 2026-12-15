import fs from 'node:fs';
import path from 'node:path';
import { sanitizeForAudit } from './security.js';

export class AuditLogger {
  constructor(filePath) {
    this.filePath = filePath;
    this.#ensureDir();
  }

  #ensureDir() {
    const dir = path.dirname(this.filePath);
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  }

  log(event, details = {}) {
    const entry = {
      ts: new Date().toISOString(),
      event,
      ...sanitizeForAudit(details),
    };
    const line = JSON.stringify(entry) + '\n';
    try {
      this.#ensureDir();
      fs.appendFileSync(this.filePath, line, { encoding: 'utf8', mode: 0o600 });
    } catch (err) {
      console.error('[audit] failed to write audit log:', err.message);
    }
    return entry;
  }

  readRecent(limit = 50) {
    const safeLimit = Math.max(1, Math.min(500, Number(limit) || 50));
    if (!fs.existsSync(this.filePath)) return [];
    const content = fs.readFileSync(this.filePath, 'utf8').trim();
    if (!content) return [];
    const lines = content.split('\n');
    return lines
      .slice(-safeLimit)
      .map((line) => {
        try {
          return JSON.parse(line);
        } catch {
          return { raw: line };
        }
      });
  }
}
