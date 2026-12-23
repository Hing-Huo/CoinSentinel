"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const http = require("http");
const fs = require("fs");
const os = require("os");
const path = require("path");
const net = require("net");

const { createRelayServer } = require("../server.js");

const ADMIN_TOKEN = "test-admin-token-0123456789abcdef";
const silentLogger = { log() {}, error() {} };

function request(port, method, urlPath, opts = {}) {
  return new Promise((resolve, reject) => {
    const headers = {};
    for (const [k, v] of Object.entries(opts.headers || {})) headers[k] = v;
    const hasCL = Object.keys(headers).some((k) => k.toLowerCase() === "content-length");
    if (opts.body !== undefined && !opts.chunked && !hasCL) {
      headers["Content-Length"] = Buffer.byteLength(opts.body);
    }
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
    let gotResponse = false;
    req.on("response", () => {
      gotResponse = true;
    });
    req.on("error", (err) => {
      if (!gotResponse) reject(err);
    });
    if (opts.body !== undefined) req.write(opts.body);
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
    adminToken: "",
    trustProxy: false,
    announcementsFile: path.join(dir, "data", "announcements.json"),
    auditLog: path.join(dir, "audit.log"),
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

function postJson(ctx, body, headers = {}) {
  const merged = { "Content-Type": "application/json" };
  const hasAuth = Object.keys(headers).some((k) => {
    const lk = k.toLowerCase();
    return lk === "authorization" || lk === "x-admin-token";
  });
  if (ctx.cfg.adminToken && !hasAuth) {
    merged.Authorization = `Bearer ${ctx.cfg.adminToken}`;
  }
  return request(ctx.port, "POST", "/admin/announcements", {
    headers: { ...merged, ...headers },
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
}

function authHeaders(extra = {}) {
  return { Authorization: `Bearer ${ADMIN_TOKEN}`, ...extra };
}

function readAuditLines(ctx) {
  if (!fs.existsSync(ctx.cfg.auditLog)) return [];
  return fs
    .readFileSync(ctx.cfg.auditLog, "utf8")
    .split("\n")
    .filter(Boolean)
    .map((line) => JSON.parse(line));
}

test("未配置 ADMIN_TOKEN 时管理接口统一 503 且不泄露细节", async (t) => {
  const ctx = await startServer(t, { adminToken: "" });

  const list = await request(ctx.port, "GET", "/admin/announcements");
  assert.equal(list.status, 503);
  assert.equal(list.json.ok, false);
  assert.ok(!/ADMIN_TOKEN|stack|Error:/i.test(list.text));

  const post = await request(ctx.port, "POST", "/admin/announcements", {
    headers: { "Content-Type": "application/json" },
    body: "{}",
  });
  assert.equal(post.status, 503);

  const pub = await request(ctx.port, "GET", "/announcements");
  assert.equal(pub.status, 200);
  assert.deepEqual(pub.json.announcements, []);
});

test("管理鉴权：缺失/错误/长度不同 token 均 401，Bearer 与 X-Admin-Token 均可用", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN });

  const missing = await request(ctx.port, "GET", "/admin/announcements");
  assert.equal(missing.status, 401);

  const wrong = await request(ctx.port, "GET", "/admin/announcements", {
    headers: { Authorization: "Bearer wrong-token" },
  });
  assert.equal(wrong.status, 401);

  const wrongLen = await request(ctx.port, "GET", "/admin/announcements", {
    headers: { "X-Admin-Token": ADMIN_TOKEN + "x" },
  });
  assert.equal(wrongLen.status, 401);
  assert.ok(!wrong.text.includes(ADMIN_TOKEN));
  assert.ok(!wrongLen.text.includes(ADMIN_TOKEN));

  const viaX = await request(ctx.port, "GET", "/admin/announcements", {
    headers: { "X-Admin-Token": ADMIN_TOKEN },
  });
  assert.equal(viaX.status, 200);

  const viaBearer = await postJson(
    ctx,
    { title: "维护", body: "内容" },
    authHeaders()
  );
  assert.equal(viaBearer.status, 201);
  assert.equal(viaBearer.json.ok, true);
});

test("发布公告 201、公开读取字段与安全响应头", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN });

  const created = await postJson(ctx, {
    id: "2026-12-23-001",
    title: "  维护通知  ",
    body: "  今晚 23:00 进行中继维护，\n约 10 分钟。  ",
  });
  assert.equal(created.status, 201);
  assert.equal(created.json.ok, true);
  const a = created.json.announcement;
  assert.equal(a.id, "2026-12-23-001");
  assert.equal(a.title, "维护通知");
  assert.equal(a.body, "今晚 23:00 进行中继维护，\n约 10 分钟。");
  assert.equal(a.severity, "info");
  assert.equal(a.expiresAt, 0);
  assert.equal(typeof a.publishedAt, "number");
  assert.equal(a.updatedAt, a.publishedAt);
  assert.deepEqual(
    Object.keys(a).sort(),
    ["body", "expiresAt", "id", "publishedAt", "severity", "title", "updatedAt"]
  );

  const future = Date.now() + 3600_000;
  const created2 = await postJson(ctx, {
    title: "警告",
    body: "注意风险",
    severity: "warning",
    expiresAt: future,
  });
  assert.equal(created2.status, 201);
  assert.match(created2.json.announcement.id, /^[A-Za-z0-9_-]{1,64}$/);
  assert.equal(created2.json.announcement.severity, "warning");
  assert.equal(created2.json.announcement.expiresAt, future);

  const pub = await request(ctx.port, "GET", "/announcements");
  assert.equal(pub.status, 200);
  assert.equal(pub.headers["cache-control"], "no-store");
  assert.equal(pub.headers["x-content-type-options"], "nosniff");
  assert.equal(pub.headers["content-type"].startsWith("application/json"), true);
  assert.equal(pub.json.ok, true);
  assert.equal(typeof pub.json.ts, "number");
  assert.equal(pub.json.announcements.length, 2);
  // publishedAt 降序（同毫秒时按 id 稳定排序）
  assert.ok(pub.json.announcements[0].publishedAt >= pub.json.announcements[1].publishedAt);
  for (const item of pub.json.announcements) {
    assert.deepEqual(
      Object.keys(item).sort(),
      ["body", "expiresAt", "id", "publishedAt", "severity", "title", "updatedAt"]
    );
  }
});

test("字段校验拒绝非法输入", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN, adminRatePerMin: 1000 });
  const base = { title: "标题", body: "正文" };
  const cases = [
    { ...base, title: "" },
    { ...base, title: "   " },
    { ...base, title: "a".repeat(121) },
    { ...base, title: "bad\u0000title" },
    { ...base, title: "bad\ttitle" },
    { ...base, body: "" },
    { ...base, body: "   " },
    { ...base, body: "b".repeat(4001) },
    { ...base, body: "bad\u0007body" },
    { ...base, body: 123 },
    { ...base, title: 123 },
    { ...base, severity: "urgent" },
    { ...base, severity: null },
    { ...base, expiresAt: Date.now() - 1000 },
    { ...base, expiresAt: -1 },
    { ...base, expiresAt: "0" },
    { ...base, expiresAt: 1.5 },
    { ...base, extra: "x" },
    { ...base, id: "bad id" },
    { ...base, id: "a.b" },
    { ...base, id: "" },
    { ...base, id: 123 },
    { ...base, id: "x".repeat(65) },
  ];
  for (const payload of cases) {
    const r = await postJson(ctx, payload);
    assert.equal(r.status, 400, "应拒绝: " + JSON.stringify(payload).slice(0, 80));
    assert.equal(r.json.ok, false);
  }

  // 未产生任何公告
  const list = await request(ctx.port, "GET", "/admin/announcements", {
    headers: authHeaders(),
  });
  assert.equal(list.status, 200);
  assert.equal(list.json.announcements.length, 0);
});

test("公开读取过滤过期公告，管理列表仍可见", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN });

  const short = await postJson(ctx, {
    id: "short-lived",
    title: "短暂",
    body: "很快过期",
    expiresAt: Date.now() + 120,
  });
  assert.equal(short.status, 201);

  const pub1 = await request(ctx.port, "GET", "/announcements");
  assert.equal(pub1.json.announcements.length, 1);

  await new Promise((r) => setTimeout(r, 220));

  const pub2 = await request(ctx.port, "GET", "/announcements");
  assert.equal(pub2.json.announcements.length, 0);

  const adminList = await request(ctx.port, "GET", "/admin/announcements", {
    headers: authHeaders(),
  });
  assert.equal(adminList.status, 200);
  assert.equal(adminList.json.announcements.length, 1);
  assert.equal(adminList.json.announcements[0].id, "short-lived");
});

test("公开读取过滤 publishedAt 在未来的公告", async (t) => {
  const seedDir = fs.mkdtempSync(path.join(os.tmpdir(), "coinsentinel-relay-seed-"));
  t.after(() => {
    try {
      fs.rmSync(seedDir, { recursive: true, force: true });
    } catch (e) {
      /* ignore */
    }
  });
  const file = path.join(seedDir, "announcements.json");
  const now = Date.now();
  fs.writeFileSync(
    file,
    JSON.stringify({
      version: 1,
      announcements: [
        {
          id: "active-1",
          title: "生效",
          body: "现在生效",
          severity: "info",
          publishedAt: now - 1000,
          expiresAt: 0,
          updatedAt: now - 1000,
        },
        {
          id: "future-1",
          title: "未来",
          body: "尚未发布",
          severity: "info",
          publishedAt: now + 3600_000,
          expiresAt: 0,
          updatedAt: now + 3600_000,
        },
      ],
    })
  );

  const ctx = await startServer(t, { announcementsFile: file });
  const pub = await request(ctx.port, "GET", "/announcements");
  assert.equal(pub.status, 200);
  assert.deepEqual(
    pub.json.announcements.map((a) => a.id),
    ["active-1"]
  );
});

test("同 id POST 更新：保留 publishedAt，更新 updatedAt 与字段", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN });

  const first = await postJson(ctx, {
    id: "fixed-1",
    title: "第一版",
    body: "正文一",
  });
  assert.equal(first.status, 201);
  const publishedAt = first.json.announcement.publishedAt;

  await new Promise((r) => setTimeout(r, 15));

  const second = await postJson(ctx, {
    id: "fixed-1",
    title: "第二版",
    body: "正文二",
    severity: "critical",
  });
  assert.equal(second.status, 200);
  const a = second.json.announcement;
  assert.equal(a.id, "fixed-1");
  assert.equal(a.publishedAt, publishedAt);
  assert.ok(a.updatedAt >= publishedAt);
  assert.equal(a.title, "第二版");
  assert.equal(a.body, "正文二");
  assert.equal(a.severity, "critical");

  const pub = await request(ctx.port, "GET", "/announcements");
  assert.equal(pub.json.announcements.length, 1);
  assert.equal(pub.json.announcements[0].title, "第二版");
});

test("非法 id 与路径穿越被拒绝，不产生越界写入", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN });

  for (const id of ["../evil", "..", "a/b", "a\\b", "a b", "x".repeat(65)]) {
    const r = await postJson(ctx, { id, title: "t", body: "b" });
    assert.equal(r.status, 400, "应拒绝 id=" + id);
  }

  const ok = await postJson(ctx, { id: "ok_id-1", title: "t", body: "b" });
  assert.equal(ok.status, 201);

  const trav1 = await request(
    ctx.port,
    "DELETE",
    "/admin/announcements/..%2F..%2Fetc%2Fpasswd",
    { headers: authHeaders() }
  );
  assert.equal(trav1.status, 400);

  const trav2 = await request(ctx.port, "DELETE", "/admin/announcements/%2e%2e", {
    headers: authHeaders(),
  });
  assert.ok([400, 404].includes(trav2.status));

  const list = await request(ctx.port, "GET", "/admin/announcements", {
    headers: authHeaders(),
  });
  assert.deepEqual(
    list.json.announcements.map((a) => a.id),
    ["ok_id-1"]
  );
  assert.equal(fs.existsSync(ctx.cfg.announcementsFile), true);
  assert.ok(fs.readdirSync(path.dirname(ctx.cfg.announcementsFile)).length === 1);
});

test("非法 JSON、非对象、错误 Content-Type 返回 400/415", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN, adminRatePerMin: 1000 });

  const wrongType = await request(ctx.port, "POST", "/admin/announcements", {
    headers: { "Content-Type": "text/plain", ...authHeaders() },
    body: JSON.stringify({ title: "t", body: "b" }),
  });
  assert.equal(wrongType.status, 415);

  const noType = await request(ctx.port, "POST", "/admin/announcements", {
    headers: authHeaders(),
    body: JSON.stringify({ title: "t", body: "b" }),
  });
  assert.equal(noType.status, 415);

  for (const raw of ["{bad", "[]", "null", '"str"', "123", ""]) {
    const r = await postJson(ctx, raw, authHeaders());
    assert.equal(r.status, 400, "应拒绝 body=" + raw);
    assert.equal(r.json.ok, false);
  }

  // 带 charset 的合法 Content-Type 可用
  const ok = await request(ctx.port, "POST", "/admin/announcements", {
    headers: { "Content-Type": "application/json; charset=utf-8", ...authHeaders() },
    body: JSON.stringify({ title: "t", body: "b" }),
  });
  assert.equal(ok.status, 201);
});

test("请求体超过 16KB 返回 413，服务保持可用", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN, adminRatePerMin: 1000 });

  // 仅声明超大 Content-Length，不发送正文
  const byHeader = await request(ctx.port, "POST", "/admin/announcements", {
    headers: {
      "Content-Type": "application/json",
      "Content-Length": "20000",
      ...authHeaders(),
    },
  });
  assert.equal(byHeader.status, 413);
  assert.equal(byHeader.json.ok, false);

  // 分块传输超过 16KB
  const big = JSON.stringify({ title: "a".repeat(17000), body: "b" });
  const byChunk = await request(ctx.port, "POST", "/admin/announcements", {
    headers: { "Content-Type": "application/json", ...authHeaders() },
    body: big,
    chunked: true,
  });
  assert.equal(byChunk.status, 413);
  assert.equal(byChunk.json.ok, false);

  const alive = await request(ctx.port, "GET", "/admin/announcements", {
    headers: authHeaders(),
  });
  assert.equal(alive.status, 200);
  assert.equal(alive.json.announcements.length, 0);
});

test("删除公告：成功 200，重复删除 404，非法 id 400", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN });

  const created = await postJson(ctx, { id: "del-1", title: "待删", body: "内容" });
  assert.equal(created.status, 201);

  const del = await request(ctx.port, "DELETE", "/admin/announcements/del-1", {
    headers: authHeaders(),
  });
  assert.equal(del.status, 200);
  assert.deepEqual(del.json, { ok: true, deleted: "del-1" });

  const delAgain = await request(ctx.port, "DELETE", "/admin/announcements/del-1", {
    headers: authHeaders(),
  });
  assert.equal(delAgain.status, 404);

  const badId = await request(ctx.port, "DELETE", "/admin/announcements/bad%20id", {
    headers: authHeaders(),
  });
  assert.equal(badId.status, 400);

  const pub = await request(ctx.port, "GET", "/announcements");
  assert.equal(pub.json.announcements.length, 0);
});

test("限流：管理接口与公告接口独立，伪造 X-Real-IP 不能绕过", async (t) => {
  const ctx = await startServer(t, {
    adminToken: ADMIN_TOKEN,
    adminRatePerMin: 3,
    announcementsRatePerMin: 2,
    trustProxy: false,
  });

  for (let i = 0; i < 3; i++) {
    const r = await request(ctx.port, "GET", "/admin/announcements", {
      headers: authHeaders({ "X-Real-IP": "198.51.100." + (i + 1) }),
    });
    assert.equal(r.status, 200);
  }
  const adminLimited = await request(ctx.port, "GET", "/admin/announcements", {
    headers: authHeaders({ "X-Real-IP": "198.51.100.99" }),
  });
  assert.equal(adminLimited.status, 429);
  assert.ok(adminLimited.headers["retry-after"]);

  // 公告公开接口使用独立限流桶，不受管理限流影响
  const p1 = await request(ctx.port, "GET", "/announcements", {
    headers: { "X-Real-IP": "198.51.100.1" },
  });
  assert.equal(p1.status, 200);
  const p2 = await request(ctx.port, "GET", "/announcements", {
    headers: { "X-Real-IP": "198.51.100.2" },
  });
  assert.equal(p2.status, 200);
  const p3 = await request(ctx.port, "GET", "/announcements", {
    headers: { "X-Real-IP": "198.51.100.3" },
  });
  assert.equal(p3.status, 429);
});

test("TRUST_PROXY 默认不信任 X-Real-IP；开启后信任且 ADMIN_ALLOW_IPS 生效", async (t) => {
  // 默认：使用 socket 地址，X-Real-IP 被忽略
  const ctx1 = await startServer(t, {
    adminToken: ADMIN_TOKEN,
    adminAllowIps: ["203.0.113.9"],
    trustProxy: false,
  });
  const spoofed = await request(ctx1.port, "GET", "/admin/announcements", {
    headers: authHeaders({ "X-Real-IP": "203.0.113.9" }),
  });
  assert.equal(spoofed.status, 403);

  const ctx2 = await startServer(t, {
    adminToken: ADMIN_TOKEN,
    adminAllowIps: ["127.0.0.1"],
    trustProxy: false,
  });
  const bySocket = await request(ctx2.port, "GET", "/admin/announcements", {
    headers: authHeaders({ "X-Real-IP": "203.0.113.9" }),
  });
  assert.equal(bySocket.status, 200);

  // TRUST_PROXY=1：信任 X-Real-IP
  const ctx3 = await startServer(t, {
    adminToken: ADMIN_TOKEN,
    adminAllowIps: ["203.0.113.9"],
    trustProxy: true,
  });
  const trusted = await request(ctx3.port, "GET", "/admin/announcements", {
    headers: authHeaders({ "X-Real-IP": "203.0.113.9" }),
  });
  assert.equal(trusted.status, 200);
  const noHeader = await request(ctx3.port, "GET", "/admin/announcements", {
    headers: authHeaders(),
  });
  assert.equal(noHeader.status, 403);
});

test("持久化：重启后公告仍在，文件与目录权限正确", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN });
  const created = await postJson(ctx, {
    id: "persist-1",
    title: "持久化",
    body: "重启后仍在",
    severity: "warning",
  });
  assert.equal(created.status, 201);
  await closeServer(ctx.server);

  assert.equal(fs.existsSync(ctx.cfg.announcementsFile), true);
  const saved = JSON.parse(fs.readFileSync(ctx.cfg.announcementsFile, "utf8"));
  assert.equal(saved.announcements.length, 1);
  assert.equal(saved.announcements[0].id, "persist-1");

  if (process.platform !== "win32") {
    const dirMode = fs.statSync(path.dirname(ctx.cfg.announcementsFile)).mode & 0o777;
    const fileMode = fs.statSync(ctx.cfg.announcementsFile).mode & 0o777;
    assert.equal(dirMode, 0o700);
    assert.equal(fileMode, 0o600);
  }

  const ctx2 = await startServer(t, {
    adminToken: ADMIN_TOKEN,
    announcementsFile: ctx.cfg.announcementsFile,
  });
  const pub = await request(ctx2.port, "GET", "/announcements");
  assert.equal(pub.status, 200);
  assert.equal(pub.json.announcements.length, 1);
  assert.equal(pub.json.announcements[0].id, "persist-1");
  assert.equal(pub.json.announcements[0].severity, "warning");

  const list = await request(ctx2.port, "GET", "/admin/announcements", {
    headers: authHeaders(),
  });
  assert.equal(list.json.announcements.length, 1);
});

test("持久化：文件损坏时回退空列表并记日志，不崩溃", async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "coinsentinel-relay-corrupt-"));
  t.after(() => {
    try {
      fs.rmSync(dir, { recursive: true, force: true });
    } catch (e) {
      /* ignore */
    }
  });
  const file = path.join(dir, "announcements.json");
  fs.writeFileSync(file, "{not valid json");

  const logs = [];
  const logger = { log() {}, error: (m) => logs.push(String(m)) };
  const ctx = await startServer(t, {
    adminToken: ADMIN_TOKEN,
    announcementsFile: file,
    logger,
  });

  const pub = await request(ctx.port, "GET", "/announcements");
  assert.equal(pub.status, 200);
  assert.deepEqual(pub.json.announcements, []);
  assert.ok(logs.length >= 1);
  assert.ok(!logs.join("\n").includes(dir));

  // 之后仍可正常写入
  const created = await postJson(ctx, { id: "after-corrupt", title: "恢复", body: "内容" });
  assert.equal(created.status, 201);
  const pub2 = await request(ctx.port, "GET", "/announcements");
  assert.equal(pub2.json.announcements.length, 1);
  assert.equal(pub2.json.announcements[0].id, "after-corrupt");
});

test("审计日志记录动作/结果/IP，不记录 token", async (t) => {
  const ctx = await startServer(t, { adminToken: ADMIN_TOKEN });

  await request(ctx.port, "GET", "/admin/announcements", {
    headers: { Authorization: "Bearer wrong-secret-token" },
  });
  await postJson(ctx, { id: "audit-1", title: "审计", body: "内容" }, authHeaders());
  await request(ctx.port, "GET", "/admin/announcements", { headers: authHeaders() });
  await request(ctx.port, "DELETE", "/admin/announcements/audit-1", {
    headers: authHeaders(),
  });

  const lines = readAuditLines(ctx);
  assert.ok(lines.length >= 4);
  for (const entry of lines) {
    assert.equal(typeof entry.ts, "string");
    assert.equal(typeof entry.ip, "string");
    assert.equal(typeof entry.action, "string");
    assert.equal(typeof entry.result, "string");
    assert.equal(typeof entry.id, "string");
  }
  const actions = lines.map((l) => `${l.action}:${l.result}`);
  assert.ok(actions.includes("admin:unauthorized"));
  assert.ok(actions.includes("create:ok"));
  assert.ok(actions.includes("list:ok"));
  assert.ok(actions.includes("delete:ok"));

  const rawAudit = fs.readFileSync(ctx.cfg.auditLog, "utf8");
  assert.ok(!rawAudit.includes(ADMIN_TOKEN));
  assert.ok(!rawAudit.includes("wrong-secret-token"));
  assert.ok(!rawAudit.includes("Bearer"));
});

test("最多保留 100 条：先清理过期项，再淘汰最旧 publishedAt", async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "coinsentinel-relay-cap-"));
  t.after(() => {
    try {
      fs.rmSync(dir, { recursive: true, force: true });
    } catch (e) {
      /* ignore */
    }
  });
  const file = path.join(dir, "announcements.json");
  const now = Date.now();
  const seed = [];
  for (let i = 0; i < 99; i++) {
    seed.push({
      id: "seed-" + i,
      title: "标题" + i,
      body: "正文" + i,
      severity: "info",
      publishedAt: now - 100000 + i,
      expiresAt: 0,
      updatedAt: now - 100000 + i,
    });
  }
  seed.push({
    id: "expired-newest",
    title: "已过期",
    body: "已过期",
    severity: "info",
    publishedAt: now - 1,
    expiresAt: now - 500,
    updatedAt: now - 500,
  });
  fs.writeFileSync(file, JSON.stringify({ version: 1, announcements: seed }));

  const ctx = await startServer(t, {
    adminToken: ADMIN_TOKEN,
    announcementsFile: file,
  });
  const created = await postJson(ctx, { id: "new-1", title: "新公告", body: "内容" });
  assert.equal(created.status, 201);

  const list = await request(ctx.port, "GET", "/admin/announcements", {
    headers: authHeaders(),
  });
  assert.equal(list.status, 200);
  assert.equal(list.json.announcements.length, 100);
  const ids = list.json.announcements.map((a) => a.id);
  assert.ok(ids.includes("new-1"));
  assert.ok(!ids.includes("expired-newest"));
  assert.ok(ids.includes("seed-0"));

  // 再加一条（无过期项），应淘汰最旧 publishedAt（seed-0）
  const created2 = await postJson(ctx, { id: "new-2", title: "新公告2", body: "内容" });
  assert.equal(created2.status, 201);
  const list2 = await request(ctx.port, "GET", "/admin/announcements", {
    headers: authHeaders(),
  });
  assert.equal(list2.json.announcements.length, 100);
  const ids2 = list2.json.announcements.map((a) => a.id);
  assert.ok(!ids2.includes("seed-0"));
  assert.ok(ids2.includes("new-2"));
});

test("能力发现包含 announcements；CS_TOKEN 前缀与旧接口行为保持", async (t) => {
  const ctx = await startServer(t, { csToken: "secret", adminToken: ADMIN_TOKEN });

  const caps = await request(ctx.port, "GET", "/secret/__capabilities");
  assert.equal(caps.status, 200);
  assert.equal(caps.json.ok, true);
  assert.ok(caps.json.features.includes("relay"));
  assert.ok(caps.json.features.includes("emotion"));
  assert.ok(caps.json.features.includes("announcements"));

  const noToken = await request(ctx.port, "GET", "/__capabilities");
  assert.equal(noToken.status, 404);

  const wrongMethod = await request(ctx.port, "POST", "/secret/__capabilities");
  assert.equal(wrongMethod.status, 405);

  const notFound = await request(ctx.port, "GET", "/secret/nope");
  assert.equal(notFound.status, 404);

  // 公告与管理接口在 CS_TOKEN 前缀下同样可用
  const created = await postJson(ctx, { id: "prefixed", title: "前缀", body: "内容" }, authHeaders());
  assert.equal(created.status, 201);
  const pub = await request(ctx.port, "GET", "/secret/announcements");
  assert.equal(pub.status, 200);
  assert.equal(pub.json.announcements.length, 1);

  const rootPub = await request(ctx.port, "GET", "/announcements");
  assert.equal(rootPub.status, 404);

  const prefixedAdmin = await request(ctx.port, "GET", "/secret/admin/announcements", {
    headers: authHeaders(),
  });
  assert.equal(prefixedAdmin.status, 200);
});

test("server 超时与连接上限可配置", async (t) => {
  const ctx = await startServer(t, {
    requestTimeoutMs: 12345,
    headersTimeoutMs: 6789,
    keepAliveTimeoutMs: 2345,
    maxConnections: 321,
  });
  assert.equal(ctx.server.requestTimeout, 12345);
  assert.equal(ctx.server.headersTimeout, 6789);
  assert.equal(ctx.server.keepAliveTimeout, 2345);
  assert.equal(ctx.server.maxConnections, 321);
});

test("令牌策略：拒绝占位、过短、与 CS_TOKEN 相同的管理令牌", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "coinsentinel-relay-token-"));
  try {
    const base = {
      announcementsFile: path.join(dir, "announcements.json"),
      auditLog: path.join(dir, "audit.log"),
      logger: silentLogger,
    };
    const expectReject = (options, pattern) => {
      assert.throws(() => createRelayServer({ ...base, ...options }), pattern);
    };
    expectReject(
      { csToken: "", adminToken: "replace-with-a-long-random-admin-token" },
      /ADMIN_TOKEN/
    );
    expectReject({ csToken: "", adminToken: "short-admin-token" }, /ADMIN_TOKEN/);
    const shared = "same-token-value-".repeat(3);
    expectReject({ csToken: shared, adminToken: shared }, /ADMIN_TOKEN/);
    expectReject({ csToken: "change-me", adminToken: "" }, /CS_TOKEN/);
    expectReject(
      { csToken: "ok-strong-cs-token", adminToken: "replace-with-a-long-random-admin-token" },
      /ADMIN_TOKEN/
    );
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("IPv6 同一 /64 共用限流桶，不同 /64 互不影响", async (t) => {
  const ctx = await startServer(t, {
    announcementsRatePerMin: 2,
    trustProxy: true,
  });
  const hit = (ip) => request(ctx.port, "GET", "/announcements", { headers: { "X-Real-IP": ip } });
  assert.equal((await hit("2001:db8:1:2::1")).status, 200);
  assert.equal((await hit("2001:db8:1:2:ffff::2")).status, 200);
  assert.equal((await hit("2001:db8:1:2:abcd::3")).status, 429);
  assert.equal((await hit("2001:db8:1:3::1")).status, 200);
});

test("TRUST_PROXY 只信任内网对端（可被 TRUSTED_PROXY_IPS 收紧），且不取逗号前缀", async (t) => {
  const denied = await startServer(t, {
    adminToken: ADMIN_TOKEN,
    adminAllowIps: ["203.0.113.9"],
    trustProxy: true,
    trustedProxyIps: ["198.51.100.7"],
  });
  const r1 = await request(denied.port, "GET", "/admin/announcements", {
    headers: authHeaders({ "X-Real-IP": "203.0.113.9" }),
  });
  assert.equal(r1.status, 403);

  const accepted = await startServer(t, {
    adminToken: ADMIN_TOKEN,
    adminAllowIps: ["203.0.113.9"],
    trustProxy: true,
    trustedProxyIps: ["127.0.0.1"],
  });
  const r2 = await request(accepted.port, "GET", "/admin/announcements", {
    headers: authHeaders({ "X-Real-IP": "203.0.113.9" }),
  });
  assert.equal(r2.status, 200);
  const r3 = await request(accepted.port, "GET", "/admin/announcements", {
    headers: authHeaders({ "X-Real-IP": "203.0.113.9, 127.0.0.1" }),
  });
  assert.equal(r3.status, 403);
});

test("上游白名单、批量兼容与响应大小上限", async (t) => {
  const ctx = await startServer(t, { maxUpstreamBytes: 1024 });
  const originalFetch = global.fetch;
  const seen = [];
  global.fetch = async (url) => {
    seen.push(String(url));
    if (String(url).includes("/klines")) {
      return new Response("x".repeat(4096), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    }
    return new Response(JSON.stringify([{ symbol: "BTCUSDT", lastPrice: "1" }]), {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  };
  t.after(() => {
    global.fetch = originalFetch;
  });

  const batch = await request(
    ctx.port,
    "GET",
    "/fapi/batch?symbols=BTCUSDT,ETHUSDT&fmt=2"
  );
  assert.equal(batch.status, 200);
  const upstreamBatch = new URL(seen[seen.length - 1]);
  assert.equal(upstreamBatch.hostname, "fapi.binance.com");
  assert.equal(upstreamBatch.searchParams.get("symbols"), '["BTCUSDT","ETHUSDT"]');

  const before = seen.length;
  const heavy = [
    "/api/v3/exchangeInfo",
    "/fapi/v1/exchangeInfo",
    "/api/v3/ticker/24hr",
    "/fapi/v1/ticker/24hr",
    "/gate/api/v4/spot/tickers",
  ];
  for (const urlPath of heavy) {
    const r = await request(ctx.port, "GET", urlPath);
    assert.equal(r.status, 404, urlPath);
  }
  assert.equal(seen.length, before, "被拒绝路径不应触发上游请求");

  const kline = await request(ctx.port, "GET", "/api/v3/klines?symbol=BTCUSDT");
  assert.equal(kline.status, 502);
  assert.equal(kline.json.error, "upstream response too large");

  const gate = await request(ctx.port, "GET", "/gate/api/v4/futures/usdt/contracts/BTC_USDT");
  assert.equal(gate.status, 200);
  assert.equal(new URL(seen[seen.length - 1]).hostname, "api.gateio.ws");

  const bad = await request(ctx.port, "GET", "/fapi/batch?symbols=BTCUSDT,lowercase");
  assert.equal(bad.status, 400);
  const tooMany = Array.from({ length: 21 }, (_, i) => "BTC" + i).join(",");
  const over = await request(
    ctx.port,
    "GET",
    "/fapi/batch?symbols=" + encodeURIComponent(tooMany)
  );
  assert.equal(over.status, 400);
});

test("上游并发上限：慢请求占满名额时新请求快速返回 503", async (t) => {
  const originalFetch = global.fetch;
  let release;
  const gate = new Promise((resolve) => {
    release = resolve;
  });
  let calls = 0;
  global.fetch = async () => {
    calls += 1;
    await gate;
    return new Response("[]", {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  };
  t.after(() => {
    global.fetch = originalFetch;
    if (release) release();
  });
  const ctx = await startServer(t, { maxInflightUpstream: 1 });
  try {
    const first = request(ctx.port, "GET", "/api/v3/klines?symbol=BTCUSDT");
    for (let i = 0; i < 100 && calls === 0; i++) {
      await new Promise((resolve) => setTimeout(resolve, 10));
    }
    assert.equal(calls, 1);
    const second = await request(ctx.port, "GET", "/api/v3/klines?symbol=ETHUSDT");
    assert.equal(second.status, 503);
    assert.equal(second.headers["retry-after"], "1");
    release();
    assert.equal((await first).status, 200);
  } finally {
    release();
  }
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
