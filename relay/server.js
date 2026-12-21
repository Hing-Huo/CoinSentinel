#!/usr/bin/env node
/**
 * CoinSentinel 最小参考中继（Node 18+，无第三方依赖）。
 *
 * 只做三件事：
 *   1. 只读行情转发（白名单），改善手机到交易所的网络可达性；
 *   2. /emotion 返回恐慌贪婪指数（仅数值，30 分钟缓存）；
 *   3. 行情 WebSocket 透传（/ws/fstream、/ws/dstream）。
 *
 * 不包含：交易、诊断、模型、历史库、深度、任何私有数据。
 */
"use strict";

const http = require("http");
const tls = require("tls");
const { URL } = require("url");

const PORT = Math.max(1, +(process.env.PORT || 9000));
const HOST = process.env.HOST || "127.0.0.1";
const TOKEN = String(process.env.CS_TOKEN || "").trim().replace(/^\/+|\/+$/g, "");
const RATE_PER_MIN = Math.max(1, +(process.env.RATE_PER_MIN || 120));
const TIMEOUT_MS = Math.max(1000, +(process.env.UPSTREAM_TIMEOUT_MS || 8000));

const CAPABILITIES = {
  ok: true,
  api: 1,
  name: "coinsentinel-reference-relay",
  features: ["relay", "emotion"],
};

const FEAR_URL = "https://api.alternative.me/fng/?limit=1";
const fearCache = { at: 0, body: null };

// ---------- 简单按 IP 限流 ----------
const buckets = new Map();
function rateOk(ip) {
  const now = Date.now();
  let b = buckets.get(ip);
  if (!b || now - b.start >= 60000) {
    b = { start: now, count: 0 };
    buckets.set(ip, b);
  }
  b.count += 1;
  if (buckets.size > 5000) {
    for (const [k, v] of buckets) {
      if (now - v.start >= 60000) buckets.delete(k);
    }
  }
  return b.count <= RATE_PER_MIN;
}
setInterval(() => {
  const now = Date.now();
  for (const [k, v] of buckets) if (now - v.start >= 60000) buckets.delete(k);
}, 30000).unref();

function clientIp(req) {
  const real = String(req.headers["x-real-ip"] || "").trim();
  if (real) return real;
  return (req.socket && req.socket.remoteAddress) || "unknown";
}

function send(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Cache-Control": "no-store",
    "Content-Length": Buffer.byteLength(body),
  });
  res.end(body);
}

function stripToken(pathname) {
  if (!TOKEN) return pathname;
  const prefix = "/" + TOKEN;
  if (pathname === prefix) return "/";
  if (pathname.startsWith(prefix + "/")) return pathname.slice(prefix.length);
  return null;
}

// ---------- 上游白名单 ----------
const UPSTREAM = {
  fapi: "https://fapi.binance.com",
  spot: "https://data-api.binance.vision",
  gate: "https://api.gateio.ws",
};

function upstreamFor(pathname) {
  if (pathname === "/fapi/v1/depth" || pathname.startsWith("/fapi/v1/depth/")) return null;
  if (/^\/fapi\/v1\/(ping|ticker\/24hr|premiumIndex|openInterest|klines|exchangeInfo|time)$/.test(pathname)) {
    return { base: UPSTREAM.fapi, path: pathname };
  }
  if (/^\/futures\/data\/[a-zA-Z0-9_/-]+$/.test(pathname)) {
    return { base: UPSTREAM.fapi, path: pathname };
  }
  if (/^\/api\/v3\/(ping|ticker\/24hr|klines|depth|exchangeInfo|time)$/.test(pathname)) {
    return { base: UPSTREAM.spot, path: pathname };
  }
  if (/^\/gate\/api\/v4\/[a-zA-Z0-9_./-]+$/.test(pathname)) {
    return { base: UPSTREAM.gate, path: pathname.slice("/gate".length) };
  }
  return null;
}

async function fetchJson(url) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), TIMEOUT_MS);
  try {
    const r = await fetch(url, {
      signal: ctrl.signal,
      headers: { "User-Agent": "CoinSentinel-Reference-Relay/1.0" },
    });
    const text = await r.text();
    return { status: r.status, text, type: r.headers.get("content-type") || "application/json" };
  } finally {
    clearTimeout(timer);
  }
}

async function proxyJson(res, url) {
  try {
    const r = await fetchJson(url);
    res.writeHead(r.status, {
      "Content-Type": r.type,
      "Cache-Control": "no-store",
      "Content-Length": Buffer.byteLength(r.text),
    });
    res.end(r.text);
  } catch (e) {
    send(res, 502, { ok: false, error: "upstream failed" });
  }
}

async function serveEmotion(res) {
  if (fearCache.body && Date.now() - fearCache.at < 30 * 60_000) {
    return send(res, 200, fearCache.body);
  }
  try {
    const r = await fetchJson(FEAR_URL);
    if (r.status !== 200) throw new Error("upstream " + r.status);
    const j = JSON.parse(r.text);
    const row = j && Array.isArray(j.data) ? j.data[0] : null;
    const value = row ? Number(row.value) : NaN;
    const at = row ? Number(row.timestamp) * 1000 : 0;
    const fear = Number.isFinite(value) && value >= 0 && value <= 100 ? { value, at } : null;
    const body = { ok: true, ts: Date.now(), fear };
    if (fear) {
      fearCache.body = body;
      fearCache.at = Date.now();
    }
    return send(res, 200, body);
  } catch (e) {
    if (fearCache.body) return send(res, 200, fearCache.body);
    return send(res, 200, { ok: true, ts: Date.now(), fear: null });
  }
}

async function serveBatch(res, u) {
  const raw = u.searchParams.get("symbols") || "";
  let symbols;
  try {
    symbols = JSON.parse(raw);
  } catch (e) {
    return send(res, 400, { ok: false, error: "bad symbols" });
  }
  if (!Array.isArray(symbols) || symbols.length === 0 || symbols.length > 20) {
    return send(res, 400, { ok: false, error: "symbols must be 1-20 items" });
  }
  if (!symbols.every((s) => /^[A-Z0-9]{3,20}$/.test(String(s)))) {
    return send(res, 400, { ok: false, error: "bad symbol" });
  }
  const q = encodeURIComponent(JSON.stringify(symbols));
  return proxyJson(res, `${UPSTREAM.fapi}/fapi/v1/ticker/24hr?symbols=${q}`);
}

async function handle(req, res, u) {
  if (req.method !== "GET" && req.method !== "HEAD") {
    return send(res, 405, { ok: false, error: "method not allowed" });
  }
  if (!rateOk(clientIp(req))) {
    res.setHeader("Retry-After", "5");
    return send(res, 429, { ok: false, error: "rate limited" });
  }
  const realPath = stripToken(u.pathname);
  if (realPath === null) return send(res, 404, { ok: false, error: "not found" });

  if (realPath === "/__capabilities") return send(res, 200, CAPABILITIES);
  if (realPath === "/emotion") return serveEmotion(res);
  if (realPath === "/fapi/batch") return serveBatch(res, u);

  const up = upstreamFor(realPath);
  if (!up) return send(res, 404, { ok: false, error: "not found" });
  return proxyJson(res, up.base + up.path + (u.search || ""));
}

// ---------- WebSocket 透传 ----------
function handleUpgrade(req, socket, head) {
  let u;
  try {
    u = new URL(req.url, "http://127.0.0.1");
  } catch (e) {
    socket.destroy();
    return;
  }
  const realPath = stripToken(u.pathname);
  if (realPath !== "/ws/fstream" && realPath !== "/ws/dstream") {
    socket.destroy();
    return;
  }
  if (!rateOk(clientIp(req))) {
    socket.destroy();
    return;
  }
  const isFutures = realPath === "/ws/fstream";
  const host = isFutures ? "fstream.binance.com" : "data-stream.binance.vision";
  const upstreamPath = isFutures
    ? `/market/stream${u.search || ""}`
    : `/stream${u.search || ""}`;

  const upstream = tls.connect({ host, port: 443, servername: host }, () => {
    const headers = [
      `GET ${upstreamPath} HTTP/1.1`,
      `Host: ${host}`,
      "Upgrade: websocket",
      "Connection: Upgrade",
      `Sec-WebSocket-Key: ${req.headers["sec-websocket-key"] || ""}`,
      "Sec-WebSocket-Version: 13",
    ];
    if (req.headers["sec-websocket-protocol"]) {
      headers.push(`Sec-WebSocket-Protocol: ${req.headers["sec-websocket-protocol"]}`);
    }
    upstream.write(headers.join("\r\n") + "\r\n\r\n");
    if (head && head.length) upstream.write(head);
    socket.pipe(upstream);
    upstream.pipe(socket);
  });

  upstream.setTimeout(65000, () => upstream.destroy());
  upstream.on("error", () => socket.destroy());
  socket.on("error", () => upstream.destroy());
  socket.on("close", () => upstream.destroy());
  upstream.on("close", () => socket.destroy());
}

const server = http.createServer((req, res) => {
  let u;
  try {
    u = new URL(req.url, "http://127.0.0.1");
  } catch (e) {
    return send(res, 400, { ok: false, error: "bad url" });
  }
  handle(req, res, u).catch(() => {
    if (!res.headersSent) send(res, 500, { ok: false, error: "internal error" });
    else res.end();
  });
});
server.on("upgrade", handleUpgrade);
server.on("clientError", (err, socket) => socket.destroy());
server.listen(PORT, HOST, () => {
  console.log(`[relay] listening on http://${HOST}:${PORT} token=${TOKEN ? "on" : "off"} features=${CAPABILITIES.features.join(",")}`);
});
