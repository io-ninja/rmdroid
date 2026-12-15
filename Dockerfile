# syntax=docker/dockerfile:1

FROM node:22-alpine AS relay
WORKDIR /app

COPY relay/package.json relay/package-lock.json ./relay/
RUN cd /app/relay && npm ci --omit=dev && npm cache clean --force

COPY relay/src ./relay/src
COPY scripts/healthcheck.mjs ./scripts/healthcheck.mjs
RUN mkdir -p /app/relay/data /app/relay/logs \
    && chmod 700 /app/relay/data /app/relay/logs \
    && chown -R node:node /app

USER node
ENV NODE_ENV=production \
    RELAY_HOST=0.0.0.0 \
    RELAY_PORT=8787
EXPOSE 8787
CMD ["node", "relay/src/index.js"]

FROM node:22-alpine AS mcp
WORKDIR /app

COPY mcp/package.json mcp/package-lock.json ./mcp/
RUN cd /app/mcp && npm ci --omit=dev && npm cache clean --force

COPY mcp/src ./mcp/src
COPY scripts/healthcheck.mjs ./scripts/healthcheck.mjs
RUN chown -R node:node /app

USER node
ENV NODE_ENV=production \
    MCP_HOST=0.0.0.0 \
    MCP_PORT=8788
EXPOSE 8788
CMD ["node", "mcp/src/index.js"]
