export class RelayClient {
  constructor({ baseUrl, internalToken, defaultTimeoutMs = 45000 }) {
    this.baseUrl = baseUrl.replace(/\/+$/, '');
    this.internalToken = internalToken;
    this.defaultTimeoutMs = defaultTimeoutMs;
  }

  async execute(action, params = {}, timeoutMs = this.defaultTimeoutMs) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs + 5000);
    try {
      const res = await fetch(`${this.baseUrl}/api/command`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${this.internalToken}`,
        },
        body: JSON.stringify({ action, params, timeoutMs }),
        signal: controller.signal,
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok && !data.status) {
        return {
          status: 'error',
          approval: 'not_reached',
          error: data.error || `Relay HTTP error ${res.status}`,
        };
      }
      return data;
    } catch (err) {
      return {
        status: 'error',
        approval: 'not_reached',
        error:
          err.name === 'AbortError'
            ? 'Timed out waiting for relay response'
            : `Relay request failed: ${err.message}`,
      };
    } finally {
      clearTimeout(timer);
    }
  }

  async health() {
    const res = await fetch(`${this.baseUrl}/api/health`, {
      headers: { Authorization: `Bearer ${this.internalToken}` },
    });
    if (!res.ok) {
      throw new Error(`Relay health check failed: HTTP ${res.status}`);
    }
    return res.json();
  }
}
