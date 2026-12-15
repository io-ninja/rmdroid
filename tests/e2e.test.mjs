import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';

import { createRelayServer } from '../relay/src/server.js';
import { MockPhoneClient } from '../relay/src/mock-phone.js';
import { createMcpHttpServer } from '../mcp/src/server.js';
import { Client } from '../mcp/node_modules/@modelcontextprotocol/sdk/dist/esm/client/index.js';
import { StreamableHTTPClientTransport } from '../mcp/node_modules/@modelcontextprotocol/sdk/dist/esm/client/streamableHttp.js';

const EXPECTED_TOOLS = [
  'phone_status',
  'phone_notifications',
  'phone_files',
  'phone_location',
  'phone_screenshot',
  'phone_ui_tree',
  'phone_tap',
  'phone_swipe',
  'phone_type',
  'phone_open_app',
];

function randToken() {
  return crypto.randomBytes(32).toString('hex');
}

test('rmdroid E2E: auth, single-phone lock, all 10 MCP tools, approval/deny/timeout, kill switch, audit log', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'rmdroid-e2e-'));
  const auditLogPath = path.join(tmpDir, 'audit.jsonl');
  const registeredDevicePath = path.join(tmpDir, 'registered-device.json');

  const phoneToken = randToken();
  const internalToken = randToken();
  const mcpToken = randToken();

  const relay = createRelayServer({
    host: '127.0.0.1',
    port: 0,
    phoneToken,
    internalToken,
    allowedDeviceId: null, // lock on first registered phone
    approvalTimeoutMs: 2000,
    commandTimeoutMs: 4000,
    auditLogPath,
    registeredDevicePath,
    heartbeatIntervalMs: 60000,
  });

  const relayAddr = await relay.start();
  const relayHttpBase = `http://127.0.0.1:${relayAddr.port}`;
  const relayWsUrl = `ws://127.0.0.1:${relayAddr.port}/ws/phone`;

  const mcpServer = createMcpHttpServer({
    host: '127.0.0.1',
    port: 0,
    mcpToken,
    relayInternalToken: internalToken,
    relayBaseUrl: relayHttpBase,
    commandTimeoutMs: 5000,
  });

  const mcpAddr = await mcpServer.start();
  const mcpUrl = `http://127.0.0.1:${mcpAddr.port}/mcp`;

  let phone = null;
  let mcpClient = null;

  try {
    // 1. Unauthenticated requests must be rejected with 401
    const unauthRelay = await fetch(`${relayHttpBase}/api/health`);
    assert.equal(unauthRelay.status, 401, 'Relay /api/health must require Bearer token');

    const unauthMcp = await fetch(mcpUrl, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'initialize', params: {} }),
    });
    assert.equal(unauthMcp.status, 401, 'MCP /mcp must require Bearer token');

    const badWsPhone = new MockPhoneClient({
      wsUrl: relayWsUrl,
      phoneToken: 'wrong-token-12345678901234567890',
      deviceId: 'asca-phone-1',
    });
    await assert.rejects(
      () => badWsPhone.connect(),
      (err) => err.statusCode === 401,
      'Phone WS must reject wrong token with 401'
    );

    // 2. First phone registers and locks the relay to one device
    const promptsSeen = [];
    let nextDecision = 'approve';

    phone = new MockPhoneClient({
      wsUrl: relayWsUrl,
      phoneToken,
      deviceId: 'asca-pixel-primary',
      onApprovalPrompt: async (cmd) => {
        promptsSeen.push(cmd.action);
        return nextDecision;
      },
    });
    const welcome = await phone.connect();
    assert.equal(welcome.deviceId, 'asca-pixel-primary');
    assert.ok(fs.existsSync(registeredDevicePath), 'Registered device lock file must be written');

    // Second phone with valid token but different device ID must be rejected (403)
    const roguePhone = new MockPhoneClient({
      wsUrl: relayWsUrl,
      phoneToken,
      deviceId: 'intruder-phone-02',
    });
    await assert.rejects(
      () => roguePhone.connect(),
      (err) => err.statusCode === 403,
      'Relay must reject second unregistered phone with 403'
    );

    // 3. Connect real MCP Client over Streamable HTTP with Bearer token
    const transport = new StreamableHTTPClientTransport(new URL(mcpUrl), {
      requestInit: {
        headers: {
          Authorization: `Bearer ${mcpToken}`,
        },
      },
    });
    mcpClient = new Client({ name: 'rmdroid-e2e-client', version: '1.0.0' });
    await mcpClient.connect(transport);

    const { tools } = await mcpClient.listTools();
    const toolNames = tools.map((t) => t.name).sort();
    assert.deepEqual(toolNames, [...EXPECTED_TOOLS].sort(), 'All 10 phone tools must be exposed');

    // 4. Non-sensitive tool: phone_status works WITHOUT popup
    const statusRes = await mcpClient.callTool({ name: 'phone_status', arguments: {} });
    assert.ok(!statusRes.isError, 'phone_status should succeed');
    const statusPayload = JSON.parse(statusRes.content[0].text);
    assert.equal(statusPayload.approval, 'not_required');
    assert.equal(statusPayload.result.batteryPercent, 84);
    assert.equal(promptsSeen.length, 0, 'phone_status must NOT trigger approval popup');

    // 5. Sensitive tools: APPROVED flow (test all 9 sensitive tools)
    nextDecision = 'approve';

    const notifRes = await mcpClient.callTool({
      name: 'phone_notifications',
      arguments: { limit: 10 },
    });
    assert.ok(!notifRes.isError);
    assert.equal(JSON.parse(notifRes.content[0].text).approval, 'approved');

    const filesRes = await mcpClient.callTool({
      name: 'phone_files',
      arguments: { operation: 'read', path: '/sdcard/Download/notes.txt' },
    });
    assert.ok(!filesRes.isError);
    assert.equal(JSON.parse(filesRes.content[0].text).result.content, 'Sample file content from mock phone');

    const locRes = await mcpClient.callTool({
      name: 'phone_location',
      arguments: { highAccuracy: true },
    });
    assert.ok(!locRes.isError);
    assert.equal(JSON.parse(locRes.content[0].text).result.latitude, -6.2088);

    const shotRes = await mcpClient.callTool({
      name: 'phone_screenshot',
      arguments: { quality: 80, maxWidth: 1080 },
    });
    assert.ok(!shotRes.isError);
    assert.equal(shotRes.content[0].type, 'image', 'phone_screenshot must return MCP image block');
    assert.equal(shotRes.content[0].mimeType, 'image/png');
    assert.equal(JSON.parse(shotRes.content[1].text).approval, 'approved');

    const uiRes = await mcpClient.callTool({
      name: 'phone_ui_tree',
      arguments: { maxDepth: 8 },
    });
    assert.ok(!uiRes.isError);
    assert.equal(JSON.parse(uiRes.content[0].text).result.root.children[0].text, 'Search');

    const tapRes = await mcpClient.callTool({
      name: 'phone_tap',
      arguments: { x: 540, y: 1200 },
    });
    assert.ok(!tapRes.isError);
    assert.equal(JSON.parse(tapRes.content[0].text).result.tapped, true);

    const swipeRes = await mcpClient.callTool({
      name: 'phone_swipe',
      arguments: { x1: 500, y1: 1800, x2: 500, y2: 400, durationMs: 250 },
    });
    assert.ok(!swipeRes.isError);
    assert.equal(JSON.parse(swipeRes.content[0].text).result.swiped, true);

    const typeRes = await mcpClient.callTool({
      name: 'phone_type',
      arguments: { text: 'Halo rmdroid', clearFirst: true },
    });
    assert.ok(!typeRes.isError);
    assert.equal(JSON.parse(typeRes.content[0].text).result.typed, true);

    const openRes = await mcpClient.callTool({
      name: 'phone_open_app',
      arguments: { packageName: 'com.android.settings' },
    });
    assert.ok(!openRes.isError);
    assert.equal(JSON.parse(openRes.content[0].text).result.launched, true);

    assert.equal(promptsSeen.length, 9, 'All 9 sensitive tools must trigger approval popups');

    // 6. Sensitive tool: DENIED flow
    nextDecision = 'deny';
    const deniedRes = await mcpClient.callTool({
      name: 'phone_tap',
      arguments: { x: 100, y: 200 },
    });
    assert.equal(deniedRes.isError, true, 'Denied action must return MCP error');
    const deniedPayload = JSON.parse(deniedRes.content[0].text);
    assert.equal(deniedPayload.status, 'denied');
    assert.equal(deniedPayload.approval, 'denied');

    // 7. Sensitive tool: TIMEOUT = DENY flow
    nextDecision = 'timeout';
    const timeoutRes = await mcpClient.callTool({
      name: 'phone_notifications',
      arguments: {},
    });
    assert.equal(timeoutRes.isError, true, 'Timed out approval must default to deny');
    const timeoutPayload = JSON.parse(timeoutRes.content[0].text);
    assert.equal(timeoutPayload.status, 'timeout');
    assert.equal(timeoutPayload.approval, 'timeout');

    // 8. Emergency Kill Switch disconnects phone and blocks subsequent commands
    phone.triggerKillSwitch();
    await new Promise((r) => setTimeout(r, 150));

    const afterKillRes = await mcpClient.callTool({
      name: 'phone_tap',
      arguments: { x: 10, y: 10 },
    });
    assert.equal(afterKillRes.isError, true);
    const afterKillPayload = JSON.parse(afterKillRes.content[0].text);
    assert.ok(
      afterKillPayload.status === 'offline' || afterKillPayload.status === 'blocked',
      `Expected offline/blocked after kill switch, got ${afterKillPayload.status}`
    );

    // 9. Verify audit log recorded security & command events and redacted screenshot base64
    const auditRaw = fs.readFileSync(auditLogPath, 'utf8').trim();
    const auditEvents = auditRaw.split('\n').map((l) => JSON.parse(l));
    const eventNames = new Set(auditEvents.map((e) => e.event));
    assert.ok(eventNames.has('http_auth_failed'));
    assert.ok(eventNames.has('phone_auth_failed'));
    assert.ok(eventNames.has('phone_registered'));
    assert.ok(eventNames.has('phone_rejected_unregistered'));
    assert.ok(eventNames.has('command_received'));
    assert.ok(eventNames.has('command_finish'));
    assert.ok(eventNames.has('phone_kill_switch'));

    const shotAudit = auditEvents.find(
      (e) => e.event === 'command_finish' && e.action === 'phone_screenshot'
    );
    assert.ok(shotAudit, 'Screenshot command must be logged in audit.jsonl');
    assert.ok(
      String(shotAudit.resultSummary?.imageBase64 || '').startsWith('[base64'),
      'Screenshot base64 must be summarized/redacted in audit log'
    );
  } finally {
    if (mcpClient) await mcpClient.close().catch(() => {});
    if (phone) await phone.close().catch(() => {});
    await mcpServer.stop();
    await relay.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('rmdroid E2E: relay-enforced timeout cancels hung popup and same-device reconnect succeeds', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'rmdroid-timeout-'));
  const auditLogPath = path.join(tmpDir, 'audit.jsonl');
  const registeredDevicePath = path.join(tmpDir, 'registered-device.json');

  const phoneToken = randToken();
  const internalToken = randToken();

  const relay = createRelayServer({
    host: '127.0.0.1',
    port: 0,
    phoneToken,
    internalToken,
    allowedDeviceId: 'asca-pinned-device',
    approvalTimeoutMs: 1500,
    commandTimeoutMs: 2500,
    auditLogPath,
    registeredDevicePath,
    heartbeatIntervalMs: 60000,
  });

  const relayAddr = await relay.start();
  const relayWsUrl = `ws://127.0.0.1:${relayAddr.port}/ws/phone`;

  // Phone that ignores the prompt longer than relay timeout (simulates frozen/unresponsive UI)
  const phone1 = new MockPhoneClient({
    wsUrl: relayWsUrl,
    phoneToken,
    deviceId: 'asca-pinned-device',
    onApprovalPrompt: () => new Promise(() => {}), // never resolves
  });
  let phone2 = null;

  try {
    await phone1.connect();

    // Relay should enforce its own timeout and send a cancel frame
    const res = await relay.sendCommand({
      action: 'phone_location',
      params: {},
      timeoutMs: 2000,
    });
    assert.equal(res.statusCode, 200);
    assert.equal(res.body.status, 'timeout');
    assert.equal(res.body.approval, 'timeout');

    await new Promise((r) => setTimeout(r, 100));
    assert.ok(
      phone1.actionLog.some((e) => e.event === 'cancelled_by_relay'),
      'Relay must send cancel frame to phone on timeout'
    );

    // Same registered device reconnects cleanly and replaces phone1
    phone2 = new MockPhoneClient({
      wsUrl: relayWsUrl,
      phoneToken,
      deviceId: 'asca-pinned-device',
      approvalMode: 'approve',
    });
    await phone2.connect();
    const okRes = await relay.sendCommand({ action: 'phone_status', params: {} });
    assert.equal(okRes.body.status, 'ok');
    assert.equal(okRes.body.approval, 'not_required');
  } finally {
    await phone1.close().catch(() => {});
    if (phone2) await phone2.close().catch(() => {});
    await relay.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('rmdroid E2E: 6-digit pairing (15m TTL, multi-open /pair page, /pair/exchange, disk sync, rate-limit, expiry)', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'rmdroid-pair-'));
  const auditLogPath = path.join(tmpDir, 'audit.jsonl');
  const registeredDevicePath = path.join(tmpDir, 'registered-device.json');
  const pairStorePath = path.join(tmpDir, 'pair-codes.json');

  const phoneToken = randToken();
  const internalToken = randToken();

  const relay = createRelayServer({
    host: '127.0.0.1',
    port: 0,
    phoneToken,
    internalToken,
    allowedDeviceId: null,
    approvalTimeoutMs: 2000,
    commandTimeoutMs: 4000,
    auditLogPath,
    registeredDevicePath,
    pairStorePath,
    publicBaseUrl: 'https://rmdroid.i-o.my.id',
    publicWsUrl: 'wss://rmdroid.i-o.my.id/ws/phone',
    pairTtlMs: 900000,
    pairRateLimit: {
      maxIpFailures: 3,
      ipWindowMs: 60000,
      ipBlockMs: 60000,
      maxGlobalFailures: 20,
      globalWindowMs: 60000,
      globalBlockMs: 60000,
    },
    heartbeatIntervalMs: 60000,
  });

  const relayAddr = await relay.start();
  const relayHttpBase = `http://127.0.0.1:${relayAddr.port}`;

  try {
    // 1. /pair entry page returns 200 without leaking secrets
    const entryRes = await fetch(`${relayHttpBase}/pair`);
    assert.equal(entryRes.status, 200);
    const entryHtml = await entryRes.text();
    assert.ok(!entryHtml.includes(phoneToken), '/pair entry page must never leak PHONE_TOKEN');
    assert.ok(entryHtml.includes('6 digit'), '/pair entry page should prompt for 6-digit code');

    // Invalid codes return 404 (use separate IP header so main IP is clean)
    assert.equal(
      (await fetch(`${relayHttpBase}/pair/invalid-code`, {
        headers: { 'CF-Connecting-IP': '198.51.100.10' },
      })).status,
      404
    );

    // 2. Creating a pairing code requires RELAY_INTERNAL_TOKEN
    const unauthCreate = await fetch(`${relayHttpBase}/api/pair/create`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{}',
    });
    assert.equal(unauthCreate.status, 401);

    // 3. Create valid 6-digit code (900s = 15m default TTL)
    const createRes = await fetch(`${relayHttpBase}/api/pair/create`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${internalToken}`,
        'Content-Type': 'application/json',
      },
      body: '{}',
    });
    assert.equal(createRes.status, 201);
    const created = await createRes.json();
    assert.match(created.code, /^\d{6}$/, 'Pairing code must be 6 digits');
    assert.equal(created.pairUrl, `https://rmdroid.i-o.my.id/pair/${created.code}`);
    assert.equal(created.ttlSec, 900);

    // Verify raw code is NOT stored in pair-codes.json (only keyed hash)
    const storeRaw = fs.readFileSync(pairStorePath, 'utf8');
    assert.ok(!storeRaw.includes(created.code), 'Raw pairing code must not be stored on disk');
    const storeParsed = JSON.parse(storeRaw);
    assert.equal(storeParsed.entries.length, 1, 'pair-codes.json must contain the created entry');

    // HEAD request must return 405 and NOT consume the code
    const headRes = await fetch(`${relayHttpBase}/pair/${created.code}`, { method: 'HEAD' });
    assert.equal(headRes.status, 405);

    // 4. GET /pair/<code> succeeds MULTIPLE times (does not burn on preview/refresh!)
    for (let i = 0; i < 3; i += 1) {
      const viewRes = await fetch(`${relayHttpBase}/pair/${created.code}`, {
        headers: { 'CF-Connecting-IP': '198.51.100.20' },
      });
      assert.equal(viewRes.status, 200, `GET /pair/<code> attempt ${i + 1} must succeed`);
      assert.match(viewRes.headers.get('content-type') || '', /text\/html/);
      assert.match(viewRes.headers.get('cache-control') || '', /no-store/);
      const html = await viewRes.text();
      assert.ok(html.includes('<svg'), 'Pairing page must include inline QR SVG');
      assert.ok(
        html.includes(`${created.code.slice(0, 3)} ${created.code.slice(3)}`),
        'Pairing page must display 6-digit code'
      );
      assert.ok(html.includes('wss://rmdroid.i-o.my.id/ws/phone'), 'Pairing page must include relay_url');
      assert.ok(html.includes(phoneToken), 'Pairing page must include phone_token for manual copy');
    }

    // 5. POST /pair/exchange succeeds and consumes the code (pairing complete)
    const exchangeRes = await fetch(`${relayHttpBase}/pair/exchange`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'CF-Connecting-IP': '198.51.100.20',
      },
      body: JSON.stringify({
        code: `${created.code.slice(0, 3)}-${created.code.slice(3)}`,
        deviceId: 'asca-pixel-test',
      }),
    });
    assert.equal(exchangeRes.status, 200);
    const exchanged = await exchangeRes.json();
    assert.equal(exchanged.ok, true);
    assert.equal(exchanged.relay_url, 'wss://rmdroid.i-o.my.id/ws/phone');
    assert.equal(exchanged.phone_token, phoneToken);

    // 6. After pairing succeeds, both GET /pair/<code> and POST /pair/exchange return 404
    const afterView = await fetch(`${relayHttpBase}/pair/${created.code}`, {
      headers: { 'CF-Connecting-IP': '198.51.100.21' },
    });
    assert.equal(afterView.status, 404, 'Code must be invalidated after successful pairing');

    const afterExchange = await fetch(`${relayHttpBase}/pair/exchange`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'CF-Connecting-IP': '198.51.100.22',
      },
      body: JSON.stringify({ code: created.code }),
    });
    assert.equal(afterExchange.status, 404, 'Reused exchange must return 404');

    // 7. Rate-limit failed pairing attempts per IP (configured maxIpFailures = 3)
    const attackerIp = '198.51.100.99';
    const f1 = await fetch(`${relayHttpBase}/pair/exchange`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': attackerIp },
      body: JSON.stringify({ code: '000001' }),
    });
    assert.equal(f1.status, 404);
    const f2 = await fetch(`${relayHttpBase}/pair/exchange`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': attackerIp },
      body: JSON.stringify({ code: '000002' }),
    });
    assert.equal(f2.status, 404);
    const f3 = await fetch(`${relayHttpBase}/pair/exchange`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': attackerIp },
      body: JSON.stringify({ code: '000003' }),
    });
    assert.equal(f3.status, 429, '3rd failed attempt must trigger rate limit 429');
    assert.ok(Number(f3.headers.get('retry-after')) > 0, '429 must include Retry-After header');

    // Subsequent attempt from blocked IP is immediately rejected with 429
    const f4 = await fetch(`${relayHttpBase}/pair/000004`, {
      headers: { 'CF-Connecting-IP': attackerIp },
    });
    assert.equal(f4.status, 429);

    // 8. Expired pairing code MUST return 404
    const shortRes = await fetch(`${relayHttpBase}/api/pair/create`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${internalToken}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ ttlMs: 1000 }),
    });
    assert.equal(shortRes.status, 201);
    const shortCreated = await shortRes.json();
    await new Promise((r) => setTimeout(r, 1150));
    const expiredRes = await fetch(`${relayHttpBase}/pair/${shortCreated.code}`, {
      headers: { 'CF-Connecting-IP': '198.51.100.30' },
    });
    assert.equal(expiredRes.status, 404, 'Expired pairing code must return 404');

    // 9. Disk sync: external modification to pair-codes.json is picked up by PairingManager
    const externalCode = '739154';
    const externalHash = crypto
      .createHmac('sha256', internalToken)
      .update(externalCode, 'utf8')
      .digest('hex');
    fs.writeFileSync(
      pairStorePath,
      JSON.stringify({
        entries: [{ hash: externalHash, createdAt: Date.now(), expiresAt: Date.now() + 60000 }],
      }),
      { mode: 0o600 }
    );
    const syncedRes = await fetch(`${relayHttpBase}/pair/${externalCode}`, {
      headers: { 'CF-Connecting-IP': '198.51.100.31' },
    });
    assert.equal(syncedRes.status, 200, 'Relay must pick up codes written to shared pair-codes.json');

    // 10. Audit log must record pairing events without leaking raw code or phoneToken
    const auditRaw = fs.readFileSync(auditLogPath, 'utf8');
    assert.ok(!auditRaw.includes(created.code), 'Audit log must never leak raw pairing code');
    assert.ok(!auditRaw.includes(phoneToken), 'Audit log must never leak PHONE_TOKEN');
    assert.ok(auditRaw.includes('pair_created'));
    assert.ok(auditRaw.includes('pair_viewed'));
    assert.ok(auditRaw.includes('pair_exchanged'));
    assert.ok(auditRaw.includes('pair_rejected'));
    assert.ok(auditRaw.includes('pair_rate_limited'));
  } finally {
    await relay.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});


