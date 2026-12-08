"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const http = require("node:http");
const path = require("node:path");
const { spawn, execFile } = require("node:child_process");
const { promisify } = require("node:util");
const test = require("node:test");
const { Client } = require("pg");

process.env.CREDENTIALS_KEY = "unit-test-key";
const execFileAsync = promisify(execFile);
const ROOT = path.join(__dirname, "..");
const PG_PORT = 55432;
const API_PORT = 4017;
const STRICT_PORT = 4018;
const API_KEY = "test-olympus-key";
const PG = {
  host: "127.0.0.1",
  port: PG_PORT,
  user: "postgres",
  password: "test",
  database: "titan_api_test"
};

const email = `viewer.${Date.now()}@example.com`;
const username = `viewer${String(Date.now()).slice(-8)}`;
const password = "secret-pass";
const deviceId = "phone-1";

let api;
let strictApi;
let mock;
let mockPort;
let poolConfig;
let token;
let accountId;
let sourceId;
let reminderId;
let pairingCode;

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function docker(args) {
  return execFileAsync("docker", args, { timeout: 120000 });
}

async function ensurePostgres() {
  let running = false;
  try {
    const { stdout } = await docker(["inspect", "-f", "{{.State.Running}}", "titan-api-test-pg"]);
    running = stdout.trim() === "true";
    if (!running) await docker(["start", "titan-api-test-pg"]);
  } catch {
    await docker([
      "run", "-d", "--name", "titan-api-test-pg",
      "-e", "POSTGRES_PASSWORD=test",
      "-e", "POSTGRES_DB=postgres",
      "-p", `${PG_PORT}:5432`,
      "postgres:16-alpine"
    ]);
  }
  for (let i = 0; i < 40; i++) {
    try {
      await docker(["exec", "titan-api-test-pg", "pg_isready", "-U", "postgres"]);
      return;
    } catch {
      await sleep(500);
    }
  }
  throw new Error("PostgreSQL test container did not become ready");
}

async function recreateDatabase() {
  const admin = new Client({ ...PG, database: "postgres" });
  await admin.connect();
  await admin.query("DROP DATABASE IF EXISTS titan_api_test WITH (FORCE)");
  await admin.query("CREATE DATABASE titan_api_test");
  await admin.end();
  const db = new Client(PG);
  await db.connect();
  await db.query(fs.readFileSync(path.join(ROOT, "schema.sql"), "utf8"));
  await db.end();
}

function serverEnv(port, extra = {}) {
  return {
    ...process.env,
    PGHOST: PG.host,
    PGPORT: String(PG.port),
    PGDATABASE: PG.database,
    PGUSER: PG.user,
    PGPASSWORD: PG.password,
    PGSSLMODE: "disable",
    PORT: String(port),
    API_SECRET_KEY: API_KEY,
    STRICT_DEVICE_TOKENS: "false",
    ENABLE_HDHR: "true",
    ENABLE_STREAM_PROXY: "false",
    ENABLE_WEB_DASHBOARD: "false",
    ALLOW_PRIVATE_PROVIDER_URLS: "true",
    CREDENTIALS_KEY: "unit-test-key",
    CORS_ORIGIN: "http://localhost:5173,http://127.0.0.1:5173",
    HDHR_ACCOUNT_EMAIL: email,
    HDHR_DEVICE_CODE: deviceId,
    LOG_LEVEL: "error",
    NODE_ENV: "test",
    ...extra
  };
}

function startServer(port, extra) {
  const child = spawn(process.execPath, ["server.js"], {
    cwd: ROOT,
    env: serverEnv(port, extra),
    stdio: ["ignore", "pipe", "pipe"]
  });
  child.logs = "";
  child.stdout.on("data", (buf) => { child.logs += buf.toString(); });
  child.stderr.on("data", (buf) => { child.logs += buf.toString(); });
  return child;
}

async function waitForHealth(port) {
  const url = `http://127.0.0.1:${port}/api/health`;
  for (let i = 0; i < 40; i++) {
    try {
      const res = await fetch(url);
      if (res.ok) return res.json();
    } catch (_) {}
    await sleep(250);
  }
  throw new Error(`API on ${port} did not become healthy`);
}

async function stopChild(child) {
  if (!child || child.killed) return;
  child.kill("SIGTERM");
  const exited = await Promise.race([
    new Promise((resolve) => child.once("exit", resolve)),
    sleep(4000).then(() => "timeout")
  ]);
  if (exited === "timeout") child.kill("SIGKILL");
}

async function apiFetch(port, method, urlPath, { body, headers, key = true } = {}) {
  const res = await fetch(`http://127.0.0.1:${port}${urlPath}`, {
    method,
    signal: AbortSignal.timeout(20000),
    headers: {
      "content-type": "application/json",
      ...(key ? { "x-olympus-api-key": API_KEY } : {}),
      ...(headers || {})
    },
    body: body === undefined ? undefined : JSON.stringify(body)
  });
  const text = await res.text();
  let json = null;
  if (text) {
    try { json = JSON.parse(text); } catch { json = text; }
  }
  return { status: res.status, json, text, headers: res.headers };
}

function deviceQuery(urlPath) {
  const join = urlPath.includes("?") ? "&" : "?";
  return `${urlPath}${join}email=${encodeURIComponent(email)}&deviceId=${encodeURIComponent(deviceId)}`;
}

test.before(async () => {
  await ensurePostgres();
  await recreateDatabase();
  mock = http.createServer((req, res) => {
    const url = new URL(req.url, "http://127.0.0.1");
    if (url.pathname === "/list.m3u") {
      res.setHeader("content-type", "audio/mpegurl");
      res.end('#EXTM3U\n#EXTINF:-1 tvg-id="cnn.us" tvg-logo="http://img/cnn.png" group-title="USA | News",CNN\nhttp://example.com/cnn.ts\n');
      return;
    }
    if (url.pathname !== "/player_api.php") {
      res.statusCode = 404;
      res.end("missing");
      return;
    }
    const action = url.searchParams.get("action");
    const payload = !action
      ? { user_info: { auth: "1" } }
      : action === "get_live_categories"
        ? [{ category_id: "1", category_name: "USA | Sports" }]
        : action === "get_live_streams"
          ? [{ stream_id: 7, name: "ESPN", category_id: "1", num: 12, stream_icon: "http://img/espn.png", epg_channel_id: "espn.us", tv_archive: 1, tv_archive_duration: 4 }]
          : action === "get_vod_categories"
            ? [{ category_id: "2", category_name: "Movies" }]
            : action === "get_vod_streams"
              ? [{ stream_id: 9, name: "Test Movie", category_id: "2", container_extension: "mkv", rating: "7.2" }]
              : action === "get_series_categories"
                ? [{ category_id: "3", category_name: "Series" }]
                : action === "get_series"
                  ? [{ series_id: 4, name: "Test Series", category_id: "3", plot: "A plot" }]
                  : [];
    res.setHeader("content-type", "application/json");
    res.end(JSON.stringify(payload));
  });
  await new Promise((resolve) => mock.listen(0, "127.0.0.1", resolve));
  mockPort = mock.address().port;
  api = startServer(API_PORT);
  const health = await waitForHealth(API_PORT);
  assert.equal(health.ok, true);
  assert.equal(health.db, "postgresql");
  strictApi = startServer(STRICT_PORT, { API_SECRET_KEY: "", STRICT_DEVICE_TOKENS: "true", PORT: String(STRICT_PORT) });
  await waitForHealth(STRICT_PORT);
  poolConfig = PG;
});

test.after(async () => {
  await stopChild(api);
  await stopChild(strictApi);
  if (mock) await new Promise((resolve) => mock.close(resolve));
});

test("health, cors, and API key gate", async () => {
  const health = await apiFetch(API_PORT, "GET", "/api/health", { key: false });
  assert.equal(health.status, 200);
  assert.equal(health.json.ok, true);
  assert.equal(typeof health.json.uptimeSec, "number");

  const options = await apiFetch(API_PORT, "OPTIONS", "/api/auth/login", {
    key: false,
    headers: { origin: "http://localhost:5173" }
  });
  assert.equal(options.status, 204);
  assert.match(options.headers.get("access-control-allow-methods"), /PUT/);
  assert.match(options.headers.get("access-control-allow-headers"), /Authorization/);
  assert.equal(options.headers.get("access-control-allow-origin"), "http://localhost:5173");

  const blocked = await apiFetch(API_PORT, "POST", "/api/login", {
    key: false,
    body: { email }
  });
  assert.equal(blocked.status, 403);

  const badKey = await apiFetch(API_PORT, "GET", "/api/setup", {
    headers: { "x-olympus-api-key": "nope" }
  });
  assert.equal(badKey.status, 403);
});

test("Titan web auth, dashboard settings, and TV sync", async () => {
  const bad = await apiFetch(API_PORT, "POST", "/api/auth/register", {
    key: false,
    body: { email: "nope", username: "ab", password: "123" }
  });
  assert.equal(bad.status, 400);

  const registered = await apiFetch(API_PORT, "POST", "/api/auth/register", {
    key: false,
    body: { email, username, password }
  });
  assert.equal(registered.status, 201, JSON.stringify(registered.json));
  token = registered.json.token;
  accountId = registered.json.account.id;
  assert.equal(registered.json.account.email, email);
  assert.equal(registered.json.account.username, username);
  assert.ok(token);

  const duplicate = await apiFetch(API_PORT, "POST", "/api/auth/register", {
    key: false,
    body: { email, username: `${username}x`, password }
  });
  assert.equal(duplicate.status, 409);

  const badLogin = await apiFetch(API_PORT, "POST", "/api/auth/login", {
    key: false,
    body: { identifier: username, password: "wrong-pass" }
  });
  assert.equal(badLogin.status, 401);

  const login = await apiFetch(API_PORT, "POST", "/api/auth/login", {
    key: false,
    body: { identifier: username, password }
  });
  assert.equal(login.status, 200);
  token = login.json.token;

  const me = await apiFetch(API_PORT, "GET", "/api/auth/me", {
    key: false,
    headers: { authorization: `Bearer ${token}` }
  });
  assert.equal(me.status, 200);
  assert.equal(me.json.account.email, email);

  const missing = await apiFetch(API_PORT, "GET", "/api/auth/me", { key: false });
  assert.equal(missing.status, 401);

  const settings = await apiFetch(API_PORT, "PUT", "/api/dashboard/settings", {
    key: false,
    headers: { authorization: `Bearer ${token}` },
    body: { network_caching_ms: 2500, hardware_decoding: false, open_last_channel: true, user_agent: "TitanPlayer/Test" }
  });
  assert.equal(settings.status, 200);
  assert.equal(settings.json.ok, true);

  const stalker = await apiFetch(API_PORT, "POST", "/api/dashboard/sources", {
    key: false,
    headers: { authorization: `Bearer ${token}` },
    body: { kind: "Stalker", name: "Portal", server: "http://127.0.0.1/stalker", mac: "00:1a:79:00:00:01" }
  });
  assert.equal(stalker.status, 201, JSON.stringify(stalker.json));
  assert.equal(stalker.json.sync.status, "DIRECT_ONLY");

  const xtream = await apiFetch(API_PORT, "POST", "/api/dashboard/sources", {
    key: false,
    headers: { authorization: `Bearer ${token}` },
    body: {
      kind: "Xtream",
      name: "Mock Provider",
      server: `http://127.0.0.1:${mockPort}`,
      username: "demo",
      password: "demo-pass"
    }
  });
  assert.equal(xtream.status, 201, JSON.stringify(xtream.json));
  assert.equal(xtream.json.sync.status, "SUCCESS");
  assert.equal(xtream.json.sync.liveCount, 1);
  assert.equal(xtream.json.sync.movieCount, 1);
  assert.equal(xtream.json.sync.seriesCount, 1);
  sourceId = xtream.json.id;

  const m3u = await apiFetch(API_PORT, "POST", "/api/dashboard/sources", {
    key: false,
    headers: { authorization: `Bearer ${token}` },
    body: { kind: "M3uUrl", name: "M3U", server: `http://127.0.0.1:${mockPort}/list.m3u` }
  });
  assert.equal(m3u.status, 201, JSON.stringify(m3u.json));
  assert.equal(m3u.json.sync.status, "SUCCESS");
  assert.equal(m3u.json.sync.liveCount, 1);

  const overview = await apiFetch(API_PORT, "GET", "/api/dashboard/overview", {
    key: false,
    headers: { authorization: `Bearer ${token}` }
  });
  assert.equal(overview.status, 200);
  assert.equal(overview.json.counts.live, 2);
  assert.equal(overview.json.counts.movie, 1);
  assert.equal(overview.json.counts.series, 1);
  assert.equal(overview.json.settings.network_caching_ms, 2500);
  assert.equal(overview.json.settings.hardware_decoding, false);
  assert.equal(overview.json.sources.length, 3);

  const resync = await apiFetch(API_PORT, "POST", `/api/dashboard/sources/${sourceId}/sync`, {
    key: false,
    headers: { authorization: `Bearer ${token}` }
  });
  assert.equal(resync.status, 200);
  assert.equal(resync.json.sync.status, "SUCCESS");

  const missingSource = await apiFetch(API_PORT, "POST", "/api/dashboard/sources/missing/sync", {
    key: false,
    headers: { authorization: `Bearer ${token}` }
  });
  assert.equal(missingSource.status, 404);

  const { syncSourceById } = require("../titanSync");
  const { Pool } = require("pg");
  const pool = new Pool({ ...poolConfig, ssl: false });
  let unchanged;
  try {
    unchanged = await syncSourceById(pool, sourceId, false);
  } finally {
    await pool.end();
  }
  assert.equal(unchanged.status, "UNCHANGED", JSON.stringify(unchanged));

  const linkMissing = await apiFetch(API_PORT, "POST", "/api/tv/link", {
    key: false,
    body: { email: "nobody@example.com" }
  });
  assert.equal(linkMissing.status, 404);

  const link = await apiFetch(API_PORT, "POST", "/api/tv/link", {
    key: false,
    body: { email, deviceCode: "living-room", deviceName: "Living Room" }
  });
  assert.equal(link.status, 200);
  assert.equal(link.json.ok, true);
  assert.equal(link.json.username, username);

  const sync = await apiFetch(API_PORT, "GET", `/api/tv/sync?email=${encodeURIComponent(email)}&deviceCode=living-room`, { key: false });
  assert.equal(sync.status, 200);
  assert.equal(sync.json.unchanged, false);
  assert.equal(sync.json.items.length, 4);
  assert.ok(sync.json.items.some((item) => item.kind === "movie" && String(item.item_key).endsWith(":vod:9")));
  assert.ok(sync.json.items.some((item) => item.kind === "live" && item.catchup_mode === "xc"));
  assert.equal(sync.json.settings.user_agent, "TitanPlayer/Test");
  const xtreamSource = sync.json.sources.find((s) => s.id === sourceId);
  assert.equal(xtreamSource.password, "demo-pass");
  const revision = sync.json.revision;

  const fav = await apiFetch(API_PORT, "POST", "/api/tv/favorites", {
    key: false,
    body: { email, channelKey: "live:espn", favorite: true }
  });
  assert.equal(fav.status, 200);

  const afterFav = await apiFetch(
    API_PORT,
    "GET",
    `/api/tv/sync?email=${encodeURIComponent(email)}&deviceCode=living-room&sinceRevision=${revision}`,
    { key: false }
  );
  assert.equal(afterFav.status, 200);
  assert.equal(afterFav.json.unchanged, false);
  assert.deepEqual(afterFav.json.favorites, ["live:espn"]);

  const same = await apiFetch(
    API_PORT,
    "GET",
    `/api/tv/sync?email=${encodeURIComponent(email)}&deviceCode=living-room&sinceRevision=${afterFav.json.revision}`,
    { key: false }
  );
  assert.equal(same.json.unchanged, true);

  const unfav = await apiFetch(API_PORT, "POST", "/api/tv/favorites", {
    key: false,
    body: { email, channelKey: "live:espn", favorite: false }
  });
  assert.equal(unfav.status, 200);
  const cleared = await apiFetch(API_PORT, "GET", `/api/tv/sync?email=${encodeURIComponent(email)}&deviceCode=living-room`, { key: false });
  assert.deepEqual(cleared.json.favorites, []);

  const events = await fetch(
    `http://127.0.0.1:${API_PORT}/api/tv/events?email=${encodeURIComponent(email)}`,
    { headers: { accept: "text/event-stream" }, signal: AbortSignal.timeout(10000) }
  );
  assert.equal(events.status, 200);
  assert.match(events.headers.get("content-type"), /text\/event-stream/);
  const reader = events.body.getReader();
  const first = await reader.read();
  await reader.cancel();
  assert.match(Buffer.from(first.value).toString(), /connected/);

  const unbuffered = await fetch(
    `http://127.0.0.1:${API_PORT}/api/tv/events?email=${encodeURIComponent(email)}`,
    { signal: AbortSignal.timeout(3000) }
  );
  assert.equal(unbuffered.status, 200);
  const unbufferedReader = unbuffered.body.getReader();
  const unbufferedFirst = await unbufferedReader.read();
  await unbufferedReader.cancel();
  assert.match(Buffer.from(unbufferedFirst.value).toString(), /connected/);

  const removed = await apiFetch(API_PORT, "DELETE", `/api/dashboard/sources/${m3u.json.id}`, {
    key: false,
    headers: { authorization: `Bearer ${token}` }
  });
  assert.equal(removed.status, 200);
  const afterDelete = await apiFetch(API_PORT, "GET", "/api/dashboard/overview", {
    key: false,
    headers: { authorization: `Bearer ${token}` }
  });
  assert.equal(afterDelete.json.counts.live, 1);
  assert.equal(afterDelete.json.sources.length, 2);

  const logout = await apiFetch(API_PORT, "POST", "/api/auth/logout", {
    key: false,
    headers: { authorization: `Bearer ${token}` }
  });
  assert.equal(logout.status, 200);
  const afterLogout = await apiFetch(API_PORT, "GET", "/api/auth/me", {
    key: false,
    headers: { authorization: `Bearer ${token}` }
  });
  assert.equal(afterLogout.status, 401);
});

test("Olympus device API keeps its existing contracts", async () => {
  const setupEmpty = await apiFetch(API_PORT, "GET", "/api/setup");
  assert.equal(setupEmpty.status, 200);
  assert.equal(setupEmpty.json.ready, false);
  assert.equal(setupEmpty.json.cloud, true);

  const setupBad = await apiFetch(API_PORT, "POST", "/api/setup", { body: { email, deviceId } });
  assert.equal(setupBad.status, 400);

  const setup = await apiFetch(API_PORT, "POST", "/api/setup", {
    body: {
      email,
      deviceId,
      zip: "10001",
      mode: "xtream",
      host: "https://1.1.1.1",
      username: "user",
      password: "pass"
    }
  });
  assert.equal(setup.status, 200, JSON.stringify(setup.json));
  assert.equal(setup.json.ok, true);

  const ready = await apiFetch(API_PORT, "GET", `/api/setup?deviceId=${deviceId}`);
  assert.equal(ready.json.ready, true);

  const stampMissing = await apiFetch(API_PORT, "GET", "/api/sync/stamp");
  assert.equal(stampMissing.status, 400);
  const stamp = await apiFetch(API_PORT, "GET", `/api/sync/stamp?deviceId=${deviceId}`);
  assert.equal(stamp.status, 200);
  assert.equal(stamp.json.ok, true);
  assert.ok(stamp.json.login >= 1);

  const provider = await apiFetch(API_PORT, "GET", `/api/provider-login?deviceId=${deviceId}`);
  assert.equal(provider.status, 200);
  assert.equal(provider.json.username, "user");
  assert.equal(provider.json.password, "pass");

  const registered = await apiFetch(API_PORT, "POST", "/api/register", {
    body: { email, deviceId, platform: "android", deviceName: "Phone" }
  });
  assert.equal(registered.status, 200, JSON.stringify(registered.json));
  assert.equal(registered.json.deviceToken, null);
  pairingCode = registered.json.pairingCode;
  assert.match(pairingCode, /^\d{6}$/);
  const freshDevice = await apiFetch(API_PORT, "POST", "/api/register", {
    body: { email, deviceId: "phone-fresh", platform: "android", deviceName: "Fresh" }
  });
  assert.equal(freshDevice.status, 200, JSON.stringify(freshDevice.json));
  assert.match(freshDevice.json.deviceToken, /^oly_/);

  const claimBad = await apiFetch(API_PORT, "POST", "/api/pair/claim", { body: { pairingCode: "12" } });
  assert.equal(claimBad.status, 400);

  const login = await apiFetch(API_PORT, "POST", "/api/login", { body: { email, deviceId } });
  assert.equal(login.status, 200);
  assert.equal(login.json.email, email);
  assert.ok(Array.isArray(login.json.favorites.ids));

  const lineupGet = await apiFetch(API_PORT, "GET", deviceQuery("/api/lineup"));
  assert.equal(lineupGet.status, 200);
  const lineupSave = await apiFetch(API_PORT, "POST", deviceQuery("/api/lineup"), {
    body: { lineup: { hiddenGroups: ["sports"], revision: Date.now() } }
  });
  assert.equal(lineupSave.status, 200);
  assert.equal(lineupSave.json.ok, true);
  await apiFetch(API_PORT, "POST", deviceQuery("/api/lineup"), {
    body: { lineup: { hiddenGroups: ["news"], revision: Date.now() + 5 } }
  });
  const history = await apiFetch(API_PORT, "GET", deviceQuery("/api/lineup/history"));
  assert.equal(history.status, 200);
  assert.ok(history.json.history.length >= 1);
  const undo = await apiFetch(API_PORT, "POST", deviceQuery("/api/lineup/undo"), {
    body: { historyId: history.json.history[0].id }
  });
  assert.equal(undo.status, 200);
  assert.equal(undo.json.ok, true);

  const favGet = await apiFetch(API_PORT, "GET", deviceQuery("/api/favorites"));
  assert.equal(favGet.status, 200);
  const favAdd = await apiFetch(API_PORT, "POST", deviceQuery("/api/favorites"), { body: { add: "live:1" } });
  assert.equal(favAdd.status, 200);
  assert.ok(favAdd.json.favorites.ids.includes("live:1"));

  const auto = await apiFetch(API_PORT, "POST", deviceQuery("/api/favorites/auto"), { body: { mode: "sports" } });
  assert.equal(auto.status, 200);
  assert.equal(auto.json.ok, true);
  const autoBad = await apiFetch(API_PORT, "POST", deviceQuery("/api/favorites/auto"), { body: { mode: "nope" } });
  assert.equal(autoBad.status, 400);

  const db = new Client(PG);
  await db.connect();
  await db.query(
    `INSERT INTO cloud_channels (id, account_id, device_code, name, stream_url, group_title, category_id, kind, epg_channel_id)
     VALUES ('ch-espn', $1, $2, 'ESPN HD', 'https://example.com/espn.ts', 'Sports', 'sports', 'live', 'espn.us')`,
    [accountId, deviceId]
  );
  await db.end();

  const catalog = await apiFetch(API_PORT, "GET", deviceQuery("/api/catalog/sync?kind=live"));
  assert.equal(catalog.status, 200, catalog.text);
  const catalogBody = typeof catalog.json === "string" ? JSON.parse(catalog.json) : catalog.json;
  assert.ok(Array.isArray(catalogBody.channels));
  assert.ok(catalogBody.channels.some((ch) => ch.name === "ESPN HD"));

  const badKind = await apiFetch(API_PORT, "GET", deviceQuery("/api/catalog/sync?kind=nope"));
  assert.equal(badKind.status, 400);
  const delta = await apiFetch(API_PORT, "GET", deviceQuery(`/api/catalog/sync?kind=live&since=${Date.now() - 60000}`));
  assert.equal(delta.status, 200);
  assert.equal(delta.json.delta, true);

  const search = await apiFetch(API_PORT, "GET", deviceQuery("/api/catalog/search?q=ESPN&kind=live"));
  assert.equal(search.status, 200);
  assert.ok(search.json.channels.some((ch) => ch.name === "ESPN HD"));
  const group = await apiFetch(API_PORT, "GET", deviceQuery("/api/catalog/group"));
  assert.equal(group.status, 200);
  assert.equal(group.json.total, 0);
  const snapshot = await apiFetch(API_PORT, "POST", deviceQuery("/api/catalog"), {
    body: { groups: [{ id: "sports", name: "Sports" }], countries: ["US"], channelCount: 1, libraryStamp: 10 }
  });
  assert.equal(snapshot.status, 200);

  const profile = await apiFetch(API_PORT, "GET", deviceQuery("/api/profile"));
  assert.equal(profile.status, 200);
  assert.equal(profile.json["olympus-iptv"], "profile");
  const profileSave = await apiFetch(API_PORT, "POST", deviceQuery("/api/profile"), {
    body: { lineup: { hiddenGroups: [] }, favorites: ["live:9"] }
  });
  assert.equal(profileSave.status, 200);

  const epg = await apiFetch(API_PORT, "POST", deviceQuery("/api/epg/parse"), { body: { enabled: true } });
  assert.equal(epg.status, 200);
  assert.equal(epg.json.nameEpg, true);

  for (const pathName of ["/api/sanitize/channels", "/api/sanitize/groups", "/api/sanitize"]) {
    const sanitized = await apiFetch(API_PORT, "POST", deviceQuery(pathName), {
      body: { channelStrip: [], channelKept: [], groupStrip: [] }
    });
    assert.equal(sanitized.status, 200, `${pathName} ${sanitized.text}`);
    assert.equal(sanitized.json.ok, true);
  }
  const renameMissing = await apiFetch(API_PORT, "POST", deviceQuery("/api/groups/rename"), { body: {} });
  assert.equal(renameMissing.status, 400);
  const renamed = await apiFetch(API_PORT, "POST", deviceQuery("/api/groups/rename"), {
    body: { find: "Sports", replace: "Games" }
  });
  assert.equal(renamed.status, 200);

  const watch = await apiFetch(API_PORT, "POST", deviceQuery("/api/watch-history"), {
    body: { channelId: "ch-espn", name: "ESPN HD", positionMs: 1000, durationMs: 5000, section: "live" }
  });
  assert.equal(watch.status, 200);
  const watchList = await apiFetch(API_PORT, "GET", deviceQuery("/api/watch-history"));
  assert.equal(watchList.json.items[0].channelId, "ch-espn");

  const recordings = await apiFetch(API_PORT, "POST", deviceQuery("/api/recordings"), {
    body: { recordings: { items: [{ id: "rec1" }], revision: Date.now() } }
  });
  assert.equal(recordings.status, 200);
  const recordingList = await apiFetch(API_PORT, "GET", deviceQuery("/api/recordings"));
  assert.equal(recordingList.json.recordings.items[0].id, "rec1");

  const reminder = await apiFetch(API_PORT, "POST", deviceQuery("/api/reminders"), {
    body: { channelId: "ch-espn", channelNumber: 12, channelName: "ESPN", title: "Game", startMillis: Date.now() + 3600000, leadMinutes: 10 }
  });
  assert.equal(reminder.status, 200);
  reminderId = reminder.json.id;
  const reminderUpdate = await apiFetch(API_PORT, "POST", deviceQuery("/api/reminders/update"), {
    body: { id: reminderId, minutes: 5 }
  });
  assert.equal(reminderUpdate.status, 200);
  const reminderList = await apiFetch(API_PORT, "GET", deviceQuery("/api/reminders"));
  assert.equal(reminderList.json.reminders[0].leadMinutes, 5);
  const reminderDelete = await apiFetch(API_PORT, "POST", deviceQuery("/api/reminders/delete"), { body: { id: reminderId } });
  assert.equal(reminderDelete.status, 200);
  const reminderAgain = await apiFetch(API_PORT, "POST", deviceQuery("/api/reminders"), {
    body: { id: "rem-2", channelId: "ch-espn", title: "Later", startMillis: Date.now() + 7200000 }
  });
  assert.equal(reminderAgain.status, 200);
  const reminderHttpDelete = await apiFetch(API_PORT, "DELETE", deviceQuery("/api/reminders/rem-2"));
  assert.equal(reminderHttpDelete.status, 200);

  const logWrite = await apiFetch(API_PORT, "POST", "/api/logs/error", {
    body: { email, deviceId, platform: "android", tag: "TEST", message: "boom", appVersion: "1.2.3" }
  });
  assert.equal(logWrite.status, 200);
  const logRead = await apiFetch(API_PORT, "GET", "/api/logs/error");
  assert.equal(logRead.status, 200);
  assert.ok(logRead.json.logs.some((row) => row.message === "boom"));

  const devices = await apiFetch(API_PORT, "POST", deviceQuery("/api/devices"), { body: {} });
  assert.equal(devices.status, 200);
  assert.ok(devices.json.devices.some((d) => d.id === deviceId));

  const other = await apiFetch(API_PORT, "POST", "/api/register", {
    body: { email, deviceId: "phone-2", platform: "android", deviceName: "Other" }
  });
  assert.equal(other.status, 200);
  const cloned = await apiFetch(API_PORT, "POST", deviceQuery("/api/devices/clone"), {
    body: { sourceDeviceId: deviceId, targetDeviceIds: ["phone-2"] }
  });
  assert.equal(cloned.status, 200, JSON.stringify(cloned.json));
  assert.deepEqual(cloned.json.copiedTo, ["phone-2"]);
  const shared = await apiFetch(API_PORT, "POST", deviceQuery("/api/devices/shared-mode"), {
    body: { targetDeviceId: "phone-2", enabled: true }
  });
  assert.equal(shared.status, 200);
  assert.equal(shared.json.sharedMode, true);

  const rotated = await apiFetch(API_PORT, "POST", deviceQuery("/api/devices/rotate-token"), { body: {} });
  assert.equal(rotated.status, 200);
  assert.match(rotated.json.deviceToken, /^oly_/);

  const sse = await fetch(`http://127.0.0.1:${API_PORT}${deviceQuery("/api/events")}`, {
    headers: { "x-olympus-api-key": API_KEY, accept: "text/event-stream" },
    signal: AbortSignal.timeout(10000)
  });
  assert.equal(sse.status, 200);
  const sseReader = sse.body.getReader();
  const sseFirst = await sseReader.read();
  await sseReader.cancel();
  assert.match(Buffer.from(sseFirst.value).toString(), /connected/);

  const providerSave = await apiFetch(API_PORT, "POST", deviceQuery("/api/providers"), {
    body: { label: "Backup", mode: "xtream", server: "https://1.1.1.1", username: "backup", password: "hidden" }
  });
  assert.equal(providerSave.status, 200, JSON.stringify(providerSave.json));
  const providerList = await apiFetch(API_PORT, "GET", deviceQuery("/api/providers"));
  assert.equal(providerList.status, 200);
  assert.ok(providerList.json.providers.some((p) => p.id === providerSave.json.id));
  assert.equal(providerList.json.providers.find((p) => p.id === providerSave.json.id).password, undefined);
  const providerDelete = await apiFetch(API_PORT, "DELETE", deviceQuery(`/api/providers/${providerSave.json.id}`));
  assert.equal(providerDelete.status, 200);

  const alts = await apiFetch(API_PORT, "GET", deviceQuery("/api/channels/ch-espn/alternates"));
  assert.equal(alts.status, 200);
  assert.equal(alts.json.ok, true);
  const playlist = await apiFetch(API_PORT, "GET", deviceQuery("/api/export/playlist.m3u"));
  assert.equal(playlist.status, 200);
  assert.match(playlist.text, /#EXTM3U/);
  assert.match(playlist.text, /ESPN HD/);
  const xml = await apiFetch(API_PORT, "GET", deviceQuery("/api/export/epg.xml"));
  assert.equal(xml.status, 200);
  assert.match(xml.text, /<tv/);
  const catchupMissing = await apiFetch(API_PORT, "GET", deviceQuery("/api/catchup/url"));
  assert.equal(catchupMissing.status, 400);
  const catchup = await apiFetch(API_PORT, "GET", deviceQuery(`/api/catchup/url?channelId=ch-espn&startMs=${Date.now() - 60000}&durationMin=30`));
  assert.equal(catchup.status, 200, JSON.stringify(catchup.json));
  assert.match(catchup.json.url, /timeshift/);

  const sessions = await apiFetch(API_PORT, "GET", deviceQuery("/api/proxy/sessions"));
  assert.equal(sessions.status, 200);
  assert.equal(sessions.json.enabled, false);
  const proxy = await apiFetch(API_PORT, "GET", deviceQuery("/api/proxy/stream/ch-espn"));
  assert.equal(proxy.status, 403);

  const rule = await apiFetch(API_PORT, "POST", deviceQuery("/api/dvr/rules"), {
    body: { titlePattern: "NFL", channelId: "ch-espn", channelName: "ESPN", leadMinutes: 2, tailMinutes: 5, keepLast: 3 }
  });
  assert.equal(rule.status, 200);
  const rules = await apiFetch(API_PORT, "GET", deviceQuery("/api/dvr/rules"));
  assert.ok(rules.json.rules.some((row) => row.id === rule.json.id));
  const ruleDelete = await apiFetch(API_PORT, "DELETE", deviceQuery(`/api/dvr/rules/${rule.json.id}`));
  assert.equal(ruleDelete.status, 200);

  const beat = await apiFetch(API_PORT, "POST", deviceQuery("/api/telemetry/heartbeat"), {
    body: { channelId: "ch-espn", channelName: "ESPN", bitrateKbps: 4500, status: "playing" }
  });
  assert.equal(beat.status, 200);
  const summary = await apiFetch(API_PORT, "GET", deviceQuery("/api/telemetry/summary"));
  assert.equal(summary.status, 200);
  assert.ok(summary.json.activeSessions.some((row) => row.channelId === "ch-espn"));

  const discover = await apiFetch(API_PORT, "GET", "/discover.json", { key: false });
  assert.equal(discover.status, 200);
  assert.equal(discover.json.FriendlyName, "ClearCast Tuner");
  const lineupStatus = await apiFetch(API_PORT, "GET", "/lineup_status.json", { key: false });
  assert.equal(lineupStatus.json.ScanPossible, 1);
  const hdhr = await apiFetch(API_PORT, "GET", `/lineup.json?email=${encodeURIComponent(email)}&deviceId=${deviceId}`, { key: false });
  assert.equal(hdhr.status, 200, hdhr.text);
  assert.ok(Array.isArray(hdhr.json));
  assert.ok(hdhr.json.some((row) => row.GuideName === "ESPN HD"));

  const removed = await apiFetch(API_PORT, "POST", deviceQuery("/api/playlist/remove"), { body: {} });
  assert.equal(removed.status, 200);
  assert.equal(removed.json.ok, true);

  const deleted = await apiFetch(API_PORT, "POST", deviceQuery("/api/devices/delete"), {
    body: { targetDeviceId: "phone-2" }
  });
  assert.equal(deleted.status, 200);
  assert.equal(deleted.json.deleted, "phone-2");
  const badDelete = await apiFetch(API_PORT, "POST", deviceQuery("/api/devices/delete"), {
    body: { targetDeviceId: "__shared__" }
  });
  assert.equal(badDelete.status, 400);
});

test("strict device tokens reject missing tokens", async () => {
  const open = await apiFetch(STRICT_PORT, "GET", deviceQuery("/api/lineup"), { key: false });
  assert.equal(open.status, 401);
  const registered = await apiFetch(STRICT_PORT, "POST", "/api/register", {
    key: false,
    body: { email, deviceId: "strict-phone", platform: "android", deviceName: "Strict" }
  });
  assert.equal(registered.status, 200, JSON.stringify(registered.json));
  const denied = await apiFetch(
    STRICT_PORT,
    "GET",
    `/api/lineup?email=${encodeURIComponent(email)}&deviceId=strict-phone`,
    { key: false }
  );
  assert.equal(denied.status, 401);
  const allowed = await apiFetch(
    STRICT_PORT,
    "GET",
    `/api/lineup?email=${encodeURIComponent(email)}&deviceId=strict-phone`,
    { key: false, headers: { "x-device-token": registered.json.deviceToken } }
  );
  assert.equal(allowed.status, 200, JSON.stringify(allowed.json));
});

test("ingestion worker completes a cycle", async () => {
  const worker = spawn(process.execPath, ["worker.js"], {
    cwd: ROOT,
    env: serverEnv(0, { API_SECRET_KEY: "", LOG_LEVEL: "info" }),
    stdio: ["ignore", "pipe", "pipe"]
  });
  let logs = "";
  worker.stdout.on("data", (buf) => { logs += buf.toString(); });
  worker.stderr.on("data", (buf) => { logs += buf.toString(); });
  for (let i = 0; i < 40 && !/Cycle started/.test(logs); i++) await sleep(250);
  await stopChild(worker);
  assert.match(logs, /Cycle started/);
  assert.doesNotMatch(logs, /Worker startup failed/);
  assert.doesNotMatch(logs, /Titan source sync error/);
});
