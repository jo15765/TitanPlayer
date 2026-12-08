-- ============================================================================
-- TitanPlayer PostgreSQL Intermediary & Cloud Sync Schema v1 (PostgreSQL 14+)
-- Inspired by OlympusIPTV Cloud Architecture
--
-- Features:
--   1) Web Dashboard User Accounts (Email + Username + scrypt Password Hash)
--   2) Session Tokens for React Web Dashboard
--   3) TV Devices linked by Email (iMPlayer-style auto-push)
--   4) Provider Sources (Xtream / M3U / Stalker) managed in Web Dashboard
--   5) Centralized Pre-Processed Cloud Catalog (cloud_categories, cloud_channels)
--      with GIN full-text index & delta-digest syncing
--   6) Cloud Settings & Favorites synced 2-way with TV
--   7) Real-Time PostgreSQL LISTEN/NOTIFY Triggers (titan_sync) for instant push
--   8) Sync Audit Logs (cloud_sync_logs)
-- ============================================================================

-- PostgreSQL 13+ provides gen_random_uuid() natively (no pgcrypto extension needed).

-- 1. User Accounts (Register / Login on React Web Dashboard)
CREATE TABLE IF NOT EXISTS accounts (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email           TEXT NOT NULL UNIQUE,
    username        TEXT NOT NULL UNIQUE,
    password_hash   TEXT NOT NULL,
    revision        BIGINT NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_accounts_email_lower CHECK (email = LOWER(TRIM(email))),
    CONSTRAINT chk_accounts_username_lower CHECK (username = LOWER(TRIM(username)))
);

-- 2. Web Dashboard Auth Sessions
CREATE TABLE IF NOT EXISTS web_sessions (
    token_hash      TEXT PRIMARY KEY,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    user_agent      TEXT NOT NULL DEFAULT '',
    expires_at      TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_web_sessions_account ON web_sessions(account_id);
CREATE INDEX IF NOT EXISTS idx_web_sessions_expires ON web_sessions(expires_at);

-- 3. Linked Android TV Devices (Linked by entering Email in TitanPlayer Settings)
CREATE TABLE IF NOT EXISTS devices (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL,
    device_name     TEXT NOT NULL DEFAULT 'Android TV',
    platform        TEXT NOT NULL DEFAULT 'android-tv',
    last_revision   BIGINT NOT NULL DEFAULT 0,
    last_seen_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (account_id, device_code)
);

CREATE INDEX IF NOT EXISTS idx_devices_account ON devices(account_id);

-- 4. Provider Sources (Xtream / M3U / Stalker configured via Web Dashboard)
CREATE TABLE IF NOT EXISTS provider_sources (
    id              TEXT PRIMARY KEY,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    name            TEXT NOT NULL,
    kind            TEXT NOT NULL CHECK (kind IN ('Xtream', 'M3uUrl', 'Stalker')),
    server          TEXT NOT NULL,
    username        TEXT NOT NULL DEFAULT '',
    password        TEXT NOT NULL DEFAULT '',
    mac             TEXT NOT NULL DEFAULT '',
    epg_url         TEXT NOT NULL DEFAULT '',
    referer         TEXT NOT NULL DEFAULT '',
    enabled         BOOLEAN NOT NULL DEFAULT TRUE,
    sync_digest     TEXT NOT NULL DEFAULT '',
    last_synced_at  TIMESTAMPTZ,
    last_error      TEXT,
    sort_order      INTEGER NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_provider_sources_account ON provider_sources(account_id, sort_order);

-- 5. Centralized Pre-Processed Cloud Categories
CREATE TABLE IF NOT EXISTS cloud_categories (
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    source_id       TEXT NOT NULL REFERENCES provider_sources(id) ON DELETE CASCADE,
    kind            TEXT NOT NULL CHECK (kind IN ('live', 'movie', 'series')),
    category_id     TEXT NOT NULL,
    name            TEXT NOT NULL,
    item_count      INTEGER NOT NULL DEFAULT 0,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, source_id, kind, category_id)
);

CREATE INDEX IF NOT EXISTS idx_cloud_categories_acct_kind ON cloud_categories(account_id, kind);

-- 6. Centralized Pre-Processed Cloud Catalog (Live Channels, Movies, Series)
CREATE TABLE IF NOT EXISTS cloud_channels (
    account_id          UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    source_id           TEXT NOT NULL REFERENCES provider_sources(id) ON DELETE CASCADE,
    kind                TEXT NOT NULL CHECK (kind IN ('live', 'movie', 'series')),
    item_key            TEXT NOT NULL,
    provider_id         TEXT NOT NULL DEFAULT '',
    name                TEXT NOT NULL,
    group_name          TEXT NOT NULL DEFAULT 'Uncategorized',
    country             TEXT,
    logo_url            TEXT,
    stream_url          TEXT NOT NULL DEFAULT '',
    epg_id              TEXT,
    channel_num         INTEGER NOT NULL DEFAULT 0,
    provider_stream_id  INTEGER,
    stalker_cmd         TEXT,
    plot                TEXT NOT NULL DEFAULT '',
    release_year        TEXT,
    rating              TEXT,
    catchup             BOOLEAN NOT NULL DEFAULT FALSE,
    catchup_days        INTEGER NOT NULL DEFAULT 0,
    catchup_mode        TEXT NOT NULL DEFAULT '',
    catchup_template    TEXT NOT NULL DEFAULT '',
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, kind, item_key)
);

CREATE INDEX IF NOT EXISTS idx_cloud_channels_acct_kind_group
    ON cloud_channels(account_id, kind, group_name);
CREATE INDEX IF NOT EXISTS idx_cloud_channels_source
    ON cloud_channels(source_id);
CREATE INDEX IF NOT EXISTS idx_cloud_channels_name_fts
    ON cloud_channels USING gin (to_tsvector('simple', name));

-- 7. Synced App Settings (Pushed to TitanPlayer TV App)
CREATE TABLE IF NOT EXISTS user_settings (
    account_id          UUID PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE,
    network_caching_ms  INTEGER NOT NULL DEFAULT 1000,
    hardware_decoding   BOOLEAN NOT NULL DEFAULT TRUE,
    open_last_channel   BOOLEAN NOT NULL DEFAULT FALSE,
    user_agent          TEXT NOT NULL DEFAULT 'TitanPlayer/1.0',
    revision            BIGINT NOT NULL DEFAULT 1,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 8. Synced Favorites (2-Way Sync between Web Dashboard & TV App)
CREATE TABLE IF NOT EXISTS favorites (
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    channel_key     TEXT NOT NULL,
    added_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, channel_key)
);

CREATE INDEX IF NOT EXISTS idx_favorites_account ON favorites(account_id, added_at DESC);

-- 9. Intermediary Sync Logs (Visible in Web Dashboard)
CREATE TABLE IF NOT EXISTS cloud_sync_logs (
    id              BIGSERIAL PRIMARY KEY,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    source_id       TEXT REFERENCES provider_sources(id) ON DELETE SET NULL,
    status          TEXT NOT NULL,
    live_count      INTEGER NOT NULL DEFAULT 0,
    movie_count     INTEGER NOT NULL DEFAULT 0,
    series_count    INTEGER NOT NULL DEFAULT 0,
    duration_ms     BIGINT NOT NULL DEFAULT 0,
    detail          TEXT,
    ran_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_cloud_sync_logs_account ON cloud_sync_logs(account_id, ran_at DESC);

-- 10. Real-Time Push Trigger (LISTEN / NOTIFY on channel 'titan_sync')
CREATE OR REPLACE FUNCTION notify_titan_sync() RETURNS TRIGGER AS $$
DECLARE
    target_account UUID;
    rev BIGINT;
BEGIN
    target_account := COALESCE(NEW.account_id, OLD.account_id);
    UPDATE accounts
       SET revision = revision + 1,
           updated_at = NOW()
     WHERE id = target_account
     RETURNING revision INTO rev;

    PERFORM pg_notify(
        'titan_sync',
        json_build_object(
            'table', TG_TABLE_NAME,
            'account_id', target_account,
            'revision', COALESCE(rev, 1)
        )::text
    );
    RETURN COALESCE(NEW, OLD);
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_provider_sources_sync ON provider_sources;
CREATE TRIGGER trg_provider_sources_sync
    AFTER INSERT OR UPDATE OR DELETE ON provider_sources
    FOR EACH ROW EXECUTE FUNCTION notify_titan_sync();

DROP TRIGGER IF EXISTS trg_user_settings_sync ON user_settings;
CREATE TRIGGER trg_user_settings_sync
    AFTER INSERT OR UPDATE ON user_settings
    FOR EACH ROW EXECUTE FUNCTION notify_titan_sync();

DROP TRIGGER IF EXISTS trg_favorites_sync ON favorites;
CREATE TRIGGER trg_favorites_sync
    AFTER INSERT OR DELETE ON favorites
    FOR EACH ROW EXECUTE FUNCTION notify_titan_sync();
