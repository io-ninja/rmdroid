import crypto from 'node:crypto';
import http from 'node:http';
import { WebSocketServer, WebSocket } from 'ws';
import { ALL_ACTIONS, requiresApproval } from './config.js';
import { AuditLogger } from './audit.js';
import { PairingManager, renderPairingPage } from './pairing.js';
import {
  DeviceRegistry,
  isValidDeviceId,
  verifyBearerHeader,
} from './security.js';

const MAX_HTTP_BODY_BYTES = 1024 * 1024; // 1 MiB
const MAX_WS_PAYLOAD_BYTES = 16 * 1024 * 1024; // 16 MiB (for screenshots)

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (chunk) => {
      total += chunk.length;
      if (total > MAX_HTTP_BODY_BYTES) {
        reject(Object.assign(new Error('Request body too large'), { statusCode: 413 }));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (chunks.length === 0) return resolve({});
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')));
      } catch {
        reject(Object.assign(new Error('Invalid JSON body'), { statusCode: 400 }));
      }
    });
    req.on('error', reject);
  });
}

function sendJson(res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

function sendNotFound(res) {
  const body = 'Not Found\n';
  res.writeHead(404, {
    'Content-Type': 'text/plain; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store, no-cache, must-revalidate, private',
    Pragma: 'no-cache',
    'Referrer-Policy': 'no-referrer',
    'X-Robots-Tag': 'noindex, nofollow',
    'X-Content-Type-Options': 'nosniff',
  });
  res.end(body);
}

export function createRelayServer(config) {
  const audit = new AuditLogger(config.auditLogPath);
  const deviceRegistry = new DeviceRegistry({
    allowedDeviceId: config.allowedDeviceId,
    storePath: config.registeredDevicePath,
  });
  const pairingManager = new PairingManager({
    ttlMs: config.pairTtlMs,
    storePath: config.pairStorePath || null,
  });

  const startedAt = Date.now();
  let phoneSocket = null;
  let phoneState = {
    connected: false,
    deviceId: null,
    connectedAt: null,
    lastHeartbeatAt: null,
    killSwitchActive: false,
    metadata: null,
  };

  /** @type {Map<string, { resolve: Function, reject: Function, timer: NodeJS.Timeout, action: string, startedAt: number, requiresApproval: boolean }>} */
  const pendingCommands = new Map();

  function rejectAllPending(status, errorMessage) {
    for (const [id, entry] of pendingCommands.entries()) {
      clearTimeout(entry.timer);
      pendingCommands.delete(id);
      const durationMs = Date.now() - entry.startedAt;
      audit.log('command_finish', {
        id,
        action: entry.action,
        status,
        error: errorMessage,
        durationMs,
      });
      entry.resolve({
        id,
        action: entry.action,
        status,
        approval: status === 'timeout' ? 'timeout' : 'aborted',
        error: errorMessage,
        durationMs,
      });
    }
  }

  function handlePhoneMessage(rawData) {
    let msg;
    try {
      msg = JSON.parse(rawData.toString('utf8'));
    } catch {
      audit.log('phone_invalid_json', { deviceId: phoneState.deviceId });
      return;
    }

    if (!msg || typeof msg.type !== 'string') return;

    switch (msg.type) {
      case 'hello': {
        phoneState.metadata = {
          model: msg.model || null,
          manufacturer: msg.manufacturer || null,
          androidVersion: msg.androidVersion || null,
          sdkInt: msg.sdkInt || null,
          appVersion: msg.appVersion || null,
          capabilities: msg.capabilities || null,
        };
        phoneState.killSwitchActive = Boolean(msg.killSwitchActive);
        phoneState.lastHeartbeatAt = new Date().toISOString();
        audit.log('phone_hello', {
          deviceId: phoneState.deviceId,
          metadata: phoneState.metadata,
          killSwitchActive: phoneState.killSwitchActive,
        });
        break;
      }

      case 'heartbeat': {
        phoneState.lastHeartbeatAt = new Date().toISOString();
        if (typeof msg.killSwitchActive === 'boolean') {
          phoneState.killSwitchActive = msg.killSwitchActive;
        }
        break;
      }

      case 'kill_switch': {
        phoneState.killSwitchActive = Boolean(msg.active);
        audit.log('phone_kill_switch', {
          deviceId: phoneState.deviceId,
          active: phoneState.killSwitchActive,
          reason: msg.reason || 'user_triggered',
        });
        if (phoneState.killSwitchActive) {
          rejectAllPending('blocked', 'Emergency kill switch activated on phone');
        }
        break;
      }

      case 'response': {
        const pending = pendingCommands.get(msg.id);
        if (!pending) {
          audit.log('phone_orphan_response', {
            id: msg.id,
            status: msg.status,
            deviceId: phoneState.deviceId,
          });
          return;
        }
        clearTimeout(pending.timer);
        pendingCommands.delete(msg.id);
        const durationMs = Date.now() - pending.startedAt;

        const normalized = {
          id: msg.id,
          action: pending.action,
          status: msg.status || 'error',
          approval:
            msg.approval ||
            (pending.requiresApproval ? 'unknown' : 'not_required'),
          result: msg.result ?? null,
          error: msg.error ?? null,
          durationMs,
        };

        audit.log('command_finish', {
          id: normalized.id,
          deviceId: phoneState.deviceId,
          action: normalized.action,
          status: normalized.status,
          approval: normalized.approval,
          error: normalized.error,
          durationMs,
          resultSummary: normalized.result,
        });

        pending.resolve(normalized);
        break;
      }

      default:
        audit.log('phone_unknown_message', {
          deviceId: phoneState.deviceId,
          type: msg.type,
        });
    }
  }

  async function sendCommand({ action, params = {}, requestId, timeoutMs }) {
    if (!ALL_ACTIONS.has(action)) {
      return {
        statusCode: 400,
        body: {
          status: 'error',
          error: `Unknown action: ${action}`,
        },
      };
    }

    const id =
      typeof requestId === 'string' && requestId.trim()
        ? requestId.trim()
        : crypto.randomUUID();
    const needsApproval = requiresApproval(action);

    audit.log('command_received', {
      id,
      action,
      requiresApproval: needsApproval,
      params,
      deviceId: phoneState.deviceId,
    });

    if (!phoneSocket || phoneSocket.readyState !== WebSocket.OPEN) {
      audit.log('command_rejected_offline', { id, action });
      return {
        statusCode: 503,
        body: {
          id,
          action,
          status: 'offline',
          approval: needsApproval ? 'not_reached' : 'not_required',
          error: 'Registered phone is not connected to relay',
        },
      };
    }

    if (phoneState.killSwitchActive) {
      audit.log('command_rejected_kill_switch', { id, action });
      return {
        statusCode: 423,
        body: {
          id,
          action,
          status: 'blocked',
          approval: 'blocked',
          error: 'Emergency kill switch is active on phone',
        },
      };
    }

    const approvalTimeoutMs = config.approvalTimeoutMs;
    const effectiveTimeoutMs = Math.max(
      2000,
      Math.min(
        config.commandTimeoutMs,
        Number(timeoutMs) || (needsApproval ? config.commandTimeoutMs : 15000)
      )
    );

    const frame = {
      type: 'command',
      id,
      action,
      params,
      requiresApproval: needsApproval,
      approvalTimeoutMs,
      timestamp: new Date().toISOString(),
    };

    const response = await new Promise((resolve) => {
      const started = Date.now();
      const timer = setTimeout(() => {
        pendingCommands.delete(id);
        // Notify phone to dismiss any pending approval popup
        if (phoneSocket && phoneSocket.readyState === WebSocket.OPEN) {
          try {
            phoneSocket.send(
              JSON.stringify({
                type: 'cancel',
                id,
                reason: 'relay_timeout',
              })
            );
          } catch {
            // ignore send failure on timeout
          }
        }
        const durationMs = Date.now() - started;
        const result = {
          id,
          action,
          status: 'timeout',
          approval: needsApproval ? 'timeout' : 'not_required',
          error: needsApproval
            ? 'Approval timed out on phone (default deny)'
            : 'Command timed out waiting for phone response',
          durationMs,
        };
        audit.log('command_finish', {
          id,
          deviceId: phoneState.deviceId,
          action,
          status: result.status,
          approval: result.approval,
          error: result.error,
          durationMs,
        });
        resolve(result);
      }, effectiveTimeoutMs);

      pendingCommands.set(id, {
        resolve,
        timer,
        action,
        startedAt: started,
        requiresApproval: needsApproval,
      });

      try {
        phoneSocket.send(JSON.stringify(frame));
      } catch (err) {
        clearTimeout(timer);
        pendingCommands.delete(id);
        const result = {
          id,
          action,
          status: 'error',
          approval: needsApproval ? 'not_reached' : 'not_required',
          error: `Failed to dispatch command to phone: ${err.message}`,
          durationMs: Date.now() - started,
        };
        audit.log('command_finish', {
          id,
          deviceId: phoneState.deviceId,
          action,
          status: 'error',
          error: result.error,
        });
        resolve(result);
      }
    });

    return {
      statusCode: 200,
      body: response,
    };
  }

  const wss = new WebSocketServer({
    noServer: true,
    maxPayload: MAX_WS_PAYLOAD_BYTES,
  });

  wss.on('connection', (ws, req, deviceId) => {
    // Replace stale connection from the same registered phone
    if (phoneSocket && phoneSocket.readyState === WebSocket.OPEN) {
      audit.log('phone_replaced', { deviceId });
      phoneSocket.close(4000, 'Replaced by newer connection from same device');
    }

    phoneSocket = ws;
    ws.isAlive = true;
    phoneState = {
      connected: true,
      deviceId,
      connectedAt: new Date().toISOString(),
      lastHeartbeatAt: new Date().toISOString(),
      killSwitchActive: false,
      metadata: null,
    };

    audit.log('phone_connected', {
      deviceId,
      remoteAddress: req.socket.remoteAddress,
    });

    ws.send(
      JSON.stringify({
        type: 'welcome',
        deviceId,
        approvalTimeoutMs: config.approvalTimeoutMs,
        serverTime: new Date().toISOString(),
      })
    );

    ws.on('pong', () => {
      ws.isAlive = true;
      phoneState.lastHeartbeatAt = new Date().toISOString();
    });

    ws.on('message', (data) => {
      handlePhoneMessage(data);
    });

    ws.on('close', (code, reasonBuf) => {
      const reason = reasonBuf ? reasonBuf.toString('utf8') : '';
      audit.log('phone_disconnected', { deviceId, code, reason });
      if (phoneSocket === ws) {
        phoneSocket = null;
        phoneState.connected = false;
        rejectAllPending('offline', 'Phone disconnected before completing command');
      }
    });

    ws.on('error', (err) => {
      audit.log('phone_ws_error', { deviceId, error: err.message });
    });
  });

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);

    // Public one-time pairing page: GET /pair/<128-bit-hex-code>
    // Handled before RELAY_INTERNAL_TOKEN check; missing/invalid/expired/reused codes return 404.
    if (url.pathname === '/pair' || url.pathname.startsWith('/pair/')) {
      if (req.method !== 'GET') {
        return sendNotFound(res);
      }
      const code = url.pathname.slice('/pair/'.length);
      if (!code || code.includes('/')) {
        return sendNotFound(res);
      }

      const consumed = pairingManager.consume(code);
      if (!consumed.ok) {
        audit.log('pair_rejected', {
          reason: consumed.reason,
          remoteAddress: req.socket.remoteAddress,
        });
        return sendNotFound(res);
      }

      audit.log('pair_consumed', {
        codeId: consumed.codeId,
        remoteAddress: req.socket.remoteAddress,
      });

      try {
        const html = await renderPairingPage({
          relayWsUrl: config.publicWsUrl || 'wss://rmdroid.i-o.my.id/ws/phone',
          phoneToken: config.phoneToken,
        });
        res.writeHead(200, {
          'Content-Type': 'text/html; charset=utf-8',
          'Content-Length': Buffer.byteLength(html),
          'Cache-Control': 'no-store, no-cache, must-revalidate, private',
          Pragma: 'no-cache',
          Expires: '0',
          'Referrer-Policy': 'no-referrer',
          'X-Robots-Tag': 'noindex, nofollow, noarchive',
          'X-Content-Type-Options': 'nosniff',
          'X-Frame-Options': 'DENY',
          'Content-Security-Policy':
            "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data:;",
        });
        res.end(html);
      } catch (err) {
        audit.log('pair_render_error', {
          codeId: consumed.codeId,
          error: err.message,
        });
        res.writeHead(500, {
          'Content-Type': 'text/plain; charset=utf-8',
          'Cache-Control': 'no-store',
        });
        res.end('Internal Server Error\n');
      }
      return;
    }

    // Every other HTTP route requires RELAY_INTERNAL_TOKEN
    if (!verifyBearerHeader(req.headers.authorization, config.internalToken)) {
      audit.log('http_auth_failed', {
        method: req.method,
        url: req.url,
        remoteAddress: req.socket.remoteAddress,
      });
      return sendJson(res, 401, { error: 'Unauthorized' });
    }

    try {
      if (req.method === 'GET' && url.pathname === '/api/health') {
        return sendJson(res, 200, {
          ok: true,
          service: 'rmdroid-relay',
          phoneConnected: phoneState.connected,
          registeredDeviceId: deviceRegistry.getRegisteredDeviceId(),
          killSwitchActive: phoneState.killSwitchActive,
          uptimeSec: Math.floor((Date.now() - startedAt) / 1000),
        });
      }

      if (req.method === 'GET' && url.pathname === '/api/phone/state') {
        return sendJson(res, 200, {
          ...phoneState,
          registeredDeviceId: deviceRegistry.getRegisteredDeviceId(),
          pendingCommands: pendingCommands.size,
        });
      }

      if (req.method === 'GET' && url.pathname === '/api/audit') {
        const limit = Number(url.searchParams.get('limit') || 50);
        return sendJson(res, 200, {
          entries: audit.readRecent(limit),
        });
      }

      if (req.method === 'POST' && url.pathname === '/api/pair/create') {
        const body = await readJsonBody(req);
        const created = pairingManager.create(body?.ttlMs);
        const baseUrl = (
          config.publicBaseUrl || 'https://rmdroid.i-o.my.id'
        ).replace(/\/+$/, '');
        const pairUrl = `${baseUrl}/pair/${created.code}`;
        audit.log('pair_created', {
          codeId: created.codeId,
          expiresAt: created.expiresAt,
          ttlMs: created.ttlMs,
        });
        return sendJson(res, 201, {
          code: created.code,
          pairUrl,
          expiresAt: created.expiresAt,
          ttlSec: Math.round(created.ttlMs / 1000),
        });
      }

      if (req.method === 'POST' && url.pathname === '/api/command') {
        const body = await readJsonBody(req);
        const { statusCode, body: result } = await sendCommand(body);
        return sendJson(res, statusCode, result);
      }

      return sendJson(res, 404, { error: 'Not found' });
    } catch (err) {
      const code = err.statusCode || 500;
      audit.log('http_error', {
        method: req.method,
        url: url.pathname,
        statusCode: code,
        error: err.message,
      });
      return sendJson(res, code, { error: err.message });
    }
  });

  server.on('upgrade', (req, socket, head) => {
    const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);

    if (url.pathname !== '/ws/phone') {
      socket.write('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }

    if (!verifyBearerHeader(req.headers.authorization, config.phoneToken)) {
      audit.log('phone_auth_failed', {
        remoteAddress: req.socket.remoteAddress,
      });
      socket.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }

    const deviceId = String(req.headers['x-device-id'] || '').trim();
    if (!isValidDeviceId(deviceId)) {
      audit.log('phone_invalid_device_id', {
        remoteAddress: req.socket.remoteAddress,
      });
      socket.write('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }

    const authz = deviceRegistry.authorize(deviceId);
    if (!authz.ok) {
      audit.log('phone_rejected_unregistered', {
        deviceId,
        registeredDeviceId: deviceRegistry.getRegisteredDeviceId(),
        reason: authz.reason,
        remoteAddress: req.socket.remoteAddress,
      });
      socket.write('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }

    if (authz.newlyRegistered) {
      audit.log('phone_registered', { deviceId });
    }

    wss.handleUpgrade(req, socket, head, (ws) => {
      wss.emit('connection', ws, req, deviceId);
    });
  });

  const heartbeatTimer = setInterval(() => {
    if (phoneSocket && phoneSocket.readyState === WebSocket.OPEN) {
      if (phoneSocket.isAlive === false) {
        audit.log('phone_heartbeat_timeout', { deviceId: phoneState.deviceId });
        phoneSocket.terminate();
        return;
      }
      phoneSocket.isAlive = false;
      phoneSocket.ping();
    }
  }, config.heartbeatIntervalMs);
  heartbeatTimer.unref();

  return {
    server,
    wss,
    audit,
    deviceRegistry,
    pairingManager,
    getState: () => ({
      ...phoneState,
      registeredDeviceId: deviceRegistry.getRegisteredDeviceId(),
      pendingCommands: pendingCommands.size,
    }),
    sendCommand,
    start() {
      return new Promise((resolve) => {
        server.listen(config.port, config.host, () => {
          const addr = server.address();
          audit.log('relay_started', {
            host: addr.address,
            port: addr.port,
            pinnedDeviceId: config.allowedDeviceId,
          });
          resolve({ host: addr.address, port: addr.port });
        });
      });
    },
    async stop() {
      clearInterval(heartbeatTimer);
      rejectAllPending('shutdown', 'Relay shutting down');
      if (phoneSocket && phoneSocket.readyState === WebSocket.OPEN) {
        phoneSocket.close(1001, 'Relay shutting down');
      }
      await new Promise((resolve) => wss.close(resolve));
      await new Promise((resolve) => server.close(resolve));
      audit.log('relay_stopped', {});
    },
  };
}
