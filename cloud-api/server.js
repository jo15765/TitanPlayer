require("dotenv").config();
const crypto = require("crypto");
const express = require("express");
const cors = require("cors");
const helmet = require("helmet");
const compression = require("compression");
const rateLimit = require("express-rate-limit");
const { pool, startSyncListener } = require("./db");
const {
  hashPassword,
  verifyPassword,
  generateToken,
  hashToken,
  encryptSecret,
  decryptSecret
} = require("./security");
const { syncSourceById } = require("./syncProcessor");

const app = express();
const PORT = Number(process.env.PORT || 4000);

app.use(helmet({ crossOriginResourcePolicy: false }));
app.use(
  cors({
    origin: process.env.CORS_ORIGIN ? process.env.CORS_ORIGIN.split(",").map((s) => s.trim()) : true,
    credentials: true
  })
);
app.use(compression({ threshold: 1024 }));
app.use(express.json({ limit: "2mb" }));

const authLimiter = rateLimit({ windowMs: 15 * 60 * 1000, max: 60, standardHeaders: true, legacyHeaders: false });
app.use("/api/auth/", authLimiter);

// Active SSE subscribers keyed by account_id -> Set<res>
const sseClients = new Map();

function broadcastAccountSync(accountId, payload) {
  const set = sseClients.get(accountId);
  if (!set || set.size === 0) return;
  const frame = `event: sync\ndata: ${JSON.stringify(payload)}\n\n`;
  for (const res of set) {
    try {
      res.write(frame);
    } catch (_) {
      set.delete(res);
    }
  }
}

startSyncListener((payload) => {
  if (payload && payload.account_id) {
    broadcastAccountSync(payload.account_id, payload);
  }
});

// Periodic SSE heartbeat so proxies/routers keep TV connections alive
setInterval(() => {
  for (const set of sseClients.values()) {
    for (const res of set) {
      try {
        res.write(": ping\n\n");
      } catch (_) {}
    }
  }
}, 25_000);

// ---------------------------------------------------------------------------
// Auth Middleware for React Web Dashboard
// ---------------------------------------------------------------------------
async function requireAuth(req, res, next) {
  const header = req.headers.authorization || "";
  const token = header.startsWith("Bearer ") ? header.slice(7).trim() : "";
  if (!token) return res.status(401).json({ error: "Not authenticated" });
  const tokenHash = hashToken(token);
  const { rows } = await pool.query(
    `SELECT a.id, a.email, a.username, a.revision
       FROM web_sessions s
       JOIN accounts a ON a.id = s.account_id
      WHERE s.token_hash = $1 AND s.expires_at > NOW()`,
    [tokenHash]
  );
  if (rows.length === 0) return res.status(401).json({ error: "Session expired" });
  req.account = rows[0];
  req.tokenHash = tokenHash;
  next();
}

// ---------------------------------------------------------------------------
// Health
// ---------------------------------------------------------------------------
app.get("/api/health", async (_req, res) => {
  try {
    await pool.query("SELECT 1");
    res.json({ ok: true, db: "connected" });
  } catch (err) {
    res.status(503).json({ ok: false, error: err.message });
  }
});

// ---------------------------------------------------------------------------
// Web Dashboard Auth: Register / Login / Logout / Me
// ---------------------------------------------------------------------------
app.post("/api/auth/register", async (req, res) => {
  try {
    const email = String(req.body?.email || "").trim().toLowerCase();
    const username = String(req.body?.username || "").trim().toLowerCase();
    const password = String(req.body?.password || "");

    if (!email.includes("@") || email.length < 5) {
      return res.status(400).json({ error: "Enter a valid email address." });
    }
    if (!/^[a-z0-9_.-]{3,32}$/.test(username)) {
      return res.status(400).json({ error: "Username must be 3-32 characters (letters, numbers, ., _, -)." });
    }
    if (password.length < 6) {
      return res.status(400).json({ error: "Password must be at least 6 characters." });
    }

    const passwordHash = hashPassword(password);
    const { rows } = await pool.query(
      `INSERT INTO accounts (email, username, password_hash)
       VALUES ($1, $2, $3)
       RETURNING id, email, username, revision`,
      [email, username, passwordHash]
    );
    const account = rows[0];
    await pool.query("INSERT INTO user_settings (account_id) VALUES ($1) ON CONFLICT DO NOTHING", [account.id]);

    const token = generateToken();
    await pool.query(
      `INSERT INTO web_sessions (token_hash, account_id, user_agent, expires_at)
       VALUES ($1, $2, $3, NOW() + INTERVAL '30 days')`,
      [hashToken(token), account.id, String(req.headers["user-agent"] || "").slice(0, 200)]
    );

    res.status(201).json({ token, account });
  } catch (err) {
    if (err.code === "23505") {
      return res.status(409).json({ error: "An account with that email or username already exists." });
    }
    res.status(500).json({ error: "Registration failed." });
  }
});

app.post("/api/auth/login", async (req, res) => {
  try {
    const identifier = String(req.body?.identifier || req.body?.username || req.body?.email || "")
      .trim()
      .toLowerCase();
    const password = String(req.body?.password || "");
    if (!identifier || !password) {
      return res.status(400).json({ error: "Enter your username/email and password." });
    }

    const { rows } = await pool.query(
      `SELECT id, email, username, password_hash, revision
         FROM accounts
        WHERE email = $1 OR username = $1
        LIMIT 1`,
      [identifier]
    );
    const account = rows[0];
    if (!account || !verifyPassword(password, account.password_hash)) {
      return res.status(401).json({ error: "Invalid username/email or password." });
    }

    const token = generateToken();
    await pool.query(
      `INSERT INTO web_sessions (token_hash, account_id, user_agent, expires_at)
       VALUES ($1, $2, $3, NOW() + INTERVAL '30 days')`,
      [hashToken(token), account.id, String(req.headers["user-agent"] || "").slice(0, 200)]
    );

    res.json({
      token,
      account: { id: account.id, email: account.email, username: account.username, revision: Number(account.revision) }
    });
  } catch (err) {
    res.status(500).json({ error: "Login failed." });
  }
});

app.post("/api/auth/logout", requireAuth, async (req, res) => {
  await pool.query("DELETE FROM web_sessions WHERE token_hash = $1", [req.tokenHash]);
  res.json({ ok: true });
});

app.get("/api/auth/me", requireAuth, (req, res) => {
  res.json({ account: req.account });
});

// ---------------------------------------------------------------------------
// Web Dashboard: Playlists (Provider Sources), Settings, Devices, Sync Logs
// ---------------------------------------------------------------------------
app.get("/api/dashboard/overview", requireAuth, async (req, res) => {
  const accountId = req.account.id;
  const [sourcesRes, settingsRes, devicesRes, logsRes, countsRes] = await Promise.all([
    pool.query(
      `SELECT id, name, kind, server, username, mac, epg_url, referer, enabled,
              last_synced_at, last_error, updated_at
         FROM provider_sources
        WHERE account_id = $1
        ORDER BY sort_order ASC, created_at ASC`,
      [accountId]
    ),
    pool.query(
      `SELECT network_caching_ms, hardware_decoding, open_last_channel, user_agent, updated_at
         FROM user_settings WHERE account_id = $1`,
      [accountId]
    ),
    pool.query(
      `SELECT id, device_code, device_name, platform, last_revision, last_seen_at
         FROM devices WHERE account_id = $1 ORDER BY last_seen_at DESC`,
      [accountId]
    ),
    pool.query(
      `SELECT id, source_id, status, live_count, movie_count, series_count, duration_ms, detail, ran_at
         FROM cloud_sync_logs WHERE account_id = $1 ORDER BY ran_at DESC LIMIT 20`,
      [accountId]
    ),
    pool.query(
      `SELECT kind, COUNT(*)::int AS cnt FROM cloud_channels WHERE account_id = $1 GROUP BY kind`,
      [accountId]
    )
  ]);

  const counts = { live: 0, movie: 0, series: 0 };
  for (const r of countsRes.rows) counts[r.kind] = r.cnt;

  res.json({
    account: req.account,
    counts,
    sources: sourcesRes.rows,
    settings: settingsRes.rows[0] || {
      network_caching_ms: 1000,
      hardware_decoding: true,
      open_last_channel: false,
      user_agent: "TitanPlayer/1.0"
    },
    devices: devicesRes.rows,
    syncLogs: logsRes.rows
  });
});

app.post("/api/dashboard/sources", requireAuth, async (req, res) => {
  try {
    const accountId = req.account.id;
    const kind = ["Xtream", "M3uUrl", "Stalker"].includes(req.body?.kind) ? req.body.kind : "Xtream";
    const name = String(req.body?.name || "").trim() || `${kind} Playlist`;
    const server = String(req.body?.server || "").trim();
    const username = String(req.body?.username || "").trim();
    const password = String(req.body?.password || "");
    const mac = String(req.body?.mac || "").trim().toUpperCase();
    const epgUrl = String(req.body?.epgUrl || "").trim();
    const referer = String(req.body?.referer || "").trim();

    if (!server) return res.status(400).json({ error: "Server / Playlist URL is required." });
    if (kind === "Xtream" && (!username || !password)) {
      return res.status(400).json({ error: "Xtream requires username and password." });
    }
    if (kind === "Stalker" && !mac) {
      return res.status(400).json({ error: "Stalker requires a MAC address." });
    }

    const id = `src_${crypto.randomBytes(6).toString("hex")}`;
    await pool.query(
      `INSERT INTO provider_sources (id, account_id, name, kind, server, username, password, mac, epg_url, referer)
       VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)`,
      [id, accountId, name, kind, server, username, encryptSecret(password), mac, epgUrl, referer]
    );

    // Immediately process provider -> PostgreSQL in the intermediary!
    const syncResult = await syncSourceById(id, true);
    res.status(201).json({ id, sync: syncResult });
  } catch (err) {
    res.status(500).json({ error: err.message || "Failed to add playlist." });
  }
});

app.post("/api/dashboard/sources/:id/sync", requireAuth, async (req, res) => {
  const { rows } = await pool.query(
    "SELECT id FROM provider_sources WHERE id = $1 AND account_id = $2",
    [req.params.id, req.account.id]
  );
  if (rows.length === 0) return res.status(404).json({ error: "Source not found." });
  const syncResult = await syncSourceById(req.params.id, true);
  res.json({ sync: syncResult });
});

app.delete("/api/dashboard/sources/:id", requireAuth, async (req, res) => {
  await pool.query("DELETE FROM provider_sources WHERE id = $1 AND account_id = $2", [
    req.params.id,
    req.account.id
  ]);
  res.json({ ok: true });
});

app.put("/api/dashboard/settings", requireAuth, async (req, res) => {
  const caching = Math.min(15000, Math.max(500, Number(req.body?.network_caching_ms || 1000)));
  const hwDecode = req.body?.hardware_decoding !== false;
  const openLast = req.body?.open_last_channel === true;
  const userAgent = String(req.body?.user_agent || "TitanPlayer/1.0").trim() || "TitanPlayer/1.0";

  await pool.query(
    `INSERT INTO user_settings (account_id, network_caching_ms, hardware_decoding, open_last_channel, user_agent, revision, updated_at)
     VALUES ($1, $2, $3, $4, $5, 1, NOW())
     ON CONFLICT (account_id) DO UPDATE SET
       network_caching_ms = EXCLUDED.network_caching_ms,
       hardware_decoding = EXCLUDED.hardware_decoding,
       open_last_channel = EXCLUDED.open_last_channel,
       user_agent = EXCLUDED.user_agent,
       revision = user_settings.revision + 1,
       updated_at = NOW()`,
    [req.account.id, caching, hwDecode, openLast, userAgent]
  );
  res.json({ ok: true });
});

// ---------------------------------------------------------------------------
// Android TV Sync Endpoints (iMPlayer-Style Email Link + Real-Time SSE Push)
// ---------------------------------------------------------------------------
async function findAccountByEmail(rawEmail) {
  const email = String(rawEmail || "").trim().toLowerCase();
  if (!email.includes("@")) return null;
  const { rows } = await pool.query(
    "SELECT id, email, username, revision FROM accounts WHERE email = $1 LIMIT 1",
    [email]
  );
  return rows[0] || null;
}

app.post("/api/tv/link", async (req, res) => {
  const account = await findAccountByEmail(req.body?.email);
  if (!account) {
    return res.status(404).json({ error: "No TitanPlayer account found for that email. Register on the web dashboard first." });
  }
  const deviceCode = String(req.body?.deviceCode || "tv-default").trim().slice(0, 64);
  const deviceName = String(req.body?.deviceName || "Android TV").trim().slice(0, 80);

  await pool.query(
    `INSERT INTO devices (account_id, device_code, device_name, platform, last_seen_at)
     VALUES ($1, $2, $3, 'android-tv', NOW())
     ON CONFLICT (account_id, device_code) DO UPDATE SET
       device_name = EXCLUDED.device_name,
       last_seen_at = NOW()`,
    [account.id, deviceCode, deviceName]
  );

  res.json({
    ok: true,
    email: account.email,
    username: account.username,
    revision: Number(account.revision)
  });
});

app.get("/api/tv/sync", async (req, res) => {
  const account = await findAccountByEmail(req.query.email);
  if (!account) return res.status(404).json({ error: "Account not found" });

  const sinceRevision = Number(req.query.sinceRevision || 0);
  const currentRev = Number(account.revision);
  const deviceCode = String(req.query.deviceCode || "tv-default").trim().slice(0, 64);

  await pool.query(
    `INSERT INTO devices (account_id, device_code, last_revision, last_seen_at)
     VALUES ($1, $2, $3, NOW())
     ON CONFLICT (account_id, device_code) DO UPDATE SET
       last_revision = EXCLUDED.last_revision,
       last_seen_at = NOW()`,
    [account.id, deviceCode, currentRev]
  );

  if (sinceRevision > 0 && sinceRevision >= currentRev) {
    return res.json({ unchanged: true, revision: currentRev });
  }

  const [sourcesRes, settingsRes, favsRes, itemsRes] = await Promise.all([
    pool.query(
      `SELECT id, name, kind, server, username, password, mac, epg_url, referer
         FROM provider_sources
        WHERE account_id = $1 AND enabled = TRUE
        ORDER BY sort_order ASC, created_at ASC`,
      [account.id]
    ),
    pool.query(
      `SELECT network_caching_ms, hardware_decoding, open_last_channel, user_agent
         FROM user_settings WHERE account_id = $1`,
      [account.id]
    ),
    pool.query("SELECT channel_key FROM favorites WHERE account_id = $1 ORDER BY added_at ASC", [account.id]),
    pool.query(
      `SELECT source_id, kind, item_key, provider_id, name, group_name, country, logo_url,
              stream_url, epg_id, channel_num, provider_stream_id, stalker_cmd,
              plot, release_year, rating, catchup, catchup_days, catchup_mode, catchup_template
         FROM cloud_channels
        WHERE account_id = $1`,
      [account.id]
    )
  ]);

  const sources = sourcesRes.rows.map((s) => ({
    id: s.id,
    name: s.name,
    kind: s.kind,
    server: s.server,
    username: s.username,
    password: decryptSecret(s.password),
    mac: s.mac,
    epgUrl: s.epg_url,
    referer: s.referer
  }));

  const settings = settingsRes.rows[0] || {
    network_caching_ms: 1000,
    hardware_decoding: true,
    open_last_channel: false,
    user_agent: "TitanPlayer/1.0"
  };

  res.setHeader("Content-Type", "application/json; charset=utf-8");
  res.setHeader("Cache-Control", "no-store");
  res.write(
    `{"unchanged":false,"revision":${currentRev},"email":${JSON.stringify(account.email)},` +
      `"settings":${JSON.stringify(settings)},` +
      `"favorites":${JSON.stringify(favsRes.rows.map((r) => r.channel_key))},` +
      `"sources":${JSON.stringify(sources)},"items":[`
  );
  const rows = itemsRes.rows;
  for (let i = 0; i < rows.length; i++) {
    if (i > 0) res.write(",");
    res.write(JSON.stringify(rows[i]));
  }
  res.end("]}");
});

app.get("/api/tv/events", async (req, res) => {
  const account = await findAccountByEmail(req.query.email);
  if (!account) return res.status(404).end();

  res.setHeader("Content-Type", "text/event-stream");
  res.setHeader("Cache-Control", "no-cache");
  res.setHeader("Connection", "keep-alive");
  res.flushHeaders?.();
  res.write(`event: connected\ndata: ${JSON.stringify({ revision: Number(account.revision) })}\n\n`);

  let set = sseClients.get(account.id);
  if (!set) {
    set = new Set();
    sseClients.set(account.id, set);
  }
  set.add(res);

  req.on("close", () => {
    set.delete(res);
    if (set.size === 0) sseClients.delete(account.id);
  });
});

app.post("/api/tv/favorites", async (req, res) => {
  const account = await findAccountByEmail(req.body?.email);
  if (!account) return res.status(404).json({ error: "Account not found" });
  const key = String(req.body?.channelKey || "").trim();
  const favorite = req.body?.favorite === true;
  if (!key) return res.status(400).json({ error: "channelKey required" });

  if (favorite) {
    await pool.query(
      "INSERT INTO favorites (account_id, channel_key) VALUES ($1, $2) ON CONFLICT DO NOTHING",
      [account.id, key]
    );
  } else {
    await pool.query("DELETE FROM favorites WHERE account_id = $1 AND channel_key = $2", [account.id, key]);
  }
  res.json({ ok: true });
});

app.listen(PORT, () => {
  console.log(`[titan-cloud-api] listening on http://0.0.0.0:${PORT}`);
});
