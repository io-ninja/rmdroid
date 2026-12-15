import crypto from 'node:crypto';
import http from 'node:http';
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import { isInitializeRequest } from '@modelcontextprotocol/sdk/types.js';
import { verifyBearerHeader } from './config.js';
import { RelayClient } from './relay-client.js';
import { registerPhoneTools } from './tools.js';

const MAX_BODY_BYTES = 2 * 1024 * 1024;

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (chunk) => {
      total += chunk.length;
      if (total > MAX_BODY_BYTES) {
        reject(Object.assign(new Error('Body too large'), { statusCode: 413 }));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (chunks.length === 0) return resolve(undefined);
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')));
      } catch {
        reject(Object.assign(new Error('Invalid JSON'), { statusCode: 400 }));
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

export function createMcpHttpServer(config) {
  const relayClient = new RelayClient({
    baseUrl: config.relayBaseUrl,
    internalToken: config.relayInternalToken,
    defaultTimeoutMs: config.commandTimeoutMs,
  });

  /** @type {Map<string, { transport: StreamableHTTPServerTransport, server: McpServer }>} */
  const sessions = new Map();

  function buildMcpInstance() {
    const mcpServer = new McpServer({
      name: 'rmdroid-mcp',
      version: '1.0.0',
    });
    registerPhoneTools(mcpServer, relayClient);
    return mcpServer;
  }

  const httpServer = http.createServer(async (req, res) => {
    // Enforce Bearer authentication on EVERY route (never expose unauthenticated endpoints)
    if (!verifyBearerHeader(req.headers.authorization, config.mcpToken)) {
      return sendJson(res, 401, {
        jsonrpc: '2.0',
        error: { code: -32001, message: 'Unauthorized: invalid or missing Bearer token' },
        id: null,
      });
    }

    const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);

    if (url.pathname === '/health' && req.method === 'GET') {
      try {
        const relayHealth = await relayClient.health();
        return sendJson(res, 200, {
          ok: true,
          service: 'rmdroid-mcp',
          activeSessions: sessions.size,
          relay: relayHealth,
        });
      } catch (err) {
        return sendJson(res, 503, {
          ok: false,
          service: 'rmdroid-mcp',
          error: err.message,
        });
      }
    }

    if (url.pathname !== '/mcp') {
      return sendJson(res, 404, { error: 'Not found. Use /mcp for Streamable HTTP MCP.' });
    }

    try {
      const sessionId = req.headers['mcp-session-id'];

      if (req.method === 'POST') {
        const body = await readJsonBody(req);

        if (sessionId && sessions.has(sessionId)) {
          const entry = sessions.get(sessionId);
          await entry.transport.handleRequest(req, res, body);
          return;
        }

        if (!sessionId && isInitializeRequest(body)) {
          const mcpServer = buildMcpInstance();
          let transport;
          transport = new StreamableHTTPServerTransport({
            sessionIdGenerator: () => crypto.randomUUID(),
            onsessioninitialized: (sid) => {
              sessions.set(sid, { transport, server: mcpServer });
            },
          });

          transport.onclose = () => {
            if (transport.sessionId) {
              sessions.delete(transport.sessionId);
            }
          };

          await mcpServer.connect(transport);
          await transport.handleRequest(req, res, body);
          return;
        }

        return sendJson(res, 400, {
          jsonrpc: '2.0',
          error: {
            code: -32000,
            message: 'Bad Request: missing/invalid mcp-session-id or not an initialize request',
          },
          id: body?.id ?? null,
        });
      }

      if (req.method === 'GET' || req.method === 'DELETE') {
        if (!sessionId || !sessions.has(sessionId)) {
          return sendJson(res, 400, {
            jsonrpc: '2.0',
            error: { code: -32000, message: 'Invalid or missing mcp-session-id' },
            id: null,
          });
        }
        const entry = sessions.get(sessionId);
        await entry.transport.handleRequest(req, res);
        if (req.method === 'DELETE') {
          sessions.delete(sessionId);
        }
        return;
      }

      return sendJson(res, 405, { error: 'Method Not Allowed' });
    } catch (err) {
      const code = err.statusCode || 500;
      if (!res.headersSent) {
        return sendJson(res, code, {
          jsonrpc: '2.0',
          error: { code: -32603, message: err.message || 'Internal server error' },
          id: null,
        });
      }
    }
  });

  return {
    httpServer,
    sessions,
    start() {
      return new Promise((resolve) => {
        httpServer.listen(config.port, config.host, () => {
          const addr = httpServer.address();
          resolve({ host: addr.address, port: addr.port });
        });
      });
    },
    async stop() {
      for (const [sid, entry] of sessions.entries()) {
        try {
          await entry.transport.close();
          await entry.server.close();
        } catch {
          // ignore close errors during shutdown
        }
        sessions.delete(sid);
      }
      await new Promise((resolve) => httpServer.close(resolve));
    },
  };
}
