"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const http = require("http");
const net = require("net");
const os = require("os");
const fs = require("fs");
const path = require("path");

const { createRelayServer } = require("../server.js");

const silentLogger = { log() {}, error() {} };

function request(port, method, urlPath, opts = {}) {
  return new Promise((resolve, reject) => {
    const headers = {};
    for (const [k, v] of Object.entries(opts.headers || {})) headers[k] = v;
    const req = http.request(
      { host: "127.0.0.1", port, method, path: urlPath, headers, agent: false },
      (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () => {
          const text = Buffer.concat(chunks).toString("utf8");
          let json = null;
          try {
            json = JSON.parse(text);
          } catch (e) {
            /* 非 JSON 响应 */
          }
          resolve({ status: res.statusCode, headers: res.headers, text, json });
        });
      }
    );
    req.on("error", reject);
    req.end();
  });
}

async function closeServer(server) {
  await new Promise((resolve) => {
    server.close(() => resolve());
    if (typeof server.closeAllConnections === "function") server.closeAllConnections();
  });
}

async function startServer(t, options = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "coinsentinel-relay-test-"));
  const cfg = {
    csToken: "",
    trustProxy: false,
    logger: silentLogger,
    ...options,
  };
  const server = createRelayServer(cfg);
  try {
    await new Promise((resolve, reject) => {
      server.once("error", reject);
      server.listen(0, "127.0.0.1", resolve);
    });
  } catch (e) {
    try {
      fs.rmSync(dir, { recursive: true, force: true });
    } catch (e2) {
      /* ignore */
    }
    throw e;
  }
  const port = server.address().port;
  t.after(async () => {
    await closeServer(server);
    try {
      fs.rmSync(dir, { recursive: true, force: true });
    } catch (e) {
      /* ignore */
    }
  });
  return { server, port, dir, cfg };
}

function mockFetch(t, handler) {
  const originalFetch = global.fetch;
  let calls = 0;
  global.fetch = async (url, init) => {
    calls += 1;
    return handler(String(url), init, calls);
  };
  t.after(() => {
    global.fetch = originalFetch;
  });
  return () => calls;
}

function okJson(body) {
  return new Response(typeof body === "string" ? body : JSON.stringify(body), {
    status: 200,
    headers: { "content-type": "application/json" },
  });
}

test("能力发现与路径 token 前缀", async (t) => {
  const ctx = await startServer(t, { csToken: "secret" });

  const caps = await request(ctx.port, "GET", "/secret/__capabilities");
  assert.equal(caps.status, 200);
  assert.equal(caps.json.ok, true);
  assert.equal(caps.json.api, 1);
  assert.deepEqual(caps.json.features, ["relay", "emotion", "radar"]);
  assert.equal(caps.headers["cache-control"], "no-store");

  const missing = await request(ctx.port, "GET", "/__capabilities");
  assert.equal(missing.status, 404);

  const wrong = await request(ctx.port, "GET", "/wrong/__capabilities");
  assert.equal(wrong.status, 404);

  const post = await request(ctx.port, "POST", "/secret/__capabilities");
  assert.equal(post.status, 405);
});

test("占位 CS_TOKEN 导致启动失败", () => {
  assert.throws(
    () => createRelayServer({ csToken: "replace-with-a-long-random-cs-token", logger: silentLogger }),
    /CS_TOKEN/
  );
});

test("情绪接口返回数值并在 30 分钟内缓存", async (t) => {
  const calls = mockFetch(t, () =>
    okJson({ data: [{ value: "27", timestamp: "1700000000" }] })
  );
  const ctx = await startServer(t);

  const first = await request(ctx.port, "GET", "/emotion");
  assert.equal(first.status, 200);
  assert.equal(first.json.ok, true);
  assert.equal(first.json.fear.value, 27);
  assert.equal(first.json.fear.at, 1700000000000);

  const second = await request(ctx.port, "GET", "/emotion");
  assert.equal(second.status, 200);
  assert.equal(second.json.fear.value, 27);
  assert.equal(calls(), 1, "第二次请求应命中缓存");
});

test("情绪上游失败时返回 fear=null", async (t) => {
  mockFetch(t, () => {
    throw new Error("upstream down");
  });
  const ctx = await startServer(t);
  const r = await request(ctx.port, "GET", "/emotion");
  assert.equal(r.status, 200);
  assert.equal(r.json.ok, true);
  assert.equal(r.json.fear, null);
});

test("上游白名单、批量兼容与只读转发", async (t) => {
  const seen = [];
  const calls = mockFetch(t, (url) => {
    seen.push(url);
    return okJson([]);
  });
  const ctx = await startServer(t);

  const batch = await request(ctx.port, "GET", "/fapi/batch?symbols=BTCUSDT,ETHUSDT&fmt=2");
  assert.equal(batch.status, 200);
  const u = new URL(seen[seen.length - 1]);
  assert.equal(u.origin, "https://fapi.binance.com");
  assert.equal(u.pathname, "/fapi/v1/ticker/24hr");
  assert.deepEqual(JSON.parse(u.searchParams.get("symbols")), ["BTCUSDT", "ETHUSDT"]);

  const jsonBatch = await request(
    ctx.port,
    "GET",
    "/fapi/batch?symbols=" + encodeURIComponent('["BTCUSDT"]')
  );
  assert.equal(jsonBatch.status, 200);
  assert.deepEqual(JSON.parse(new URL(seen[seen.length - 1]).searchParams.get("symbols")), [
    "BTCUSDT",
  ]);

  const bad = await request(ctx.port, "GET", "/fapi/batch?symbols=BTCUSDT,lowercase");
  assert.equal(bad.status, 400);
  const tooMany = Array.from({ length: 21 }, (_, i) => "BTC" + i).join(",");
  const over = await request(
    ctx.port,
    "GET",
    "/fapi/batch?symbols=" + encodeURIComponent(tooMany)
  );
  assert.equal(over.status, 400);

  const before = calls();
  for (const p of [
    "/fapi/v1/depth?symbol=BTCUSDT",
    "/fapi/v1/ticker/24hr",
    "/api/v3/ticker/24hr",
    "/futures/data/",
    "/gate/api/v4/futures/usdt/contracts/BTC_USDT/extra",
  ]) {
    const r = await request(ctx.port, "GET", p);
    assert.equal(r.status, 404, p);
  }
  assert.equal(calls(), before, "被拒绝路径不应触发上游请求");

  const kline = await request(ctx.port, "GET", "/api/v3/klines?symbol=BTCUSDT");
  assert.equal(kline.status, 200);
  assert.equal(new URL(seen[seen.length - 1]).origin, "https://data-api.binance.vision");

  const gate = await request(ctx.port, "GET", "/gate/api/v4/futures/usdt/contracts/BTC_USDT");
  assert.equal(gate.status, 200);
  assert.equal(new URL(seen[seen.length - 1]).hostname, "api.gateio.ws");
  assert.equal(new URL(seen[seen.length - 1]).pathname, "/api/v4/futures/usdt/contracts/BTC_USDT");
});

test("上游响应体超限返回 502", async (t) => {
  mockFetch(t, () => okJson("x".repeat(4096)));
  const ctx = await startServer(t, { maxUpstreamBytes: 1024 });
  const r = await request(ctx.port, "GET", "/api/v3/klines?symbol=BTCUSDT");
  assert.equal(r.status, 502);
  assert.equal(r.json.error, "upstream response too large");
});

test("上游并发上限：慢请求占满名额时新请求快速返回 503", async (t) => {
  let release;
  const gate = new Promise((resolve) => {
    release = resolve;
  });
  const calls = mockFetch(t, async () => {
    await gate;
    return okJson([]);
  });
  t.after(() => {
    if (release) release();
  });
  const ctx = await startServer(t, { maxInflightUpstream: 1 });
  try {
    const first = request(ctx.port, "GET", "/api/v3/klines?symbol=BTCUSDT");
    for (let i = 0; i < 100 && calls() === 0; i++) {
      await new Promise((resolve) => setTimeout(resolve, 10));
    }
    assert.equal(calls(), 1);
    const second = await request(ctx.port, "GET", "/api/v3/klines?symbol=ETHUSDT");
    assert.equal(second.status, 503);
    assert.equal(second.headers["retry-after"], "1");
    release();
    assert.equal((await first).status, 200);
  } finally {
    release();
  }
});

test("限流：默认不信任 X-Real-IP；受信代理下按 IP 与 IPv6 /64 分桶", async (t) => {
  const direct = await startServer(t, { ratePerMin: 1 });
  assert.equal(
    (await request(direct.port, "GET", "/__capabilities", { headers: { "X-Real-IP": "203.0.113.1" } })).status,
    200
  );
  assert.equal(
    (await request(direct.port, "GET", "/__capabilities", { headers: { "X-Real-IP": "203.0.113.2" } })).status,
    429
  );

  const proxied = await startServer(t, {
    ratePerMin: 1,
    trustProxy: true,
    trustedProxyIps: ["127.0.0.1"],
  });
  assert.equal(
    (await request(proxied.port, "GET", "/__capabilities", { headers: { "X-Real-IP": "203.0.113.1" } })).status,
    200
  );
  assert.equal(
    (await request(proxied.port, "GET", "/__capabilities", { headers: { "X-Real-IP": "203.0.113.1" } })).status,
    429
  );
  assert.equal(
    (await request(proxied.port, "GET", "/__capabilities", { headers: { "X-Real-IP": "203.0.113.2" } })).status,
    200
  );
  // 非法/逗号拼接头不被采信，回落 socket 地址
  assert.equal(
    (await request(proxied.port, "GET", "/__capabilities", { headers: { "X-Real-IP": "203.0.113.3, 127.0.0.1" } })).status,
    200
  );

  const v6 = await startServer(t, {
    ratePerMin: 1,
    trustProxy: true,
    trustedProxyIps: ["127.0.0.1"],
  });
  assert.equal(
    (await request(v6.port, "GET", "/__capabilities", { headers: { "X-Real-IP": "2001:db8:1:2::1" } })).status,
    200
  );
  assert.equal(
    (await request(v6.port, "GET", "/__capabilities", { headers: { "X-Real-IP": "2001:db8:1:2::ffff" } })).status,
    429
  );
  assert.equal(
    (await request(v6.port, "GET", "/__capabilities", { headers: { "X-Real-IP": "2001:db8:1:3::1" } })).status,
    200
  );
});

test("WebSocket 升级拒绝未列入白名单的浏览器 Origin", async (t) => {
  const ctx = await startServer(t, { csToken: "secret", allowedWsOrigins: [] });
  const requestText =
    "GET /secret/ws/dstream?streams=btcusdt@ticker HTTP/1.1\r\n" +
    "Host: 127.0.0.1\r\n" +
    "Upgrade: websocket\r\n" +
    "Connection: Upgrade\r\n" +
    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
    "Sec-WebSocket-Version: 13\r\n" +
    "Origin: https://evil.example\r\n\r\n";
  const out = await new Promise((resolve) => {
    let data = "";
    const sock = net.connect(ctx.port, "127.0.0.1", () => sock.write(requestText));
    const finish = () => {
      sock.destroy();
      resolve(data);
    };
    sock.on("data", (chunk) => {
      data += chunk.toString("utf8");
      if (data.includes("\r\n\r\n")) finish();
    });
    sock.on("error", finish);
    sock.on("close", finish);
    setTimeout(finish, 1500);
  });
  assert.match(out, /^HTTP\/1\.1 403 Forbidden/);
});

test("背离雷达 /scan 返回分桶榜单并命中内存缓存", async (t) => {
  const calls = mockFetch(t, (url) => {
    if (url.includes("/fapi/v1/exchangeInfo")) {
      return okJson({
        symbols: [
          { symbol: "BTCUSDT", contractType: "PERPETUAL" },
          { symbol: "ETHUSDT", contractType: "PERPETUAL" },
          { symbol: "TSLAUSDT", contractType: "TRADIFI_PERPETUAL" },
        ],
      });
    }
    if (url.includes("/fapi/v1/ticker/24hr")) {
      return okJson([
        { symbol: "BTCUSDT", quoteVolume: "2000000", lastPrice: "50000" },
        { symbol: "ETHUSDT", quoteVolume: "1500000", lastPrice: "3000" },
        { symbol: "TSLAUSDT", quoteVolume: "5000000", lastPrice: "100" },
      ]);
    }
    const u = new URL(url);
    const sym = u.searchParams.get("symbol");
    if (url.includes("/futures/data/openInterestHist")) {
      const oi = sym === "BTCUSDT" ? ["100", "110"] : ["100", "101"];
      return okJson([
        { timestamp: 0, sumOpenInterestValue: oi[0] },
        { timestamp: 1000, sumOpenInterestValue: oi[1] },
      ]);
    }
    if (url.includes("/fapi/v1/klines")) {
      return okJson([[0, "100"], [1000, "100"], [2000, "100"], [3000, "100"]]);
    }
    throw new Error("unexpected upstream " + url);
  });
  const ctx = await startServer(t, { scanMaxSymbols: 10 });

  const bad = await request(ctx.port, "GET", "/scan?period=7d");
  assert.equal(bad.status, 400);

  const first = await request(ctx.port, "GET", "/scan?period=2h&top=400");
  assert.equal(first.status, 200);
  assert.equal(first.json.ok, true);
  assert.equal(first.json.period, "2h");
  assert.equal(first.json.window, "2h×2");
  assert.equal(first.json.minOi, 3);
  assert.equal(first.json.sample, 2);
  assert.equal(first.json.valid, 1);
  assert.equal(first.json.cache, "MISS");
  assert.equal(first.json.buckets.planter.length, 1);
  assert.equal(first.json.buckets.planter[0].sym, "BTC");
  assert.equal(first.json.buckets.planter[0].oi, 10);
  assert.equal(first.json.buckets.planter[0].px, 0);
  assert.equal(first.json.buckets.planter[0].div, 10);
  assert.equal(first.json.buckets.planter[0].vol, 2000000);
  assert.deepEqual(Object.keys(first.json.buckets).sort(), [
    "breakout", "extreme", "panic", "planter", "pullback", "resonance",
  ]);

  const before = calls();
  const second = await request(ctx.port, "GET", "/scan?period=2h&top=400");
  assert.equal(second.status, 200);
  assert.equal(second.json.cache, "HIT");
  assert.equal(calls(), before, "缓存命中不应产生新的上游请求");
});

test("背离雷达上游失败时返回 503", async (t) => {
  mockFetch(t, () => {
    throw new Error("upstream down");
  });
  const ctx = await startServer(t);
  const r = await request(ctx.port, "GET", "/scan?period=2h&top=400");
  assert.equal(r.status, 503);
  assert.equal(r.json.ok, false);
});

test("server 超时与连接上限可配置", async (t) => {
  const ctx = await startServer(t, {
    requestTimeoutMs: 12345,
    headersTimeoutMs: 5432,
    keepAliveTimeoutMs: 4321,
    maxConnections: 77,
  });
  assert.equal(ctx.server.requestTimeout, 12345);
  assert.equal(ctx.server.headersTimeout, 5432);
  assert.equal(ctx.server.keepAliveTimeout, 4321);
  assert.equal(ctx.server.maxConnections, 77);
});
