import { loadMcpConfig } from './config.js';
import { createMcpHttpServer } from './server.js';

const config = loadMcpConfig();
const mcpHttp = createMcpHttpServer(config);

const { host, port } = await mcpHttp.start();
console.log(
  `[rmdroid-mcp] Streamable HTTP MCP listening on http://${host}:${port}/mcp`
);
console.log(`[rmdroid-mcp] Relay target: ${config.relayBaseUrl}`);

async function shutdown(signal) {
  console.log(`[rmdroid-mcp] received ${signal}, shutting down...`);
  await mcpHttp.stop();
  process.exit(0);
}

process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));
