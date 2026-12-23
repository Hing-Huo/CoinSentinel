#!/usr/bin/env node
/**
 * CoinSentinel 参考中继（Node.js 22+，无第三方依赖）。
 *
 * 能力：
 *   1. 只读行情转发（白名单），改善手机到交易所的网络可达性；
 *   2. /emotion 返回恐慌贪婪指数（仅数值，30 分钟缓存）；
 *   3. /scan 按币安公开持仓历史与 K 线计算持仓×价格背离榜单（内存缓存）；
 *   4. 行情 WebSocket 透传（/ws/fstream、/ws/dstream）。
 *
 * 不包含：交易、诊断、模型、历史库、深度、账号或任何私有数据。
 */
"use strict";

const http = require("http");
const tls = require("tls");
const crypto = require("crypto");
const net = require("net");
const { URL } = require("url");

const MAX_UPSTREAM_BYTES = 1024 * 1024;
const MAX_INFLIGHT_UPSTREAM = 32;
const MAX_RATE_BUCKETS = 10000;
const DEFAULT_SCAN_MAX_SYMBOLS = 150;
const SCAN_CONCURRENCY = 8;
const SCAN_TTL_MS = 120000;
// 币安只提供固定周期的持仓历史桶；10m 用 3 根 5m 的首尾跨度实现，保证持仓与价格同桶对齐。
const SCAN_WINDOWS = {
  "5m": { oiP: "5m", n: 2, minOi: 0.10, div: 0.5, ext: 1.5 },
  "10m": { oiP: "5m", n: 3, minOi: 0.15, div: 0.6, ext: 2.0 },
  "30m": { oiP: "30m", n: 2, minOi: 0.50, div: 1.2, ext: 4.0 },
  "1h": { oiP: "1h", n: 2, minOi: 1.50, div: 2.0, ext: 10.0 },
  "2h": { oiP: "2h", n: 2, minOi: 3.00, div: 3.0, ext: 15.0 },
};
const SCAN_BUCKET_KEYS = ["planter", "pullback", "resonance", "breakout", "panic", "extreme"];
const PLACEHOLDER_TOKENS = new Set([
  "change-me",
  "changeme",
  "replace-with-a-long-random-cs-token",
]);

const CAPABILITIES = {
  ok: true,
  api: 1,
  name: "coinsentinel-reference-relay",
  features: ["relay", "emotion", "radar"],
};

const FEAR_URL = "https://api.alternative.me/fng/?limit=1";

// ---------- 工具 ----------
function normalizeIp(raw) {
  let ip = String(raw == null ? "" : raw).trim();
  if (!ip) return "";
  if (ip.toLowerCase().startsWith("::ffff:")) ip = ip.slice(7);
  if (net.isIPv6(ip)) {
    try {
      ip = new URL("http://[" + ip + "]/").hostname.slice(1, -1).toLowerCase();
    } catch (e) {
      /* 保留原串，后面 isValidIpString 仍会校验 */
    }
  }
  return ip;
}

function isValidIpString(ip) {
  return typeof ip === "string" && ip.length > 0 && ip.length <= 64 && net.isIP(ip) !== 0;
}

function isPrivateOrLoopback(ip) {
  if (!isValidIpString(ip)) return false;
  if (net.isIPv4(ip)) {
    const p = ip.split(".").map((x) => Number(x));
    return (
      p[0] === 0 ||
      p[0] === 10 ||
      p[0] === 127 ||
      (p[0] === 100 && p[1] >= 64 && p[1] <= 127) ||
      (p[0] === 169 && p[1] === 254) ||
      (p[0] === 172 && p[1] >= 16 && p[1] <= 31) ||
      (p[0] === 192 && p[1] === 168)
    );
  }
  const low = ip.toLowerCase();
  return (
    low === "::1" ||
    low === "::" ||
    low.startsWith("fc") ||
    low.startsWith("fd") ||
    /^fe[89ab]/.test(low)
  );
}

function isTrustedProxyPeer(peer, trustedProxyIps) {
  if (!isValidIpString(peer)) return false;
  if (trustedProxyIps && trustedProxyIps.length > 0) return trustedProxyIps.includes(peer);
  return isPrivateOrLoopback(peer);
}

// IPv6 用户通常控制整个 /64，按 /128 建限流桶等于允许轮换地址绕过限流。
function rateLimitKey(ip) {
  const s = normalizeIp(ip).toLowerCase();
  if (!s) return "unknown";
  if (net.isIPv4(s)) return s;
  if (!net.isIPv6(s)) return s;
  const parts = s.split("::");
  const head = parts[0] ? parts[0].split(":") : [];
  const tail = parts.length > 1 && parts[1] ? parts[1].split(":") : [];
  const groups =
    parts.length > 1
      ? head.concat(Array(Math.max(0, 8 - head.length - tail.length)).fill("0"), tail)
      : head;
  return (
    groups
      .slice(0, 4)
      .map((g) => g.padStart(4, "0"))
      .join(":") + "::/64"
  );
}

function isPlaceholderToken(token) {
  const t = String(token).trim().toLowerCase();
  return PLACEHOLDER_TOKENS.has(t) || /^replace[-_]with[-_]/.test(t);
}

// 路径 token 只是轻量访问前缀，但不能带着示例占位值上线。
function validateTokenPolicy(csToken) {
  if (csToken && isPlaceholderToken(csToken)) {
    throw new Error("CS_TOKEN 仍是示例占位值，请使用随机长值");
  }
}

// /fapi/batch 同时兼容 App 的逗号分隔格式与文档里的 JSON 数组格式，最多 20 个合法 symbol。
function parseBatchSymbols(raw) {
  let symbols;
  if (raw.trim().startsWith("[")) {
    try {
      symbols = JSON.parse(raw);
    } catch (e) {
      return null;
    }
  } else {
    symbols = raw.split(",").map((s) => s.trim()).filter(Boolean);
  }
  if (!Array.isArray(symbols) || symbols.length === 0 || symbols.length > 20) return null;
  if (!symbols.every((s) => typeof s === "string" && /^[A-Z0-9]{3,20}$/.test(s))) return null;
  return symbols;
}

function toInt(value, def, min) {
  const n = Number(value);
  if (!Number.isFinite(n)) return def;
  return Math.max(min, Math.floor(n));
}

function toNum(value, def) {
  const n = Number(value);
  return Number.isFinite(n) ? n : def;
}

function round2(n) {
  return Math.round(n * 100) / 100;
}

// 固定并发上限的并发映射：避免一轮扫描同时向币安打出上百个请求。
async function mapWithConcurrency(items, limit, worker) {
  const out = new Array(items.length);
  let cursor = 0;
  const runners = Array.from({ length: Math.min(limit, items.length) }, async () => {
    while (cursor < items.length) {
      const idx = cursor++;
      try {
        out[idx] = await worker(items[idx]);
      } catch (e) {
        out[idx] = null;
      }
    }
  });
  await Promise.all(runners);
  return out;
}

// 按持仓 / 价格变化方向分桶，与 App 的 DivergenceApi.parse 字段严格一致。
function buildScanResult(period, W, minOi, market, rows, sample, t0) {
  const buckets = {};
  for (const k of SCAN_BUCKET_KEYS) buckets[k] = [];
  for (const r of rows) {
    if (Math.abs(r.div) >= W.ext) buckets.extreme.push(r);
    if (r.oi > 0 && r.px > 0) (r.div >= W.div ? buckets.pullback : buckets.resonance).push(r);
    else if (r.oi > 0) buckets.planter.push(r);
    else if (r.px > 0) buckets.breakout.push(r);
    else buckets.panic.push(r);
  }
  for (const k of SCAN_BUCKET_KEYS) {
    buckets[k].sort((a, b) => Math.abs(b.div) - Math.abs(a.div));
  }
  return {
    ok: true,
    ts: Date.now(),
    period,
    market: market === "all" ? "all" : "crypto",
    window: W.oiP + "×" + W.n,
    minOi,
    minDiv: W.div,
    minExt: W.ext,
    sample,
    valid: rows.length,
    ms: Date.now() - t0,
    buckets,
  };
}

function loadConfig(options) {
  const opt = options || {};
  const env = process.env;
  const fromOptOrEnv = (key, envKey, def) => {
    if (opt[key] !== undefined) return opt[key];
    if (env[envKey] !== undefined && env[envKey] !== "") return env[envKey];
    return def;
  };

  const csToken = String(fromOptOrEnv("csToken", "CS_TOKEN", ""))
    .trim()
    .replace(/^\/+|\/+$/g, "");

  const trustedRaw = fromOptOrEnv("trustedProxyIps", "TRUSTED_PROXY_IPS", "");
  const trustedList = Array.isArray(trustedRaw) ? trustedRaw : String(trustedRaw || "").split(",");
  const trustedProxyIps = trustedList.map((s) => normalizeIp(s)).filter(isValidIpString);

  // WebSocket 升级请求的 Origin 白名单。原生 App 不发送 Origin；浏览器会自动带 Origin，
  // 默认全部拒绝，避免任意网页借用户浏览器占用中继连接额度（跨站 WebSocket 劫持）。
  const wsOriginRaw = fromOptOrEnv("allowedWsOrigins", "ALLOWED_WS_ORIGINS", "");
  const wsOriginList = Array.isArray(wsOriginRaw) ? wsOriginRaw : String(wsOriginRaw || "").split(",");
  const allowedWsOrigins = wsOriginList
    .map((s) => String(s).trim().toLowerCase())
    .filter(Boolean);

  const trustProxy =
    opt.trustProxy !== undefined ? Boolean(opt.trustProxy) : env.TRUST_PROXY === "1";

  validateTokenPolicy(csToken);

  return {
    port: toInt(fromOptOrEnv("port", "PORT", 9000), 9000, 1),
    host: String(fromOptOrEnv("host", "HOST", "127.0.0.1")),
    csToken,
    ratePerMin: toInt(fromOptOrEnv("ratePerMin", "RATE_PER_MIN", 120), 120, 1),
    upstreamTimeoutMs: toInt(
      fromOptOrEnv("upstreamTimeoutMs", "UPSTREAM_TIMEOUT_MS", 8000),
      8000,
      1000
    ),
    trustedProxyIps,
    allowedWsOrigins,
    trustProxy,
    logger: opt.logger || console,
    requestTimeoutMs: toInt(
      fromOptOrEnv("requestTimeoutMs", "REQUEST_TIMEOUT_MS", 30000),
      30000,
      1000
    ),
    headersTimeoutMs: toInt(
      fromOptOrEnv("headersTimeoutMs", "HEADERS_TIMEOUT_MS", 15000),
      15000,
      1000
    ),
    keepAliveTimeoutMs: toInt(
      fromOptOrEnv("keepAliveTimeoutMs", "KEEP_ALIVE_TIMEOUT_MS", 5000),
      5000,
      1000
    ),
    maxConnections: toInt(fromOptOrEnv("maxConnections", "MAX_CONNECTIONS", 1000), 1000, 1),
    maxWsConnections: toInt(
      fromOptOrEnv("maxWsConnections", "MAX_WS_CONNECTIONS", 200),
      200,
      1
    ),
    maxWsPerIp: toInt(fromOptOrEnv("maxWsPerIp", "MAX_WS_PER_IP", 8), 8, 1),
    maxUpstreamBytes: toInt(
      fromOptOrEnv("maxUpstreamBytes", "MAX_UPSTREAM_BYTES", MAX_UPSTREAM_BYTES),
      MAX_UPSTREAM_BYTES,
      1024
    ),
    maxInflightUpstream: toInt(
      fromOptOrEnv("maxInflightUpstream", "MAX_INFLIGHT_UPSTREAM", MAX_INFLIGHT_UPSTREAM),
      MAX_INFLIGHT_UPSTREAM,
      1
    ),
    // 背离扫描是公开只读中继里最重的操作：限制每轮实际扫描的合约数，
    // 避免多终端重复触发把币安 openInterestHist 的 IP 配额打满。
    scanMaxSymbols: Math.min(
      400,
      toInt(fromOptOrEnv("scanMaxSymbols", "CS_SCAN_MAX_SYMBOLS", DEFAULT_SCAN_MAX_SYMBOLS), DEFAULT_SCAN_MAX_SYMBOLS, 1)
    ),
  };
}

function createRateLimiter(limit, windowMs) {
  const span = windowMs || 60000;
  const buckets = new Map();
  function check(ip) {
    const key = rateLimitKey(ip);
    const now = Date.now();
    let b = buckets.get(key);
    if (b) buckets.delete(key);
    if (b && now - b.start >= span) b = null;
    if (!b) {
      b = { start: now, count: 0 };
    }
    b.count += 1;
    // 命中即移到队尾（LRU），超上限只淘汰最久未用条目。
    buckets.set(key, b);
    while (buckets.size > MAX_RATE_BUCKETS) {
      const oldest = buckets.keys().next().value;
      if (oldest === undefined) break;
      buckets.delete(oldest);
    }
    return b.count <= limit;
  }
  return { check };
}

function safeEqual(a, b) {
  const ha = crypto.createHash("sha256").update(String(a), "utf8").digest();
  const hb = crypto.createHash("sha256").update(String(b), "utf8").digest();
  return crypto.timingSafeEqual(ha, hb);
}

function createRelayServer(options) {
  const cfg = loadConfig(options);
  const log = cfg.logger || console;
  const logError = (msg) => {
    try {
      if (log && typeof log.error === "function") log.error(msg);
    } catch (e) {
      /* ignore */
    }
  };

  const generalLimiter = createRateLimiter(cfg.ratePerMin, 60000);
  const fearCache = { at: 0, body: null };

  // ---------- 来源 IP ----------
  function clientIp(req) {
    if (cfg.trustProxy) {
      const raw = req.headers["x-real-ip"];
      const peer = normalizeIp((req.socket && req.socket.remoteAddress) || "");
      // 只接受单个合法 IP（不取逗号前的第一段），并且对端必须是受信代理或内网/本机。
      if (typeof raw === "string" && isTrustedProxyPeer(peer, cfg.trustedProxyIps)) {
        const cand = normalizeIp(raw);
        if (isValidIpString(cand)) return cand;
      }
    }
    const sock = normalizeIp((req.socket && req.socket.remoteAddress) || "");
    return sock || "unknown";
  }

  // ---------- 响应 ----------
  function send(res, status, obj, extraHeaders) {
    const body = JSON.stringify(obj);
    const headers = {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
      "Content-Length": Buffer.byteLength(body),
    };
    if (extraHeaders) {
      for (const k of Object.keys(extraHeaders)) headers[k] = extraHeaders[k];
    }
    res.writeHead(status, headers);
    res.end(body);
  }

  function rejectAndClose(req, res, status, message) {
    const body = JSON.stringify({ ok: false, error: message });
    let closed = false;
    const cleanup = () => {
      if (closed) return;
      closed = true;
      const s = req.socket;
      if (!s) return;
      try {
        if (typeof s.destroySoon === "function") s.destroySoon();
        else s.destroy();
      } catch (e) {
        /* ignore */
      }
    };
    try {
      res.writeHead(status, {
        "Content-Type": "application/json; charset=utf-8",
        "Cache-Control": "no-store",
        "X-Content-Type-Options": "nosniff",
        "Content-Length": Buffer.byteLength(body),
        Connection: "close",
      });
      res.end(body);
    } catch (e) {
      cleanup();
      return;
    }
    if (res.writableFinished) cleanup();
    else res.once("finish", cleanup);
    const t = setTimeout(cleanup, 1000);
    if (t.unref) t.unref();
    try {
      req.pause();
    } catch (e) {
      /* ignore */
    }
    req.on("error", () => {});
  }

  function stripToken(pathname) {
    if (!cfg.csToken) return pathname;
    const prefix = "/" + cfg.csToken;
    // 常量时间比较前缀，避免通过响应时间逐字节猜测路径 token。
    if (pathname.length < prefix.length) return null;
    if (!safeEqual(pathname.slice(0, prefix.length), prefix)) return null;
    if (pathname.length === prefix.length) return "/";
    if (pathname.charAt(prefix.length) === "/") return pathname.slice(prefix.length);
    return null;
  }

  // ---------- 上游白名单 ----------
  const UPSTREAM = {
    fapi: "https://fapi.binance.com",
    spot: "https://data-api.binance.vision",
    gate: "https://api.gateio.ws",
  };

  function upstreamFor(pathname, searchParams) {
    if (pathname === "/fapi/v1/depth" || pathname.startsWith("/fapi/v1/depth/")) return null;
    if (
      /^\/fapi\/v1\/(ping|ticker\/24hr|premiumIndex|openInterest|klines|time)$/.test(
        pathname
      )
    ) {
      if (
        pathname === "/fapi/v1/ticker/24hr" &&
        !(searchParams.get("symbol") || searchParams.get("symbols") || "").trim()
      ) {
        return null;
      }
      return { base: UPSTREAM.fapi, path: pathname };
    }
    if (/^\/futures\/data\/[a-zA-Z0-9_/-]+$/.test(pathname)) {
      return { base: UPSTREAM.fapi, path: pathname };
    }
    if (/^\/api\/v3\/(ping|ticker\/24hr|klines|time)$/.test(pathname)) {
      if (
        pathname === "/api/v3/ticker/24hr" &&
        !(searchParams.get("symbol") || searchParams.get("symbols") || "").trim()
      ) {
        return null;
      }
      return { base: UPSTREAM.spot, path: pathname };
    }
    // 参考中继只服务 App 的单合约费率查询，不做 Gate 任意接口的开放代理。
    if (/^\/gate\/api\/v4\/futures\/usdt\/contracts\/[A-Za-z0-9_-]{1,40}$/.test(pathname)) {
      return { base: UPSTREAM.gate, path: pathname.slice("/gate".length) };
    }
    return null;
  }

  let inflightUpstream = 0;

  function upstreamError(code, message) {
    const e = new Error(message);
    e.code = code;
    return e;
  }

  async function fetchJson(url, maxBytes) {
    if (inflightUpstream >= cfg.maxInflightUpstream) {
      throw upstreamError("UPSTREAM_BUSY", "upstream concurrency limit reached");
    }
    const byteLimit = Number.isFinite(maxBytes) && maxBytes > 0 ? maxBytes : cfg.maxUpstreamBytes;
    inflightUpstream += 1;
    const ctrl = new AbortController();
    const timer = setTimeout(() => ctrl.abort(), cfg.upstreamTimeoutMs);
    let reader = null;
    try {
      const r = await fetch(url, {
        signal: ctrl.signal,
        redirect: "manual",
        headers: { "User-Agent": "CoinSentinel-Reference-Relay/1.0" },
      });
      const declared = Number(r.headers.get("content-length"));
      if (Number.isFinite(declared) && declared > byteLimit) {
        try {
          if (r.body) await r.body.cancel();
        } catch (e) {
          /* ignore */
        }
        throw upstreamError("UPSTREAM_TOO_LARGE", "upstream response too large");
      }
      const chunks = [];
      let total = 0;
      if (r.body) {
        reader = r.body.getReader();
        while (true) {
          const step = await reader.read();
          if (step.done) break;
          if (!step.value) continue;
          total += step.value.byteLength;
          if (total > byteLimit) {
            try {
              await reader.cancel();
            } catch (e) {
              /* ignore */
            }
            reader = null;
            throw upstreamError("UPSTREAM_TOO_LARGE", "upstream response too large");
          }
          chunks.push(Buffer.from(step.value));
        }
        reader = null;
      }
      return {
        status: r.status,
        text: total === 0 ? "" : Buffer.concat(chunks, total).toString("utf8"),
        type: r.headers.get("content-type") || "application/json",
      };
    } catch (e) {
      if (reader) {
        try {
          await reader.cancel();
        } catch (e2) {
          /* ignore */
        }
      }
      throw e;
    } finally {
      inflightUpstream = Math.max(0, inflightUpstream - 1);
      clearTimeout(timer);
    }
  }

  async function proxyJson(res, url) {
    try {
      const r = await fetchJson(url);
      res.writeHead(r.status, {
        "Content-Type": r.type,
        "Cache-Control": "no-store",
        "X-Content-Type-Options": "nosniff",
        "Content-Security-Policy": "default-src 'none'; sandbox",
        "Content-Length": Buffer.byteLength(r.text),
      });
      res.end(r.text);
    } catch (e) {
      if (e && e.code === "UPSTREAM_BUSY") {
        res.setHeader("Retry-After", "1");
        return send(res, 503, { ok: false, error: "upstream busy" });
      }
      if (e && e.code === "UPSTREAM_TOO_LARGE") {
        return send(res, 502, { ok: false, error: "upstream response too large" });
      }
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
      if (e && e.code === "UPSTREAM_BUSY") {
        res.setHeader("Retry-After", "1");
        return send(res, 503, { ok: false, error: "upstream busy" });
      }
      return send(res, 200, { ok: true, ts: Date.now(), fear: null });
    }
  }

  async function serveBatch(res, u) {
    const raw = u.searchParams.get("symbols") || "";
    const symbols = parseBatchSymbols(raw);
    if (!symbols) return send(res, 400, { ok: false, error: "symbols must be 1-20 valid items" });
    const q = encodeURIComponent(JSON.stringify(symbols));
    return proxyJson(res, `${UPSTREAM.fapi}/fapi/v1/ticker/24hr?symbols=${q}`);
  }

  // ---------- 背离雷达（只读、内存缓存） ----------
  const scanCache = new Map();
  const scanPending = new Map();
  let exinfoCache = { at: 0, map: {} };

  async function getContractTypes() {
    if (Object.keys(exinfoCache.map).length && Date.now() - exinfoCache.at < 6 * 3600_000) {
      return exinfoCache.map;
    }
    const r = await fetchJson(
      `${UPSTREAM.fapi}/fapi/v1/exchangeInfo`,
      Math.max(cfg.maxUpstreamBytes, 2 * 1024 * 1024)
    );
    if (r.status !== 200) throw new Error("exchangeInfo " + r.status);
    const j = JSON.parse(r.text);
    const map = {};
    for (const x of (j && j.symbols) || []) map[x.symbol] = x.contractType || "";
    if (Object.keys(map).length) exinfoCache = { at: Date.now(), map };
    return exinfoCache.map;
  }

  async function runScan(period, top, minOi, market) {
    const t0 = Date.now();
    const W = SCAN_WINDOWS[period];
    const types = market === "all" ? null : await getContractTypes();
    const tkRes = await fetchJson(`${UPSTREAM.fapi}/fapi/v1/ticker/24hr`);
    if (tkRes.status !== 200) throw new Error("ticker " + tkRes.status);
    const tickers = JSON.parse(tkRes.text);
    if (!Array.isArray(tickers)) throw new Error("bad ticker");
    const list = tickers
      .filter(
        (t) =>
          String(t.symbol).endsWith("USDT") &&
          toNum(t.quoteVolume, 0) >= 1e6 &&
          toNum(t.lastPrice, 0) > 0
      )
      .filter((t) => !types || types[t.symbol] === "PERPETUAL")
      .sort((a, b) => toNum(b.quoteVolume, 0) - toNum(a.quoteVolume, 0))
      .slice(0, Math.min(top, cfg.scanMaxSymbols));

    const rows = (
      await mapWithConcurrency(list, SCAN_CONCURRENCY, async (t) => {
        const sym = t.symbol;
        const [ohRes, klRes] = await Promise.all([
          fetchJson(
            `${UPSTREAM.fapi}/futures/data/openInterestHist?symbol=${sym}&period=${W.oiP}&limit=${W.n}`
          ),
          fetchJson(
            `${UPSTREAM.fapi}/fapi/v1/klines?symbol=${sym}&interval=${W.oiP}&limit=${W.n + 2}`
          ),
        ]);
        if (ohRes.status !== 200 || klRes.status !== 200) return null;
        const oh = JSON.parse(ohRes.text);
        const kl = JSON.parse(klRes.text);
        if (!Array.isArray(oh) || oh.length < W.n || !Array.isArray(kl) || kl.length < W.n) {
          return null;
        }
        // OI 的 timestamp 是周期结束时间，恰好等于下一根 K 线的 openTime，按开盘价对齐。
        const openByTs = new Map();
        for (const k of kl) openByTs.set(toNum(k[0], 0), toNum(k[1], 0));
        const aligned = (x) => {
          const oi = toNum(x && x.sumOpenInterestValue, 0);
          const px = openByTs.get(toNum(x && x.timestamp, 0));
          return oi > 0 && px > 0 ? { oi, px } : null;
        };
        const first = aligned(oh[0]);
        const last = aligned(oh[oh.length - 1]);
        if (!first || !last) return null;
        const oiPct = (last.oi / first.oi - 1) * 100;
        if (Math.abs(oiPct) < minOi) return null;
        const pxPct = (last.px / first.px - 1) * 100;
        return {
          sym: sym.replace(/USDT$/, ""),
          oi: round2(oiPct),
          px: round2(pxPct),
          div: 0,
          vol: Math.round(toNum(t.quoteVolume, 0)),
        };
      })
    ).filter(Boolean);
    for (const r of rows) r.div = round2(r.oi - r.px);
    return buildScanResult(period, W, minOi, market, rows, list.length, t0);
  }

  async function serveScan(res, u) {
    const period = u.searchParams.get("period") || "2h";
    if (!Object.prototype.hasOwnProperty.call(SCAN_WINDOWS, period)) {
      return send(res, 400, { ok: false, error: "period must be 5m, 10m, 30m, 1h or 2h" });
    }
    const top = toInt(u.searchParams.get("top") || 400, 400, 1);
    const W = SCAN_WINDOWS[period];
    const minOi = u.searchParams.has("minOi")
      ? Math.max(0, toNum(u.searchParams.get("minOi"), W.minOi))
      : W.minOi;
    const market = u.searchParams.get("market") === "all" ? "all" : "crypto";
    const key = period + "|" + top + "|" + minOi + "|" + market;
    const hit = scanCache.get(key);
    if (hit && Date.now() - hit.at < SCAN_TTL_MS) {
      return send(res, 200, { ...hit.body, cache: "HIT" });
    }
    if (!scanPending.has(key)) {
      scanPending.set(
        key,
        runScan(period, top, minOi, market).catch((e) => {
          logError("[relay] scan failed: " + ((e && e.message) || "unknown"));
          return null;
        })
      );
    }
    try {
      const body = await scanPending.get(key);
      if (!body) {
        if (hit) return send(res, 200, { ...hit.body, cache: "STALE" });
        return send(res, 503, { ok: false, error: "scan upstream failed" });
      }
      scanCache.set(key, { at: Date.now(), body });
      if (scanCache.size > 10) scanCache.delete(scanCache.keys().next().value);
      return send(res, 200, { ...body, cache: "MISS" });
    } finally {
      scanPending.delete(key);
    }
  }

  // ---------- 路由 ----------
  async function handle(req, res, u) {
    const ip = clientIp(req);
    if (req.method !== "GET" && req.method !== "HEAD") {
      return rejectAndClose(req, res, 405, "method not allowed");
    }
    const realPath = stripToken(u.pathname);

    if (!generalLimiter.check(ip)) {
      res.setHeader("Retry-After", "5");
      return send(res, 429, { ok: false, error: "rate limited" });
    }
    if (realPath === null) return send(res, 404, { ok: false, error: "not found" });

    if (realPath === "/__capabilities") return send(res, 200, CAPABILITIES);
    if (realPath === "/emotion") return serveEmotion(res);
    if (realPath === "/fapi/batch") return serveBatch(res, u);
    if (realPath === "/scan") return serveScan(res, u);

    const up = upstreamFor(realPath, u.searchParams);
    if (!up) return send(res, 404, { ok: false, error: "not found" });
    return proxyJson(res, up.base + up.path + (u.search || ""));
  }

  // ---------- WebSocket 透传 ----------
  const wsByIp = new Map();
  let wsTotal = 0;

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
    // 浏览器会自动携带 Origin；只有显式列入 ALLOWED_WS_ORIGINS 的来源才放行。
    // 原生客户端（OkHttp）默认不发 Origin，不受影响。
    const origin = req.headers.origin;
    if (typeof origin === "string" && origin.trim() !== "") {
      const normalizedOrigin = origin.trim().toLowerCase();
      if (!cfg.allowedWsOrigins.includes(normalizedOrigin)) {
        try {
          socket.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n");
        } catch (e) {
          /* ignore */
        }
        socket.destroy();
        return;
      }
    }
    const ip = clientIp(req);
    const ipKey = rateLimitKey(ip);
    if (!generalLimiter.check(ip)) {
      socket.destroy();
      return;
    }
    const ipCount = wsByIp.get(ipKey) || 0;
    if (wsTotal >= cfg.maxWsConnections || ipCount >= cfg.maxWsPerIp) {
      try {
        socket.write("HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n");
      } catch (e) {
        /* ignore */
      }
      socket.destroy();
      return;
    }
    wsTotal += 1;
    wsByIp.set(ipKey, ipCount + 1);
    let released = false;
    const releaseWs = () => {
      if (released) return;
      released = true;
      wsTotal = Math.max(0, wsTotal - 1);
      const left = (wsByIp.get(ipKey) || 1) - 1;
      if (left <= 0) wsByIp.delete(ipKey);
      else wsByIp.set(ipKey, left);
    };
    const isFutures = realPath === "/ws/fstream";
    const host = isFutures ? "fstream.binance.com" : "data-stream.binance.vision";
    const upstreamPath = isFutures
      ? `/market/stream${u.search || ""}`
      : `/stream${u.search || ""}`;

    let upstream;
    try {
      upstream = tls.connect({ host, port: 443, servername: host }, () => {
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
    } catch (e) {
      releaseWs();
      socket.destroy();
      return;
    }

    upstream.setTimeout(65000, () => upstream.destroy());
    upstream.on("error", () => { releaseWs(); socket.destroy(); });
    socket.on("error", () => { releaseWs(); upstream.destroy(); });
    socket.on("close", () => { releaseWs(); upstream.destroy(); });
    upstream.on("close", () => { releaseWs(); socket.destroy(); });
  }

  const server = http.createServer((req, res) => {
    let u;
    try {
      u = new URL(req.url, "http://127.0.0.1");
    } catch (e) {
      return send(res, 400, { ok: false, error: "bad url" });
    }
    handle(req, res, u).catch(() => {
      logError("[relay] request handler error");
      if (!res.headersSent) send(res, 500, { ok: false, error: "internal error" });
      else {
        try {
          res.end();
        } catch (e) {
          /* ignore */
        }
      }
    });
  });
  server.on("upgrade", handleUpgrade);
  server.on("clientError", (err, socket) => {
    try {
      socket.destroy();
    } catch (e) {
      /* ignore */
    }
  });
  server.requestTimeout = cfg.requestTimeoutMs;
  server.headersTimeout = cfg.headersTimeoutMs;
  server.keepAliveTimeout = cfg.keepAliveTimeoutMs;
  server.maxConnections = cfg.maxConnections;
  return server;
}

module.exports = { createRelayServer };

if (require.main === module) {
  const port = Math.max(1, +(process.env.PORT || 9000));
  const host = process.env.HOST || "127.0.0.1";
  const server = createRelayServer();
  server.on("error", (e) => {
    console.error("[relay] server error: " + ((e && (e.code || e.name)) || "unknown"));
    process.exitCode = 1;
  });
  server.listen(port, host, () => {
    const tokenOn = String(process.env.CS_TOKEN || "").trim().length > 0;
    console.log(
      `[relay] listening on http://${host}:${port} token=${tokenOn ? "on" : "off"} features=${CAPABILITIES.features.join(",")}`
    );
  });
  const shutdown = (code) => {
    server.close(() => process.exit(code));
    const t = setTimeout(() => process.exit(code || 1), 5000);
    if (t.unref) t.unref();
  };
  process.on("SIGTERM", () => shutdown(0));
  process.on("SIGINT", () => shutdown(0));
  process.on("uncaughtException", (e) => {
    console.error("[relay] uncaught exception: " + ((e && (e.code || e.name)) || "unknown"));
    shutdown(1);
  });
  process.on("unhandledRejection", () => {
    console.error("[relay] unhandled rejection");
    shutdown(1);
  });
}
