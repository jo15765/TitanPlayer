require("dotenv").config();
const { Pool, Client } = require("pg");

const sslConfig =
  process.env.PGSSLMODE === "disable"
    ? false
    : process.env.PGSSLCA
      ? { ca: process.env.PGSSLCA.replace(/\\n/g, "\n"), rejectUnauthorized: true }
      : { rejectUnauthorized: false };

const baseOpts = {
  ssl: sslConfig,
  max: 15,
  idleTimeoutMillis: 30_000,
  connectionTimeoutMillis: 10_000,
  keepAlive: true,
  keepAliveInitialDelayMillis: 10_000,
  options: "-c idle_in_transaction_session_timeout=30000"
};

const pgConfig = process.env.DATABASE_URL
  ? { connectionString: process.env.DATABASE_URL, ...baseOpts }
  : {
      host: process.env.PGHOST || "127.0.0.1",
      port: Number(process.env.PGPORT || 5432),
      database: process.env.PGDATABASE || "titanplayer",
      user: process.env.PGUSER || "postgres",
      password: process.env.PGPASSWORD || "",
      ...baseOpts
    };

const pool = new Pool(pgConfig);

pool.on("error", (err) => {
  console.error("[pg-pool] idle client error:", err.message);
});

/**
 * Starts a dedicated PostgreSQL LISTEN client on channel 'titan_sync' with automatic reconnect.
 */
function startSyncListener(onPayload) {
  let client = null;
  let stopped = false;

  async function connect() {
    if (stopped) return;
    client = new Client(pgConfig);
    client.on("notification", (msg) => {
      if (msg.channel !== "titan_sync" || !msg.payload) return;
      try {
        onPayload(JSON.parse(msg.payload));
      } catch (e) {
        console.error("[pg-listen] malformed payload:", e.message);
      }
    });
    client.on("error", (err) => {
      console.error("[pg-listen] error, reconnecting in 3s:", err.message);
      scheduleReconnect();
    });
    client.on("end", () => {
      if (!stopped) scheduleReconnect();
    });
    try {
      await client.connect();
      await client.query("LISTEN titan_sync");
      console.log("[pg-listen] listening on channel 'titan_sync'");
    } catch (err) {
      console.error("[pg-listen] connect failed, retrying in 3s:", err.message);
      scheduleReconnect();
    }
  }

  let timer = null;
  function scheduleReconnect() {
    if (stopped || timer) return;
    try {
      if (client) client.end().catch(() => {});
    } catch (_) {}
    client = null;
    timer = setTimeout(() => {
      timer = null;
      connect();
    }, 3000);
  }

  connect();

  return () => {
    stopped = true;
    if (timer) clearTimeout(timer);
    if (client) client.end().catch(() => {});
  };
}

module.exports = { pool, startSyncListener };
