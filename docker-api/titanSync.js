"use strict";

const crypto = require("crypto");
const security = require("./security");

const BATCH_SIZE = 2500;

function normalizeServer(raw) {
  let text = String(raw || "").trim();
  if (!text) return "";
  if (!/^https?:\/\//i.test(text)) text = `http://${text}`;
  try {
    const u = new URL(text);
    const port = u.port ? `:${u.port}` : "";
    return `${u.protocol}//${u.hostname}${port}`;
  } catch (_) {
    return "";
  }
}

function encodePart(value) {
  const s = String(value || "");
  if (/^[A-Za-z0-9._\-@+]+$/.test(s)) return s;
  return encodeURIComponent(s);
}

function countryOf(group) {
  const text = String(group || "").trim();
  const idx = text.indexOf(" | ");
  if (idx <= 0) return null;
  const prefix = text.slice(0, idx).trim();
  return prefix || null;
}

async function fetchJson(url, timeoutMs = 20000, retries = 1) {
  let lastErr = "request failed";
  for (let attempt = 0; attempt <= retries; attempt++) {
    try {
      const res = await fetch(url, {
        headers: { "User-Agent": "TitanPlayer-Cloud/1.0", Accept: "application/json" },
        signal: AbortSignal.timeout(timeoutMs)
      });
      if (res.ok) return { ok: true, data: await res.json() };
      lastErr = `HTTP ${res.status}`;
      if (res.status < 500 && res.status !== 429) return { ok: false, error: lastErr };
    } catch (err) {
      const timedOut = err.name === "TimeoutError" || err.name === "AbortError";
      lastErr = timedOut ? "Request timed out" : String(err.message || "Network error");
      if (timedOut) return { ok: false, error: lastErr };
    }
    if (attempt < retries) await new Promise((r) => setTimeout(r, 400 * (attempt + 1)));
  }
  return { ok: false, error: lastErr };
}

async function fetchXtreamCatalog(source) {
  const server = normalizeServer(source.server);
  const user = source.username || "";
  const pass = security.decryptSecret(source.password || "");
  const api = (action) =>
    `${server}/player_api.php?username=${encodeURIComponent(user)}&password=${encodeURIComponent(pass)}` +
    (action ? `&action=${encodeURIComponent(action)}` : "");

  const probe = await fetchJson(api(null), 12000, 1);
  if (!probe.ok) throw new Error(`Provider unreachable (${probe.error})`);
  const auth = probe.data && probe.data.user_info && String(probe.data.user_info.auth);
  if (auth !== "1") {
    throw new Error((probe.data && probe.data.user_info && probe.data.user_info.message) || "Xtream authentication failed");
  }

  const [liveCatRes, vodCatRes, seriesCatRes, liveRes, vodRes, seriesRes] = await Promise.all([
    fetchJson(api("get_live_categories"), 20000, 0),
    fetchJson(api("get_vod_categories"), 20000, 0),
    fetchJson(api("get_series_categories"), 20000, 0),
    fetchJson(api("get_live_streams"), 30000, 0),
    fetchJson(api("get_vod_streams"), 30000, 0),
    fetchJson(api("get_series"), 30000, 0)
  ]);

  const toCatMap = (res) => {
    const map = new Map();
    if (res.ok && Array.isArray(res.data)) {
      for (const c of res.data) {
        if (c && c.category_id != null && c.category_name) {
          map.set(String(c.category_id), String(c.category_name).trim());
        }
      }
    }
    return map;
  };

  const liveCats = toCatMap(liveCatRes);
  const vodCats = toCatMap(vodCatRes);
  const seriesCats = toCatMap(seriesCatRes);
  const livePrefix = `${server}/live/${encodePart(user)}/${encodePart(pass)}/`;
  const vodPrefix = `${server}/movie/${encodePart(user)}/${encodePart(pass)}/`;
  const items = [];
  const seenKeys = new Set();

  if (liveRes.ok && Array.isArray(liveRes.data)) {
    for (const ch of liveRes.data) {
      const id = Number(ch && ch.stream_id);
      if (!Number.isFinite(id) || id <= 0) continue;
      const key = `${source.id}:live:${id}`;
      if (seenKeys.has(key)) continue;
      seenKeys.add(key);
      const group = liveCats.get(String(ch.category_id ?? "")) || "Uncategorized";
      const days = Number(ch.tv_archive_duration) || 0;
      const archive = ch.tv_archive === 1 || ch.tv_archive === "1" || ch.tv_archive === true || days > 0;
      items.push({
        kind: "live",
        itemKey: key,
        providerId: String(id),
        name: String(ch.name || "Channel").trim() || "Channel",
        groupName: group,
        country: countryOf(group),
        logoUrl: ch.stream_icon ? String(ch.stream_icon).trim() : null,
        streamUrl: `${livePrefix}${id}.ts`,
        epgId: ch.epg_channel_id ? String(ch.epg_channel_id).trim() : null,
        channelNum: Number(ch.num) || 0,
        providerStreamId: id,
        stalkerCmd: null,
        plot: "",
        releaseYear: null,
        rating: null,
        catchup: archive,
        catchupDays: days,
        catchupMode: archive ? "xc" : "",
        catchupTemplate: ""
      });
    }
  }

  if (vodRes.ok && Array.isArray(vodRes.data)) {
    for (const m of vodRes.data) {
      const id = String(m?.stream_id ?? "").trim();
      if (!id) continue;
      const key = `${source.id}:vod:${id}`;
      if (seenKeys.has(key)) continue;
      seenKeys.add(key);
      const ext = String(m.container_extension || "mp4").trim().replace(/^\./, "") || "mp4";
      items.push({
        kind: "movie",
        itemKey: key,
        providerId: id,
        name: String(m.name || "Movie").trim() || "Movie",
        groupName: vodCats.get(String(m.category_id ?? "")) || "Movies",
        country: null,
        logoUrl: m.stream_icon ? String(m.stream_icon).trim() : null,
        streamUrl: `${vodPrefix}${id}.${ext}`,
        epgId: null,
        channelNum: 0,
        providerStreamId: null,
        stalkerCmd: null,
        plot: "",
        releaseYear: null,
        rating: m.rating ? String(m.rating).trim() : null,
        catchup: false,
        catchupDays: 0,
        catchupMode: "",
        catchupTemplate: ""
      });
    }
  }

  if (seriesRes.ok && Array.isArray(seriesRes.data)) {
    for (const s of seriesRes.data) {
      const id = String(s?.series_id ?? s?.id ?? "").trim();
      if (!id) continue;
      const key = `${source.id}:series:${id}`;
      if (seenKeys.has(key)) continue;
      seenKeys.add(key);
      items.push({
        kind: "series",
        itemKey: key,
        providerId: id,
        name: String(s.name || "Series").trim() || "Series",
        groupName: seriesCats.get(String(s.category_id ?? "")) || "Series",
        country: null,
        logoUrl: s.cover ? String(s.cover).trim() : null,
        streamUrl: "",
        epgId: null,
        channelNum: 0,
        providerStreamId: null,
        stalkerCmd: null,
        plot: String(s.plot || "").trim(),
        releaseYear: null,
        rating: null,
        catchup: false,
        catchupDays: 0,
        catchupMode: "",
        catchupTemplate: ""
      });
    }
  }

  return items;
}

async function fetchM3uCatalog(source) {
  const headers = { "User-Agent": "TitanPlayer-Cloud/1.0" };
  if (source.referer) headers.Referer = source.referer;
  const pass = security.decryptSecret(source.password || "");
  if (source.username && pass) {
    headers.Authorization = "Basic " + Buffer.from(`${source.username}:${pass}`).toString("base64");
  }
  const res = await fetch(source.server, { headers, signal: AbortSignal.timeout(30000) });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const text = await res.text();
  const lines = text.split(/\r?\n/);
  const items = [];
  const seenKeys = new Set();
  let current = null;
  let pendingGroup = null;

  const attr = (line, key) => {
    const m = line.match(new RegExp(`${key}=(?:"([^"]*)"|'([^']*)'|([^\\s,]+))`, "i"));
    return m ? (m[1] ?? m[2] ?? m[3] ?? "").trim() : "";
  };

  for (const raw of lines) {
    const line = raw.trim();
    if (!line) continue;
    if (/^#EXTGRP:/i.test(line)) {
      pendingGroup = line.slice(8).trim();
      continue;
    }
    if (/^#EXTINF/i.test(line)) {
      const comma = line.lastIndexOf(",");
      const name = comma >= 0 ? line.slice(comma + 1).trim() : "Channel";
      const group = attr(line, "group-title") || pendingGroup || "Uncategorized";
      current = {
        name: name || attr(line, "tvg-name") || "Channel",
        groupName: group,
        logoUrl: attr(line, "tvg-logo") || null,
        epgId: attr(line, "tvg-id") || null,
        channelNum: Number(attr(line, "tvg-chno")) || 0
      };
      continue;
    }
    if (line.startsWith("#")) continue;
    if (!current) continue;
    const hash = crypto.createHash("sha256").update(line).digest("hex").slice(0, 16).toUpperCase();
    const key = `${source.id}:m3u:${hash}`;
    if (!seenKeys.has(key)) {
      seenKeys.add(key);
      items.push({
        kind: "live",
        itemKey: key,
        providerId: hash,
        name: current.name,
        groupName: current.groupName,
        country: countryOf(current.groupName),
        logoUrl: current.logoUrl,
        streamUrl: line,
        epgId: current.epgId,
        channelNum: current.channelNum,
        providerStreamId: null,
        stalkerCmd: null,
        plot: "",
        releaseYear: null,
        rating: null,
        catchup: false,
        catchupDays: 0,
        catchupMode: "",
        catchupTemplate: ""
      });
    }
    current = null;
  }
  return items;
}

function computeDigest(items) {
  const h = crypto.createHash("sha1");
  h.update(String(items.length));
  for (const it of items) {
    h.update(`|${it.kind}:${it.itemKey}:${it.name}:${it.groupName}:${it.streamUrl}`);
  }
  return h.digest("hex");
}

async function batchInsertChannels(client, accountId, sourceId, items) {
  for (let i = 0; i < items.length; i += BATCH_SIZE) {
    const chunk = items.slice(i, i + BATCH_SIZE);
    await client.query(
      `INSERT INTO titan_channels (
          account_id, source_id, kind, item_key, provider_id, name, group_name,
          country, logo_url, stream_url, epg_id, channel_num, provider_stream_id,
          stalker_cmd, plot, release_year, rating, catchup, catchup_days,
          catchup_mode, catchup_template, updated_at
       )
       SELECT $1::uuid, $2::text, t.kind, t.item_key, t.provider_id, t.name, t.group_name,
              t.country, t.logo_url, t.stream_url, t.epg_id, t.channel_num, t.provider_stream_id,
              t.stalker_cmd, t.plot, t.release_year, t.rating, t.catchup, t.catchup_days,
              t.catchup_mode, t.catchup_template, NOW()
       FROM UNNEST(
          $3::text[], $4::text[], $5::text[], $6::text[], $7::text[],
          $8::text[], $9::text[], $10::text[], $11::text[], $12::int[],
          $13::int[], $14::text[], $15::text[], $16::text[], $17::text[],
          $18::boolean[], $19::int[], $20::text[], $21::text[]
       ) AS t(
          kind, item_key, provider_id, name, group_name,
          country, logo_url, stream_url, epg_id, channel_num,
          provider_stream_id, stalker_cmd, plot, release_year, rating,
          catchup, catchup_days, catchup_mode, catchup_template
       )
       ON CONFLICT (account_id, kind, item_key) DO UPDATE SET
          name = EXCLUDED.name,
          group_name = EXCLUDED.group_name,
          logo_url = EXCLUDED.logo_url,
          stream_url = EXCLUDED.stream_url,
          channel_num = EXCLUDED.channel_num,
          updated_at = NOW()`,
      [
        accountId,
        sourceId,
        chunk.map((x) => x.kind),
        chunk.map((x) => x.itemKey),
        chunk.map((x) => x.providerId),
        chunk.map((x) => x.name),
        chunk.map((x) => x.groupName),
        chunk.map((x) => x.country),
        chunk.map((x) => x.logoUrl),
        chunk.map((x) => x.streamUrl),
        chunk.map((x) => x.epgId),
        chunk.map((x) => x.channelNum),
        chunk.map((x) => x.providerStreamId),
        chunk.map((x) => x.stalkerCmd),
        chunk.map((x) => x.plot),
        chunk.map((x) => x.releaseYear),
        chunk.map((x) => x.rating),
        chunk.map((x) => x.catchup),
        chunk.map((x) => x.catchupDays),
        chunk.map((x) => x.catchupMode),
        chunk.map((x) => x.catchupTemplate)
      ]
    );
  }
}

async function writeLog(pool, accountId, sourceId, status, counts, duration, detail) {
  await pool.query(
    `INSERT INTO titan_sync_logs (account_id, source_id, status, live_count, movie_count, series_count, duration_ms, detail)
     VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
    [
      accountId,
      sourceId,
      status,
      counts.liveCount || 0,
      counts.movieCount || 0,
      counts.seriesCount || 0,
      duration,
      detail
    ]
  );
}

async function syncSourceById(pool, sourceId, force = false) {
  const started = Date.now();
  const { rows } = await pool.query("SELECT * FROM titan_sources WHERE id = $1", [sourceId]);
  const source = rows[0];
  if (!source) throw new Error("Source not found");

  if (source.kind === "Stalker") {
    const duration = Date.now() - started;
    await writeLog(pool, source.account_id, source.id, "DIRECT_ONLY", {}, duration, "Stalker portal credentials synced directly to TV devices");
    return { status: "DIRECT_ONLY", liveCount: 0, movieCount: 0, seriesCount: 0, durationMs: duration };
  }

  try {
    const items = source.kind === "Xtream" ? await fetchXtreamCatalog(source) : await fetchM3uCatalog(source);
    if (items.length === 0) throw new Error("Provider returned zero channels, movies, or series");

    const digest = computeDigest(items);
    const liveCount = items.filter((x) => x.kind === "live").length;
    const movieCount = items.filter((x) => x.kind === "movie").length;
    const seriesCount = items.filter((x) => x.kind === "series").length;
    const counts = { liveCount, movieCount, seriesCount };

    if (!force && digest === source.sync_digest) {
      const duration = Date.now() - started;
      await writeLog(pool, source.account_id, source.id, "UNCHANGED", counts, duration, "Catalog matches previous digest");
      return { status: "UNCHANGED", liveCount, movieCount, seriesCount, durationMs: duration };
    }

    const client = await pool.connect();
    try {
      await client.query("BEGIN");
      await client.query("DELETE FROM titan_channels WHERE source_id = $1", [source.id]);
      await client.query("DELETE FROM titan_categories WHERE source_id = $1", [source.id]);
      await batchInsertChannels(client, source.account_id, source.id, items);
      await client.query(
        `INSERT INTO titan_categories (account_id, source_id, kind, category_id, name, item_count, updated_at)
         SELECT account_id, source_id, kind, group_name, group_name, COUNT(*)::int, NOW()
           FROM titan_channels
          WHERE source_id = $1
          GROUP BY account_id, source_id, kind, group_name`,
        [source.id]
      );
      await client.query(
        `UPDATE titan_sources
            SET sync_digest = $2, last_synced_at = NOW(), last_error = NULL, updated_at = NOW()
          WHERE id = $1`,
        [source.id, digest]
      );
      await client.query("COMMIT");
    } catch (err) {
      await client.query("ROLLBACK");
      throw err;
    } finally {
      client.release();
    }

    const duration = Date.now() - started;
    await writeLog(pool, source.account_id, source.id, "SUCCESS", counts, duration, "Synced to PostgreSQL and pushed to TVs");
    return { status: "SUCCESS", liveCount, movieCount, seriesCount, durationMs: duration };
  } catch (err) {
    const duration = Date.now() - started;
    const msg = String(err.message || "Sync failed").slice(0, 500);
    await pool.query(`UPDATE titan_sources SET last_error = $2, updated_at = NOW() WHERE id = $1`, [source.id, msg]);
    await writeLog(pool, source.account_id, source.id, "ERROR", {}, duration, msg);
    return { status: "ERROR", error: msg, liveCount: 0, movieCount: 0, seriesCount: 0, durationMs: duration };
  }
}

async function runWithConcurrency(items, limit, fn) {
  if (items.length === 0) return;
  const queue = items.slice();
  const workers = Array.from({ length: Math.min(limit, queue.length) }, async () => {
    while (queue.length) {
      const item = queue.shift();
      await fn(item);
    }
  });
  await Promise.all(workers);
}

async function syncEnabledSources(pool) {
  const { rows } = await pool.query(
    `SELECT id, kind FROM titan_sources WHERE enabled = TRUE ORDER BY last_synced_at ASC NULLS FIRST`
  );
  const results = [];
  await runWithConcurrency(rows.filter((src) => src.kind !== "Stalker"), 3, async (src) => {
    results.push({ id: src.id, ...(await syncSourceById(pool, src.id, false)) });
  });
  return results;
}

module.exports = { syncSourceById, syncEnabledSources, runWithConcurrency, normalizeServer, computeDigest };
