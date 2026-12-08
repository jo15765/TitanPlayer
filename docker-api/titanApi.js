"use strict";

const crypto = require("crypto");
const security = require("./security");
const titanSync = require("./titanSync");

const sseClients = new Map();
let heartbeat = null;
let stopListen = null;

function writeSse(res, chunk) {
  if (!res || res.writableEnded || res.destroyed) return false;
  try {
    res.write(chunk);
    if (typeof res.flush === "function") res.flush();
    return true;
  } catch (_) {
    return false;
  }
}

function broadcastAccountSync(accountId, payload) {
  const set = sseClients.get(accountId);
  if (!set || set.size === 0) return;
  const frame = `event: sync\ndata: ${JSON.stringify(payload)}\n\n`;
  for (const res of set) {
    if (!writeSse(res, frame)) set.delete(res);
  }
}

function allowsPrivateProviders() {
  return String(process.env.ALLOW_PRIVATE_PROVIDER_URLS || "").toLowerCase() === "true";
}

async function assertProviderUrl(raw) {
  if (allowsPrivateProviders()) return String(raw || "").trim();
  return security.assertSafeProviderUrl(raw);
}

function registerTitanRoutes(app, { pool, listenChannel, log }) {
  const authLimiter = require("express-rate-limit")({
    windowMs: 15 * 60 * 1000,
    max: 60,
    standardHeaders: true,
    legacyHeaders: false,
    message: { error: "Too many authentication attempts, try again later." }
  });
  app.use("/api/auth/", authLimiter);

  if (typeof listenChannel === "function" && !stopListen) {
    stopListen = listenChannel("titan_sync", (payload) => {
      if (payload && payload.account_id) broadcastAccountSync(payload.account_id, payload);
    });
  }

  if (!heartbeat) {
    heartbeat = setInterval(() => {
      for (const set of sseClients.values()) {
        for (const res of set) {
          if (!writeSse(res, ": ping\n\n")) set.delete(res);
        }
      }
    }, 25_000);
    heartbeat.unref();
  }

  async function requireAuth(req, res, next) {
    try {
      const header = req.headers.authorization || "";
      const token = header.startsWith("Bearer ") ? header.slice(7).trim() : "";
      if (!token) return res.status(401).json({ error: "Not authenticated" });
      const tokenHash = security.hashToken(token);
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
    } catch (err) {
      log.error({ err: err.message }, "titan auth failed");
      res.status(500).json({ error: "Not authenticated" });
    }
  }

  async function findAccountByEmail(rawEmail) {
    const email = String(rawEmail || "").trim().toLowerCase();
    if (!email.includes("@")) return null;
    const { rows } = await pool.query(
      "SELECT id, email, username, revision FROM accounts WHERE email = $1 LIMIT 1",
      [email]
    );
    return rows[0] || null;
  }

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

      const passwordHash = await security.hashPassword(password);
      const existing = await pool.query(
        `SELECT id, password_hash FROM accounts WHERE email = $1`,
        [email]
      );
      if (existing.rows[0]?.password_hash) {
        return res.status(409).json({ error: "An account with that email or username already exists." });
      }
      const nameTaken = await pool.query(
        `SELECT 1 FROM accounts WHERE username = $1 AND ($2::uuid IS NULL OR id <> $2::uuid)`,
        [username, existing.rows[0]?.id || null]
      );
      if (nameTaken.rows.length) {
        return res.status(409).json({ error: "An account with that email or username already exists." });
      }

      let account;
      if (existing.rows[0]) {
        const updated = await pool.query(
          `UPDATE accounts
              SET username = $2, password_hash = $3, updated_at = NOW()
            WHERE id = $1 AND password_hash IS NULL
            RETURNING id, email, username, revision`,
          [existing.rows[0].id, username, passwordHash]
        );
        if (!updated.rows[0]) {
          return res.status(409).json({ error: "An account with that email or username already exists." });
        }
        account = updated.rows[0];
      } else {
        const inserted = await pool.query(
          `INSERT INTO accounts (email, username, password_hash)
           VALUES ($1, $2, $3)
           RETURNING id, email, username, revision`,
          [email, username, passwordHash]
        );
        account = inserted.rows[0];
      }

      await pool.query(
        "INSERT INTO user_settings (account_id) VALUES ($1) ON CONFLICT DO NOTHING",
        [account.id]
      );

      const token = security.generateToken();
      await pool.query(
        `INSERT INTO web_sessions (token_hash, account_id, user_agent, expires_at)
         VALUES ($1, $2, $3, NOW() + INTERVAL '30 days')`,
        [security.hashToken(token), account.id, String(req.headers["user-agent"] || "").slice(0, 200)]
      );

      res.status(201).json({ token, account });
    } catch (err) {
      if (err.code === "23505") {
        return res.status(409).json({ error: "An account with that email or username already exists." });
      }
      log.error({ err: err.message }, "titan register failed");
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
      if (!account || !(await security.verifyPassword(password, account.password_hash))) {
        return res.status(401).json({ error: "Invalid username/email or password." });
      }

      const token = security.generateToken();
      await pool.query(
        `INSERT INTO web_sessions (token_hash, account_id, user_agent, expires_at)
         VALUES ($1, $2, $3, NOW() + INTERVAL '30 days')`,
        [security.hashToken(token), account.id, String(req.headers["user-agent"] || "").slice(0, 200)]
      );

      res.json({
        token,
        account: {
          id: account.id,
          email: account.email,
          username: account.username,
          revision: Number(account.revision)
        }
      });
    } catch (err) {
      log.error({ err: err.message }, "titan login failed");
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

  app.get("/api/dashboard/overview", requireAuth, async (req, res) => {
    try {
      const accountId = req.account.id;
      const [sourcesRes, settingsRes, devicesRes, logsRes, countsRes] = await Promise.all([
        pool.query(
          `SELECT id, name, kind, server, username, mac, epg_url, referer, enabled,
                  last_synced_at, last_error, updated_at
             FROM titan_sources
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
             FROM titan_sync_logs WHERE account_id = $1 ORDER BY ran_at DESC LIMIT 20`,
          [accountId]
        ),
        pool.query(
          `SELECT kind, COUNT(*)::int AS cnt FROM titan_channels WHERE account_id = $1 GROUP BY kind`,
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
    } catch (err) {
      log.error({ err: err.message }, "titan overview failed");
      res.status(500).json({ error: "Could not load the dashboard." });
    }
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
      await assertProviderUrl(server);

      const id = `src_${crypto.randomBytes(6).toString("hex")}`;
      await pool.query(
        `INSERT INTO titan_sources (id, account_id, name, kind, server, username, password, mac, epg_url, referer)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)`,
        [id, accountId, name, kind, server, username, security.encryptSecret(password), mac, epgUrl, referer]
      );

      const syncResult = await titanSync.syncSourceById(pool, id, true);
      res.status(201).json({ id, sync: syncResult });
    } catch (err) {
      res.status(500).json({ error: err.message || "Failed to add playlist." });
    }
  });

  app.post("/api/dashboard/sources/:id/sync", requireAuth, async (req, res) => {
    try {
      const { rows } = await pool.query(
        "SELECT id FROM titan_sources WHERE id = $1 AND account_id = $2",
        [req.params.id, req.account.id]
      );
      if (rows.length === 0) return res.status(404).json({ error: "Source not found." });
      const syncResult = await titanSync.syncSourceById(pool, req.params.id, true);
      res.json({ sync: syncResult });
    } catch (err) {
      res.status(500).json({ error: err.message || "Sync failed." });
    }
  });

  app.delete("/api/dashboard/sources/:id", requireAuth, async (req, res) => {
    await pool.query("DELETE FROM titan_sources WHERE id = $1 AND account_id = $2", [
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

  app.post("/api/tv/link", async (req, res) => {
    try {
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
    } catch (err) {
      log.error({ err: err.message }, "tv link failed");
      res.status(500).json({ error: "Could not link this TV." });
    }
  });

  app.get("/api/tv/sync", async (req, res) => {
    try {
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
             FROM titan_sources
            WHERE account_id = $1 AND enabled = TRUE
            ORDER BY sort_order ASC, created_at ASC`,
          [account.id]
        ),
        pool.query(
          `SELECT network_caching_ms, hardware_decoding, open_last_channel, user_agent
             FROM user_settings WHERE account_id = $1`,
          [account.id]
        ),
        pool.query("SELECT channel_key FROM titan_favorites WHERE account_id = $1 ORDER BY added_at ASC", [account.id]),
        pool.query(
          `SELECT source_id, kind, item_key, provider_id, name, group_name, country, logo_url,
                  stream_url, epg_id, channel_num, provider_stream_id, stalker_cmd,
                  plot, release_year, rating, catchup, catchup_days, catchup_mode, catchup_template
             FROM titan_channels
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
        password: security.decryptSecret(s.password),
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
      const itemRows = itemsRes.rows;
      for (let i = 0; i < itemRows.length; i++) {
        if (i > 0) res.write(",");
        res.write(JSON.stringify(itemRows[i]));
      }
      res.end("]}");
    } catch (err) {
      log.error({ err: err.message }, "tv sync failed");
      res.status(500).json({ error: "Sync failed." });
    }
  });

  app.get("/api/tv/events", async (req, res) => {
    const account = await findAccountByEmail(req.query.email);
    if (!account) return res.status(404).end();

    req.socket?.setTimeout(0);
    res.setHeader("Content-Type", "text/event-stream");
    res.setHeader("Cache-Control", "no-cache, no-transform");
    res.setHeader("Connection", "keep-alive");
    res.setHeader("X-Accel-Buffering", "no");
    res.flushHeaders?.();
    writeSse(res, `event: connected\ndata: ${JSON.stringify({ revision: Number(account.revision) })}\n\n`);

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
    try {
      const account = await findAccountByEmail(req.body?.email);
      if (!account) return res.status(404).json({ error: "Account not found" });
      const key = String(req.body?.channelKey || "").trim();
      const favorite = req.body?.favorite === true;
      if (!key) return res.status(400).json({ error: "channelKey required" });

      if (favorite) {
        await pool.query(
          "INSERT INTO titan_favorites (account_id, channel_key) VALUES ($1, $2) ON CONFLICT DO NOTHING",
          [account.id, key]
        );
      } else {
        await pool.query("DELETE FROM titan_favorites WHERE account_id = $1 AND channel_key = $2", [account.id, key]);
      }
      res.json({ ok: true });
    } catch (err) {
      log.error({ err: err.message }, "tv favorite failed");
      res.status(500).json({ error: "Could not update favorites." });
    }
  });
}

function stopTitanPush() {
  if (heartbeat) {
    clearInterval(heartbeat);
    heartbeat = null;
  }
  if (stopListen) {
    try { stopListen(); } catch (_) {}
    stopListen = null;
  }
}

module.exports = { registerTitanRoutes, stopTitanPush, broadcastAccountSync };
