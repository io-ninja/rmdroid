import { z } from 'zod';

function formatRelayResult(res, { isImage = false } = {}) {
  if (!res || res.status !== 'ok') {
    return {
      isError: true,
      content: [
        {
          type: 'text',
          text: JSON.stringify(
            {
              status: res?.status || 'error',
              approval: res?.approval || 'unknown',
              error: res?.error || 'Command failed',
              id: res?.id,
              durationMs: res?.durationMs,
            },
            null,
            2
          ),
        },
      ],
    };
  }

  if (isImage && res.result?.imageBase64) {
    const { imageBase64, mimeType = 'image/png', ...meta } = res.result;
    return {
      content: [
        {
          type: 'image',
          data: imageBase64,
          mimeType,
        },
        {
          type: 'text',
          text: JSON.stringify(
            {
              status: 'ok',
              approval: res.approval,
              id: res.id,
              durationMs: res.durationMs,
              meta,
            },
            null,
            2
          ),
        },
      ],
    };
  }

  return {
    content: [
      {
        type: 'text',
        text: JSON.stringify(
          {
            status: 'ok',
            approval: res.approval,
            id: res.id,
            durationMs: res.durationMs,
            result: res.result,
          },
          null,
          2
        ),
      },
    ],
  };
}

export function registerPhoneTools(mcpServer, relayClient) {
  mcpServer.tool(
    'phone_status',
    'Read phone battery, charging status, network, screen state, and permission readiness. Does NOT require user approval popup.',
    {},
    async () => {
      const res = await relayClient.execute('phone_status', {});
      return formatRelayResult(res);
    }
  );

  mcpServer.tool(
    'phone_notifications',
    'Read active and recent notifications on the phone. SENSITIVE: triggers approval popup on phone (timeout = deny).',
    {
      limit: z
        .number()
        .int()
        .min(1)
        .max(100)
        .optional()
        .describe('Maximum number of notifications to return (default 20)'),
      packageName: z
        .string()
        .max(200)
        .optional()
        .describe('Optional Android package name filter (e.g. com.whatsapp)'),
    },
    async (args) => {
      const res = await relayClient.execute('phone_notifications', args);
      return formatRelayResult(res);
    }
  );

  mcpServer.tool(
    'phone_files',
    'List directories, stat files, or read small text files under shared storage (/sdcard). SENSITIVE: triggers approval popup on phone (timeout = deny).',
    {
      operation: z
        .enum(['list', 'read', 'stat'])
        .default('list')
        .describe('File operation: list directory, read UTF-8 text file, or stat path'),
      path: z
        .string()
        .max(512)
        .default('/sdcard')
        .describe('Path inside shared storage (e.g. /sdcard/Download or Download/notes.txt)'),
      maxBytes: z
        .number()
        .int()
        .min(1)
        .max(131072)
        .optional()
        .describe('Max bytes to read when operation=read (default 32768, max 131072)'),
    },
    async (args) => {
      const res = await relayClient.execute('phone_files', args);
      return formatRelayResult(res);
    }
  );

  mcpServer.tool(
    'phone_location',
    'Get current phone GPS/network location (latitude, longitude, accuracy). SENSITIVE: triggers approval popup on phone (timeout = deny).',
    {
      highAccuracy: z
        .boolean()
        .optional()
        .default(false)
        .describe('Request GPS high accuracy fix if true; otherwise last known / balanced fix'),
    },
    async (args) => {
      const res = await relayClient.execute('phone_location', args);
      return formatRelayResult(res);
    }
  );

  mcpServer.tool(
    'phone_screenshot',
    'Capture current phone screen via MediaProjection. SENSITIVE: triggers approval popup on phone (timeout = deny).',
    {
      quality: z
        .number()
        .int()
        .min(20)
        .max(100)
        .optional()
        .default(75)
        .describe('JPEG/WEBP compression quality (20-100, default 75)'),
      maxWidth: z
        .number()
        .int()
        .min(240)
        .max(2160)
        .optional()
        .default(1080)
        .describe('Max screenshot width in pixels (default 1080)'),
    },
    async (args) => {
      const res = await relayClient.execute('phone_screenshot', args);
      return formatRelayResult(res, { isImage: true });
    }
  );

  mcpServer.tool(
    'phone_ui_tree',
    'Inspect the Accessibility UI node tree of the active screen. SENSITIVE: triggers approval popup on phone (timeout = deny).',
    {
      maxDepth: z
        .number()
        .int()
        .min(1)
        .max(25)
        .optional()
        .default(12)
        .describe('Maximum hierarchy depth to traverse (default 12)'),
      includeInvisible: z
        .boolean()
        .optional()
        .default(false)
        .describe('Include nodes not currently visible to user'),
    },
    async (args) => {
      const res = await relayClient.execute('phone_ui_tree', args);
      return formatRelayResult(res);
    }
  );

  mcpServer.tool(
    'phone_tap',
    'Tap or long-press screen coordinates (x, y) via AccessibilityService. SENSITIVE: triggers approval popup on phone (timeout = deny).',
    {
      x: z.number().min(0).max(10000).describe('X coordinate in pixels'),
      y: z.number().min(0).max(10000).describe('Y coordinate in pixels'),
      durationMs: z
        .number()
        .int()
        .min(20)
        .max(3000)
        .optional()
        .default(80)
        .describe('Tap hold duration in milliseconds (default 80; >=500 for long press)'),
    },
    async (args) => {
      const res = await relayClient.execute('phone_tap', args);
      return formatRelayResult(res);
    }
  );

  mcpServer.tool(
    'phone_swipe',
    'Swipe from (x1, y1) to (x2, y2) via AccessibilityService. SENSITIVE: triggers approval popup on phone (timeout = deny).',
    {
      x1: z.number().min(0).max(10000).describe('Start X coordinate in pixels'),
      y1: z.number().min(0).max(10000).describe('Start Y coordinate in pixels'),
      x2: z.number().min(0).max(10000).describe('End X coordinate in pixels'),
      y2: z.number().min(0).max(10000).describe('End Y coordinate in pixels'),
      durationMs: z
        .number()
        .int()
        .min(50)
        .max(5000)
        .optional()
        .default(300)
        .describe('Swipe duration in milliseconds (default 300)'),
    },
    async (args) => {
      const res = await relayClient.execute('phone_swipe', args);
      return formatRelayResult(res);
    }
  );

  mcpServer.tool(
    'phone_type',
    'Type text into the currently focused editable field via AccessibilityService. SENSITIVE: triggers approval popup on phone (timeout = deny).',
    {
      text: z.string().min(1).max(4000).describe('Text to enter'),
      clearFirst: z
        .boolean()
        .optional()
        .default(false)
        .describe('Replace existing field text instead of appending'),
    },
    async (args) => {
      const res = await relayClient.execute('phone_type', args);
      return formatRelayResult(res);
    }
  );

  mcpServer.tool(
    'phone_open_app',
    'Launch an installed Android app by packageName or appName. SENSITIVE: triggers approval popup on phone (timeout = deny).',
    {
      packageName: z
        .string()
        .max(200)
        .optional()
        .describe('Exact Android package name (e.g. com.android.settings)'),
      appName: z
        .string()
        .max(120)
        .optional()
        .describe('App display name to search if packageName is omitted'),
    },
    async (args) => {
      if (!args.packageName && !args.appName) {
        return {
          isError: true,
          content: [
            {
              type: 'text',
              text: JSON.stringify({
                status: 'error',
                error: 'Either packageName or appName must be provided',
              }),
            },
          ],
        };
      }
      const res = await relayClient.execute('phone_open_app', args);
      return formatRelayResult(res);
    }
  );
}
