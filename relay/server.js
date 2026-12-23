#!/usr/bin/env node
/**
 * CoinSentinel 最小参考中继（Node.js 22+，无第三方依赖）。
 *
 * 能力：
 *   1. 只读行情转发（白名单），改善手机到交易所的网络可达性；
 *   2. /emotion 返回恐慌贪婪指数（仅数值，30 分钟缓存）；
 *   3. 行情 WebSocket 透传（/ws/fstream、/ws/dstream）；
 *   4. /announcements 服务器公告（公开只读）与 /admin/announcements 管理接口。
 *
 * 不包含：交易、诊断、模型、历史库、深度、任何私有数据。
 */
"use strict";

const http = require("http");
const tls = require("tls");
const fs = require("fs");
const path = require("path");
const crypto = require("crypto");
const net = require("net");
const { URL } = require("url");

const MAX_BODY_BYTES = 16 * 1024;
const MAX_ANNOUNCEMENTS = 100;
const PUBLIC_ANNOUNCEMENT_LIMIT = 20;
const ID_RE = /^[A-Za-z0-9_-]{1,64}$/;
const SEVERITIES = new Set(["info", "warning", "critical"]);
// 拒绝控制字符（\u0000-\u001F 与 DEL），但允许 \n（\u000A）。
const CONTROL_RE = /[\u0000-\u0009\u000B-\u001F\u007F]/;
const AUDIT_ROTATE_BYTES = 1024 * 1024;
// 上游响应体上限：正常单币/20 币批量/K 线响应均远小于 1 MiB。
// 不设上限时，几个 /api/v3/exchangeInfo 就能把 Node 进程内存打爆。
const MAX_UPSTREAM_BYTES = 1024 * 1024;
const MAX_INFLIGHT_UPSTREAM = 32;
const MAX_RATE_BUCKETS = 10000;
const PLACEHOLDER_TOKENS = new Set([
  "change-me",
  "changeme",
  "replace-with-a-long-random-cs-token",
  "replace-with-a-long-random-admin-token",
]);

const CAPABILITIES = {
  ok: true,
  api: 1,
  name: "coinsentinel-reference-relay",
  features: ["relay", "emotion", "announcements"],
};

const FEAR_URL = "https://api.alternative.me/fng/?limit=1";

// ---------- 工具 ----------
function normalizeIp(raw) {
  let ip = String(raw == null ? "" : raw).trim();
  if (!ip) return "";
  if (ip.toLowerCase().startsWith("::ffff:")) ip = ip.slice(7);
  // IPv6 文本形式很多（大小写、零压缩）。统一成 WHATWG URL 的规范形式后再比较，
  // 否则同一地址可以靠大小写/缩写绕过 IP 白名单和限流键。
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
  // 没显式列出时只信任本机/内网对端（同机 Caddy、Docker 网桥等）。
  // 公网对端即使 TRUST_PROXY=1 也不能伪造 X-Real-IP；公网反代请加入 TRUSTED_PROXY_IPS。
  return isPrivateOrLoopback(peer);
}

// IPv6 用户通常控制整个 /64。按 /128 建限流桶等于允许轮换地址绕过所有限制。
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

// 管理令牌是新增功能里唯一的高权限凭证，宁可启动失败也不能带着占位符/弱口令上线。
function validateTokenPolicy(csToken, adminToken) {
  if (csToken && isPlaceholderToken(csToken)) {
    throw new Error("CS_TOKEN 仍是示例占位值，请使用随机长值");
  }
  if (!adminToken) return;
  if (Buffer.byteLength(adminToken, "utf8") < 32) {
    throw new Error("ADMIN_TOKEN 至少需要 32 字节随机值");
  }
  if (isPlaceholderToken(adminToken)) {
    throw new Error("ADMIN_TOKEN 仍是示例占位值，请使用随机长值");
  }
  if (csToken && adminToken === csToken) {
    throw new Error("ADMIN_TOKEN 必须与 CS_TOKEN 不同");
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
  const adminToken = String(fromOptOrEnv("adminToken", "ADMIN_TOKEN", "")).trim();

  const allowRaw = fromOptOrEnv("adminAllowIps", "ADMIN_ALLOW_IPS", "");
  const allowList = Array.isArray(allowRaw) ? allowRaw : String(allowRaw || "").split(",");
  const adminAllowIps = allowList.map((s) => normalizeIp(s)).filter(Boolean);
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

  const defaultFile = path.join(__dirname, "data", "announcements.json");
  const announcementsFile = String(
    fromOptOrEnv("announcementsFile", "ANNOUNCEMENTS_FILE", defaultFile)
  ).trim() || defaultFile;

  const auditLog = String(fromOptOrEnv("auditLog", "AUDIT_LOG", "")).trim();
  validateTokenPolicy(csToken, adminToken);

  return {
    port: toInt(fromOptOrEnv("port", "PORT", 9000), 9000, 1),
    host: String(fromOptOrEnv("host", "HOST", "127.0.0.1")),
    csToken,
    ratePerMin: toInt(fromOptOrEnv("ratePerMin", "RATE_PER_MIN", 120), 120, 1),
    announcementsRatePerMin: toInt(
      fromOptOrEnv("announcementsRatePerMin", "ANNOUNCEMENTS_RATE_PER_MIN", 120),
      120,
      1
    ),
    adminRatePerMin: toInt(
      fromOptOrEnv("adminRatePerMin", "ADMIN_RATE_PER_MIN", 30),
      30,
      1
    ),
    upstreamTimeoutMs: toInt(
      fromOptOrEnv("upstreamTimeoutMs", "UPSTREAM_TIMEOUT_MS", 8000),
      8000,
      1000
    ),
    adminToken,
    adminAllowIps,
    trustedProxyIps,
    allowedWsOrigins,
    trustProxy,
    announcementsFile,
    auditLog,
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
    maxConnections: toInt(
      fromOptOrEnv("maxConnections", "MAX_CONNECTIONS", 1000),
      1000,
      1
    ),
    maxWsConnections: toInt(
      fromOptOrEnv("maxWsConnections", "MAX_WS_CONNECTIONS", 200),
      200,
      1
    ),
    maxWsPerIp: toInt(
      fromOptOrEnv("maxWsPerIp", "MAX_WS_PER_IP", 8),
      8,
      1
    ),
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
    // 命中即移到队尾（LRU），超上限只淘汰最久未用条目。不能直接拒绝新键：
    // 攻击者用轮换来源把表打满后，会让所有新用户一起 429，反被用来做全站拒绝服务。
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

function publicView(a) {
  return {
    id: a.id,
    title: a.title,
    body: a.body,
    severity: a.severity,
    publishedAt: a.publishedAt,
    expiresAt: a.expiresAt,
    updatedAt: a.updatedAt,
  };
}

function isValidStored(a) {
  return (
    a &&
    typeof a === "object" &&
    !Array.isArray(a) &&
    typeof a.id === "string" &&
    ID_RE.test(a.id) &&
    typeof a.title === "string" &&
    a.title.length >= 1 &&
    a.title.length <= 120 &&
    !CONTROL_RE.test(a.title) &&
    typeof a.body === "string" &&
    a.body.length >= 1 &&
    a.body.length <= 4000 &&
    !CONTROL_RE.test(a.body) &&
    typeof a.severity === "string" &&
    SEVERITIES.has(a.severity) &&
    typeof a.publishedAt === "number" &&
    Number.isFinite(a.publishedAt) &&
    typeof a.expiresAt === "number" &&
    Number.isFinite(a.expiresAt) &&
    typeof a.updatedAt === "number" &&
    Number.isFinite(a.updatedAt)
  );
}

function normalizeStored(a) {
  return {
    id: a.id,
    title: a.title,
    body: a.body,
    severity: a.severity,
    publishedAt: a.publishedAt,
    expiresAt: a.expiresAt,
    updatedAt: a.updatedAt,
  };
}

function validateAnnouncement(input, now) {
  if (!input || typeof input !== "object" || Array.isArray(input)) {
    return { error: "body must be a JSON object" };
  }
  const allowed = new Set(["id", "title", "body", "severity", "expiresAt"]);
  for (const k of Object.keys(input)) {
    if (!allowed.has(k)) return { error: "unknown field" };
  }

  let id;
  if (Object.prototype.hasOwnProperty.call(input, "id") && input.id !== undefined) {
    if (typeof input.id !== "string" || !ID_RE.test(input.id)) {
      return { error: "invalid id" };
    }
    id = input.id;
  }

  if (typeof input.title !== "string") return { error: "invalid title" };
  const title = input.title.trim();
  if (title.length < 1 || title.length > 120 || CONTROL_RE.test(title)) {
    return { error: "invalid title" };
  }

  if (typeof input.body !== "string") return { error: "invalid body" };
  const text = input.body.trim();
  if (text.length < 1 || text.length > 4000 || CONTROL_RE.test(text)) {
    return { error: "invalid body" };
  }

  let severity = "info";
  if (input.severity !== undefined) {
    if (typeof input.severity !== "string" || !SEVERITIES.has(input.severity)) {
      return { error: "invalid severity" };
    }
    severity = input.severity;
  }

  let expiresAt = 0;
  if (input.expiresAt !== undefined) {
    if (typeof input.expiresAt !== "number" || !Number.isFinite(input.expiresAt)) {
      return { error: "invalid expiresAt" };
    }
    if (!Number.isInteger(input.expiresAt) || input.expiresAt < 0) {
      return { error: "invalid expiresAt" };
    }
    if (input.expiresAt !== 0 && input.expiresAt <= now) {
      return { error: "expiresAt must be in the future" };
    }
    expiresAt = input.expiresAt;
  }

  return { value: { id, title, body: text, severity, expiresAt } };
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
  const announcementsLimiter = createRateLimiter(cfg.announcementsRatePerMin, 60000);
  const adminLimiter = createRateLimiter(cfg.adminRatePerMin, 60000);

  const fearCache = { at: 0, body: null };

  // ---------- 公告存储 ----------
  let announcements = loadStore();

  function loadStore() {
    let raw;
    try {
      raw = fs.readFileSync(cfg.announcementsFile, "utf8");
    } catch (e) {
      if (e && e.code === "ENOENT") return [];
      logError("[relay] announcements store unreadable; starting with empty list");
      return [];
    }
    let parsed;
    try {
      parsed = JSON.parse(raw);
    } catch (e) {
      logError("[relay] announcements store corrupted; starting with empty list");
      return [];
    }
    const arr =
      Array.isArray(parsed)
        ? parsed
        : parsed && typeof parsed === "object" && Array.isArray(parsed.announcements)
          ? parsed.announcements
          : null;
    if (!arr) {
      logError("[relay] announcements store corrupted; starting with empty list");
      return [];
    }
    const byId = new Map();
    for (const item of arr) {
      if (!isValidStored(item)) continue;
      const clean = normalizeStored(item);
      byId.delete(clean.id);
      byId.set(clean.id, clean);
    }
    return Array.from(byId.values())
      .sort((a, b) => b.publishedAt - a.publishedAt)
      .slice(0, MAX_ANNOUNCEMENTS);
  }

  function persist(nextList) {
    const dir = path.dirname(cfg.announcementsFile);
    const tmp = path.join(
      dir,
      `.announcements.${process.pid}.${crypto.randomBytes(6).toString("hex")}.tmp`
    );
    try {
      let dirExisted = true;
      try {
        dirExisted = fs.existsSync(dir);
      } catch (e) {
        dirExisted = false;
      }
      fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
      if (!dirExisted) {
        try {
          fs.chmodSync(dir, 0o700);
        } catch (e) {
          /* Windows 等平台可能不支持，忽略 */
        }
      }
      const data = JSON.stringify({ version: 1, announcements: nextList }, null, 2);
      fs.writeFileSync(tmp, data, { encoding: "utf8", mode: 0o600 });
      try {
        fs.chmodSync(tmp, 0o600);
      } catch (e) {
        /* ignore */
      }
      fs.renameSync(tmp, cfg.announcementsFile);
      try {
        fs.chmodSync(cfg.announcementsFile, 0o600);
      } catch (e) {
        /* ignore */
      }
      return true;
    } catch (e) {
      try {
        fs.unlinkSync(tmp);
      } catch (e2) {
        /* ignore */
      }
      logError("[relay] failed to persist announcements");
      return false;
    }
  }

  function audit(ip, action, id, result) {
    const line = JSON.stringify({
      ts: new Date().toISOString(),
      ip: ip || "unknown",
      action,
      id: id || "-",
      result,
    });
    if (cfg.auditLog) {
      try {
        const dir = path.dirname(cfg.auditLog);
        fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
        try {
          const st = fs.statSync(cfg.auditLog);
          if (st.size > AUDIT_ROTATE_BYTES) {
            const rotated = cfg.auditLog + ".1";
            try {
              fs.unlinkSync(rotated);
            } catch (e) {
              /* ignore */
            }
            fs.renameSync(cfg.auditLog, rotated);
          }
        } catch (e) {
          /* 文件尚不存在 */
        }
        fs.appendFileSync(cfg.auditLog, line + "\n", { encoding: "utf8", mode: 0o600 });
        return;
      } catch (e) {
        logError("[relay] audit log write failed");
        return;
      }
    }
    logError(line);
  }

  function activeAnnouncements(now) {
    return announcements
      .filter((a) => a.publishedAt <= now && (a.expiresAt === 0 || a.expiresAt > now))
      .sort((a, b) => b.publishedAt - a.publishedAt || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0))
      .slice(0, PUBLIC_ANNOUNCEMENT_LIMIT)
      .map(publicView);
  }

  function adminList(now) {
    void now;
    return announcements
      .slice()
      .sort((a, b) => b.publishedAt - a.publishedAt || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0))
      .map(publicView);
  }

  function upsertAnnouncement(v, now) {
    let next = announcements.slice();
    let created = false;
    let ann;
    const idx = v.id ? next.findIndex((a) => a.id === v.id) : -1;
    if (idx >= 0) {
      const old = next[idx];
      ann = {
        id: old.id,
        title: v.title,
        body: v.body,
        severity: v.severity,
        publishedAt: old.publishedAt,
        expiresAt: v.expiresAt,
        updatedAt: now,
      };
      next[idx] = ann;
    } else {
      created = true;
      let id = v.id;
      if (!id) {
        do {
          id = "ann-" + now.toString(36) + "-" + crypto.randomBytes(5).toString("hex");
        } while (next.some((a) => a.id === id));
      }
      if (next.length >= MAX_ANNOUNCEMENTS) {
        next = next.filter((a) => !(a.expiresAt !== 0 && a.expiresAt <= now));
        while (next.length >= MAX_ANNOUNCEMENTS) {
          let oldest = 0;
          for (let i = 1; i < next.length; i++) {
            if (next[i].publishedAt < next[oldest].publishedAt) oldest = i;
          }
          next.splice(oldest, 1);
        }
      }
      ann = {
        id,
        title: v.title,
        body: v.body,
        severity: v.severity,
        publishedAt: now,
        expiresAt: v.expiresAt,
        updatedAt: now,
      };
      next.push(ann);
    }
    if (!persist(next)) return { error: "storage failed" };
    announcements = next;
    return { created, announcement: ann };
  }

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

  async function fetchJson(url) {
    if (inflightUpstream >= cfg.maxInflightUpstream) {
      throw upstreamError("UPSTREAM_BUSY", "upstream concurrency limit reached");
    }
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
      if (Number.isFinite(declared) && declared > cfg.maxUpstreamBytes) {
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
          if (total > cfg.maxUpstreamBytes) {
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
    // App 的现有调用是 ?symbols=BTCUSDT,ETHUSDT&fmt=2。兼容逗号分隔与 JSON 数组；
    // 未实现的 fmt 会被忽略（返回标准 ticker 数组，App 的解析层两种格式都能处理）。
    const symbols = parseBatchSymbols(raw);
    if (!symbols) return send(res, 400, { ok: false, error: "symbols must be 1-20 valid items" });
    const q = encodeURIComponent(JSON.stringify(symbols));
    return proxyJson(res, `${UPSTREAM.fapi}/fapi/v1/ticker/24hr?symbols=${q}`);
  }

  // ---------- 管理接口 ----------
  function adminRoutePath(u) {
    const p = u.pathname;
    if (p === "/admin" || p.startsWith("/admin/")) return p;
    if (cfg.csToken) {
      const prefix = "/" + cfg.csToken;
      if (p === prefix + "/admin" || p.startsWith(prefix + "/admin/")) {
        return p.slice(prefix.length);
      }
    }
    return null;
  }

  function tokenFromReq(req) {
    const auth = req.headers["authorization"];
    if (typeof auth === "string") {
      const m = /^Bearer\s+(.+)$/i.exec(auth.trim());
      if (m) return m[1].trim();
    }
    const x = req.headers["x-admin-token"];
    if (typeof x === "string") return x.trim();
    return "";
  }

  function adminAuthorized(req) {
    const provided = tokenFromReq(req);
    if (!provided) return false;
    return safeEqual(provided, cfg.adminToken);
  }

  function readJsonBody(req, res, onJson, onError) {
    let done = false;
    let timer = null;
    const fail = (status, error, close) => {
      if (done) return;
      done = true;
      if (timer) clearTimeout(timer);
      if (onError) {
        try {
          onError(status);
        } catch (e) {
          /* ignore */
        }
      }
      if (close) rejectAndClose(req, res, status, error);
      else send(res, status, { ok: false, error });
    };

    const ct = req.headers["content-type"];
    const mediaType =
      typeof ct === "string" ? ct.split(";")[0].trim().toLowerCase() : "";
    if (mediaType !== "application/json") {
      return fail(415, "content-type must be application/json", true);
    }

    const cl = req.headers["content-length"];
    if (cl !== undefined) {
      const n = Number(cl);
      if (!Number.isFinite(n) || !Number.isInteger(n) || n < 0) {
        return fail(400, "bad content-length", true);
      }
      if (n > MAX_BODY_BYTES) {
        return fail(413, "payload too large", true);
      }
    }

    const chunks = [];
    let size = 0;
    timer = setTimeout(() => fail(408, "request timeout", true), 15000);
    if (timer.unref) timer.unref();

    req.on("data", (chunk) => {
      if (done) return;
      size += chunk.length;
      if (size > MAX_BODY_BYTES) {
        return fail(413, "payload too large", true);
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      if (done) return;
      done = true;
      if (timer) clearTimeout(timer);
      let parsed;
      try {
        parsed = JSON.parse(Buffer.concat(chunks).toString("utf8"));
      } catch (e) {
        if (onError) {
          try {
            onError(400);
          } catch (e2) {
            /* ignore */
          }
        }
        return send(res, 400, { ok: false, error: "invalid json" });
      }
      try {
        onJson(parsed);
      } catch (e) {
        logError("[relay] admin handler error");
        try {
          send(res, 500, { ok: false, error: "internal error" });
        } catch (e2) {
          /* ignore */
        }
      }
    });
    req.on("aborted", () => {
      if (!done) {
        done = true;
        if (timer) clearTimeout(timer);
      }
    });
    req.on("error", () => {
      if (!done) {
        done = true;
        if (timer) clearTimeout(timer);
      }
    });
  }

  function handleAdminPost(req, res, ip) {
    readJsonBody(
      req,
      res,
      (input) => {
        const now = Date.now();
        const v = validateAnnouncement(input, now);
        if (v.error) {
          audit(ip, "publish", "-", "rejected");
          return send(res, 400, { ok: false, error: v.error });
        }
        const result = upsertAnnouncement(v.value, now);
        if (result.error) {
          audit(ip, "publish", v.value.id || "-", "error");
          return send(res, 500, { ok: false, error: "storage failed" });
        }
        audit(ip, result.created ? "create" : "update", result.announcement.id, "ok");
        return send(res, result.created ? 201 : 200, {
          ok: true,
          announcement: publicView(result.announcement),
        });
      },
      (status) => audit(ip, "publish", "-", "rejected_" + status)
    );
  }

  function handleAdmin(req, res, u, adminPath, ip) {
    // 先限流再判断管理是否启用：禁用状态下也避免被刷审计日志/磁盘
    if (!adminLimiter.check(ip)) {
      audit(ip, "admin", "-", "rate_limited");
      res.setHeader("Retry-After", "5");
      return rejectAndClose(req, res, 429, "rate limited");
    }
    if (!cfg.adminToken) {
      return rejectAndClose(req, res, 503, "admin disabled");
    }
    if (cfg.adminAllowIps.length > 0 && !cfg.adminAllowIps.includes(ip)) {
      audit(ip, "admin", "-", "forbidden_ip");
      return rejectAndClose(req, res, 403, "forbidden");
    }
    if (!adminAuthorized(req)) {
      audit(ip, "admin", "-", "unauthorized");
      return rejectAndClose(req, res, 401, "unauthorized");
    }

    const parts = adminPath.split("/").filter(Boolean);
    if (parts.length === 2 && parts[0] === "admin" && parts[1] === "announcements") {
      if (req.method === "GET" || req.method === "HEAD") {
        audit(ip, "list", "-", "ok");
        return send(res, 200, { ok: true, announcements: adminList(Date.now()) });
      }
      if (req.method === "POST") {
        return handleAdminPost(req, res, ip);
      }
      return send(res, 405, { ok: false, error: "method not allowed" });
    }

    if (parts.length === 3 && parts[0] === "admin" && parts[1] === "announcements") {
      if (req.method !== "DELETE") {
        return send(res, 405, { ok: false, error: "method not allowed" });
      }
      let id = null;
      try {
        id = decodeURIComponent(parts[2]);
      } catch (e) {
        id = null;
      }
      if (!id || !ID_RE.test(id)) {
        audit(ip, "delete", "-", "invalid_id");
        return send(res, 400, { ok: false, error: "invalid id" });
      }
      const next = announcements.filter((a) => a.id !== id);
      if (next.length === announcements.length) {
        audit(ip, "delete", id, "not_found");
        return send(res, 404, { ok: false, error: "not found" });
      }
      if (!persist(next)) {
        audit(ip, "delete", id, "error");
        return send(res, 500, { ok: false, error: "storage failed" });
      }
      announcements = next;
      audit(ip, "delete", id, "ok");
      return send(res, 200, { ok: true, deleted: id });
    }

    return send(res, 404, { ok: false, error: "not found" });
  }

  // ---------- 路由 ----------
  async function handle(req, res, u) {
    const ip = clientIp(req);
    const adminPath = adminRoutePath(u);
    if (adminPath !== null) return handleAdmin(req, res, u, adminPath, ip);

    if (req.method !== "GET" && req.method !== "HEAD") {
      return rejectAndClose(req, res, 405, "method not allowed");
    }
    const realPath = stripToken(u.pathname);

    if (realPath === "/announcements") {
      if (!announcementsLimiter.check(ip)) {
        res.setHeader("Retry-After", "5");
        return send(res, 429, { ok: false, error: "rate limited" });
      }
      const now = Date.now();
      return send(
        res,
        200,
        { ok: true, ts: now, announcements: activeAnnouncements(now) },
        { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" }
      );
    }

    if (!generalLimiter.check(ip)) {
      res.setHeader("Retry-After", "5");
      return send(res, 429, { ok: false, error: "rate limited" });
    }
    if (realPath === null) return send(res, 404, { ok: false, error: "not found" });

    if (realPath === "/__capabilities") return send(res, 200, CAPABILITIES);
    if (realPath === "/emotion") return serveEmotion(res);
    if (realPath === "/fapi/batch") return serveBatch(res, u);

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
    const adminOn = String(process.env.ADMIN_TOKEN || "").trim().length > 0;
    console.log(
      `[relay] listening on http://${host}:${port} token=${tokenOn ? "on" : "off"} admin=${
        adminOn ? "on" : "off"
      } features=${CAPABILITIES.features.join(",")}`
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
    // 未捕获异常后进程状态可能已不一致：记录后优雅停机，异常退出便于进程管理器重启。
    shutdown(1);
  });
  process.on("unhandledRejection", () => {
    console.error("[relay] unhandled rejection");
    shutdown(1);
  });
}
