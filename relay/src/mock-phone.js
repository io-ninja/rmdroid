import { WebSocket } from 'ws';
import { loadEnvFile, NON_SENSITIVE_ACTIONS } from './config.js';

// Tiny 1x1 transparent PNG for mock screenshot testing
const MOCK_PNG_BASE64 =
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK1cAAAAASUVORK5CYII=';

/**
 * Simulated Android phone client (rmdroid mock phone) for local E2E testing.
 * Mirrors the real Android app's security model:
 * - Only `phone_status` runs without approval popup.
 * - Every other command invokes `onApprovalPrompt(cmd)` (approve | deny | timeout).
 * - Emergency kill switch immediately blocks commands and disconnects.
 */
export class MockPhoneClient {
  constructor({
    wsUrl,
    phoneToken,
    deviceId = 'mock-pixel-asca-01',
    approvalMode = 'approve',
    onApprovalPrompt = null,
  }) {
    this.wsUrl = wsUrl;
    this.phoneToken = phoneToken;
    this.deviceId = deviceId;
    this.approvalMode = approvalMode; // 'approve' | 'deny' | 'timeout'
    this.onApprovalPrompt = onApprovalPrompt;
    this.killSwitchActive = false;
    this.actionLog = [];
    this.ws = null;
    this.pendingTimers = new Map();
  }

  connect() {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(this.wsUrl, {
        headers: {
          Authorization: `Bearer ${this.phoneToken}`,
          'X-Device-Id': this.deviceId,
        },
      });
      this.ws = ws;

      let settled = false;

      ws.on('open', () => {
        ws.send(
          JSON.stringify({
            type: 'hello',
            model: 'Mock Pixel 9',
            manufacturer: 'Google (Mock)',
            androidVersion: '15',
            sdkInt: 35,
            appVersion: '1.0.0-mock',
            killSwitchActive: this.killSwitchActive,
            capabilities: {
              accessibility: true,
              notifications: true,
              mediaProjection: true,
              location: true,
              storage: true,
            },
          })
        );
      });

      ws.on('message', async (raw) => {
        const msg = JSON.parse(raw.toString('utf8'));
        if (msg.type === 'welcome' && !settled) {
          settled = true;
          resolve(msg);
          return;
        }
        if (msg.type === 'command') {
          await this.#handleCommand(msg);
        } else if (msg.type === 'cancel') {
          const t = this.pendingTimers.get(msg.id);
          if (t) {
            clearTimeout(t);
            this.pendingTimers.delete(msg.id);
          }
          this.actionLog.push({
            id: msg.id,
            event: 'cancelled_by_relay',
            reason: msg.reason,
          });
        }
      });

      ws.on('unexpected-response', (_req, res) => {
        if (!settled) {
          settled = true;
          reject(
            Object.assign(
              new Error(`WebSocket rejected with HTTP ${res.statusCode}`),
              { statusCode: res.statusCode }
            )
          );
        }
      });

      ws.on('error', (err) => {
        if (!settled) {
          settled = true;
          reject(err);
        }
      });
    });
  }

  triggerKillSwitch() {
    this.killSwitchActive = true;
    for (const timer of this.pendingTimers.values()) clearTimeout(timer);
    this.pendingTimers.clear();
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      this.ws.send(
        JSON.stringify({
          type: 'kill_switch',
          active: true,
          reason: 'user_emergency_stop',
        })
      );
      this.ws.close(4009, 'Emergency kill switch activated');
    }
    this.actionLog.push({ event: 'kill_switch_activated' });
  }

  async close() {
    for (const timer of this.pendingTimers.values()) clearTimeout(timer);
    this.pendingTimers.clear();
    if (!this.ws) return;
    if (this.ws.readyState === WebSocket.OPEN) {
      await new Promise((resolve) => {
        this.ws.once('close', resolve);
        this.ws.close(1000, 'Mock phone closed');
      });
    }
  }

  async #handleCommand(cmd) {
    // Phone-side enforcement: NEVER trust relay's requiresApproval flag blindly
    const mustApprove = !NON_SENSITIVE_ACTIONS.has(cmd.action);

    if (this.killSwitchActive) {
      this.#sendResponse(cmd.id, {
        status: 'blocked',
        approval: 'blocked',
        error: 'Emergency kill switch active',
      });
      return;
    }

    if (mustApprove) {
      let decision = this.approvalMode;
      if (typeof this.onApprovalPrompt === 'function') {
        decision = await this.onApprovalPrompt(cmd);
      }

      if (decision === 'deny') {
        this.actionLog.push({ id: cmd.id, action: cmd.action, decision: 'denied' });
        this.#sendResponse(cmd.id, {
          status: 'denied',
          approval: 'denied',
          error: 'User tapped Tolak on phone',
        });
        return;
      }

      if (decision === 'timeout') {
        this.actionLog.push({ id: cmd.id, action: cmd.action, decision: 'timeout_wait' });
        const waitMs = Math.min(cmd.approvalTimeoutMs || 3000, 1500);
        const timer = setTimeout(() => {
          this.pendingTimers.delete(cmd.id);
          this.#sendResponse(cmd.id, {
            status: 'timeout',
            approval: 'timeout',
            error: 'Approval popup timed out on phone (default deny)',
          });
        }, waitMs);
        this.pendingTimers.set(cmd.id, timer);
        return;
      }
    }

    const result = this.#executeMockAction(cmd.action, cmd.params || {});
    this.actionLog.push({
      id: cmd.id,
      action: cmd.action,
      decision: mustApprove ? 'approved' : 'auto_allowed',
    });
    this.#sendResponse(cmd.id, {
      status: 'ok',
      approval: mustApprove ? 'approved' : 'not_required',
      result,
    });
  }

  #executeMockAction(action, params) {
    switch (action) {
      case 'phone_status':
        return {
          batteryPercent: 84,
          isCharging: false,
          temperatureC: 31.4,
          networkType: 'WIFI',
          screenInteractive: true,
          deviceLocked: false,
          model: 'Mock Pixel 9',
          androidVersion: '15',
          permissions: {
            accessibility: true,
            notificationListener: true,
            mediaProjection: true,
            location: true,
            storage: true,
          },
        };
      case 'phone_notifications':
        return {
          notifications: [
            {
              packageName: 'com.whatsapp',
              appName: 'WhatsApp',
              title: 'Asca',
              text: 'Test notifikasi rmdroid',
              timestamp: Date.now() - 15000,
              ongoing: false,
            },
          ],
        };
      case 'phone_files':
        if (params.operation === 'read') {
          return {
            path: params.path || '/sdcard/Download/notes.txt',
            content: 'Sample file content from mock phone',
            bytes: 35,
          };
        }
        return {
          path: params.path || '/sdcard/Download',
          entries: [
            { name: 'notes.txt', isDirectory: false, size: 35 },
            { name: 'DCIM', isDirectory: true, size: 0 },
          ],
        };
      case 'phone_location':
        return {
          latitude: -6.2088,
          longitude: 106.8456,
          accuracyMeters: 12.5,
          provider: 'fused',
          timestamp: Date.now(),
        };
      case 'phone_screenshot':
        return {
          mimeType: 'image/png',
          width: 1,
          height: 1,
          imageBase64: MOCK_PNG_BASE64,
        };
      case 'phone_ui_tree':
        return {
          packageName: 'com.google.android.apps.nexuslauncher',
          root: {
            className: 'android.widget.FrameLayout',
            bounds: [0, 0, 1080, 2400],
            clickable: false,
            children: [
              {
                className: 'android.widget.EditText',
                text: 'Search',
                resourceId: 'com.google.android.apps.nexuslauncher:id/search_box',
                clickable: true,
                editable: true,
                bounds: [48, 120, 1032, 240],
              },
            ],
          },
        };
      case 'phone_tap':
        return { tapped: true, x: params.x, y: params.y, durationMs: params.durationMs ?? 80 };
      case 'phone_swipe':
        return {
          swiped: true,
          from: [params.x1, params.y1],
          to: [params.x2, params.y2],
          durationMs: params.durationMs ?? 300,
        };
      case 'phone_type':
        return { typed: true, length: String(params.text || '').length };
      case 'phone_open_app':
        return {
          launched: true,
          packageName: params.packageName || 'com.android.settings',
        };
      default:
        throw new Error(`Unsupported mock action: ${action}`);
    }
  }

  #sendResponse(id, payload) {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify({ type: 'response', id, ...payload }));
    }
  }
}

// Allow running directly as CLI: `node relay/src/mock-phone.js [approve|deny|timeout]`
if (process.argv[1] && process.argv[1].endsWith('mock-phone.js')) {
  loadEnvFile();
  const mode = process.argv[2] || 'approve';
  const host = process.env.RELAY_HOST || '127.0.0.1';
  const port = process.env.RELAY_PORT || '8787';
  const client = new MockPhoneClient({
    wsUrl: `ws://${host}:${port}/ws/phone`,
    phoneToken: process.env.PHONE_TOKEN,
    deviceId: process.env.ALLOWED_DEVICE_ID || 'mock-pixel-asca-01',
    approvalMode: mode,
  });
  client
    .connect()
    .then((welcome) => {
      console.log(`[mock-phone] connected (mode=${mode}):`, welcome);
    })
    .catch((err) => {
      console.error('[mock-phone] failed to connect:', err.message);
      process.exit(1);
    });
}
