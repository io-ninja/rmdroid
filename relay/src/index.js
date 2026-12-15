import { loadRelayConfig } from './config.js';
import { createRelayServer } from './server.js';

const config = loadRelayConfig();
const relay = createRelayServer(config);

const { host, port } = await relay.start();
console.log(
  `[rmdroid-relay] listening on http://${host}:${port} (WS: /ws/phone, API: /api/*, Pair: /pair/:code)`
);
console.log(
  `[rmdroid-relay] audit log: ${config.auditLogPath} | approval timeout: ${config.approvalTimeoutMs}ms`
);

async function shutdown(signal) {
  console.log(`[rmdroid-relay] received ${signal}, shutting down...`);
  await relay.stop();
  process.exit(0);
}

process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));
