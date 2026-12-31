// Cloudflare Worker template: blind WebSocket-over-HTTPS TCP relay for Antigravity (v41).
// End-to-end TLS to Google (*.googleapis.com) stays encrypted — the Worker cannot read tokens or prompts.
// Deploy: `npx wrangler deploy` inside relay/
// Optional secret: `npx wrangler secret put RELAY_TOKEN`

import { connect } from "cloudflare:sockets";

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/health") {
      return new Response(JSON.stringify({ ok: true, service: "ag-relay" }), {
        headers: { "content-type": "application/json" },
      });
    }
    if (url.pathname !== "/tunnel") {
      return new Response("Not found", { status: 404 });
    }
    if (env.RELAY_TOKEN && request.headers.get("X-Relay-Token") !== env.RELAY_TOKEN) {
      return new Response("Unauthorized", { status: 401 });
    }
    if (request.headers.get("Upgrade") !== "websocket") {
      return new Response("Expected WebSocket", { status: 426 });
    }

    const target = url.searchParams.get("target") || "";
    const sep = target.lastIndexOf(":");
    if (sep <= 0) return new Response("Invalid target", { status: 400 });
    const hostname = target.slice(0, sep).replace(/^\[|\]$/g, "");
    const port = Number(target.slice(sep + 1));
    if (!hostname || !Number.isInteger(port) || port <= 0 || port > 65535) {
      return new Response("Invalid host/port", { status: 400 });
    }
    if (hostname === "localhost" || hostname.startsWith("127.") || hostname.startsWith("10.") || hostname.startsWith("192.168.")) {
      return new Response("Forbidden target", { status: 403 });
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    server.accept();

    let socket;
    try {
      socket = connect({ hostname, port });
    } catch (err) {
      server.close(1011, String(err));
      return new Response(null, { status: 101, webSocket: client });
    }

    const writer = socket.writable.getWriter();
    server.addEventListener("message", async (evt) => {
      try {
        const chunk = typeof evt.data === "string" ? new TextEncoder().encode(evt.data) : new Uint8Array(evt.data);
        await writer.write(chunk);
      } catch {
        try { server.close(); } catch {}
      }
    });
    server.addEventListener("close", () => {
      try { writer.close(); } catch {}
      try { socket.close(); } catch {}
    });

    (async () => {
      const reader = socket.readable.getReader();
      try {
        while (true) {
          const { value, done } = await reader.read();
          if (done) break;
          server.send(value);
        }
      } catch {
      } finally {
        try { server.close(); } catch {}
        try { socket.close(); } catch {}
      }
    })();

    return new Response(null, { status: 101, webSocket: client });
  },
};
