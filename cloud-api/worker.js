require("dotenv").config();
const { pool } = require("./db");
const { syncSourceById } = require("./syncProcessor");

const INTERVAL_MS = Math.max(5, Number(process.env.SYNC_INTERVAL_MINUTES || 15)) * 60 * 1000;

async function runCycle() {
  console.log(`[worker] starting catalog sync cycle (${new Date().toISOString()})`);
  try {
    const { rows } = await pool.query(
      "SELECT id, name, kind FROM provider_sources WHERE enabled = TRUE ORDER BY last_synced_at ASC NULLS FIRST"
    );
    for (const src of rows) {
      if (src.kind === "Stalker") continue;
      const result = await syncSourceById(src.id, false);
      console.log(
        `[worker] ${src.name} (${src.id}) -> ${result.status} (live=${result.liveCount}, vod=${result.movieCount}, series=${result.seriesCount}, ${result.durationMs}ms)`
      );
    }
  } catch (err) {
    console.error("[worker] cycle error:", err.message);
  }
}

runCycle();
setInterval(runCycle, INTERVAL_MS);
