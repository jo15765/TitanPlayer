-- ============================================================================
-- Olympus-IPTV Cloud Sync Schema v2 (PostgreSQL 14+ - Security Hardened)
-- Includes:
--   1) Zero-Trust Device Token Hashes + 6-Digit Pairing Codes
--   2) Real-Time LISTEN/NOTIFY Triggers (olympus_sync)
--   3) Automatic Revision History / Undo Snapshots (last 5 revisions per device)
--   4) Cross-Device Watch History, Remote DVR & Program Reminders
--   5) Multi-TV Profile Cloning & Shared Household Profiles
--   6) Centralized Ingestion Cloud Catalog (Automated 30m Xtream Worker Sync)
--   7) End-User Error & Crash Logs Uploaded from Devices
-- ============================================================================

-- 1. User Accounts
CREATE TABLE IF NOT EXISTS accounts (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email           TEXT NOT NULL UNIQUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_accounts_email_lower CHECK (email = LOWER(TRIM(email)))
);

-- 2. Registered Devices with SHA-256 Token Auth & 6-Digit TV Pairing Codes
CREATE TABLE IF NOT EXISTS devices (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id          UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code         TEXT NOT NULL,
    device_name         TEXT NOT NULL DEFAULT '',
    platform            TEXT NOT NULL DEFAULT 'android',
    token_hash          TEXT,
    pairing_code        TEXT,
    pairing_expires_at  TIMESTAMPTZ,
    shared_mode         BOOLEAN NOT NULL DEFAULT FALSE,
    last_seen_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (account_id, device_code)
);

ALTER TABLE devices ADD COLUMN IF NOT EXISTS token_hash TEXT;
ALTER TABLE devices ADD COLUMN IF NOT EXISTS pairing_code TEXT;
ALTER TABLE devices ADD COLUMN IF NOT EXISTS pairing_expires_at TIMESTAMPTZ;
ALTER TABLE devices ADD COLUMN IF NOT EXISTS shared_mode BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX IF NOT EXISTS idx_devices_account ON devices(account_id);
CREATE INDEX IF NOT EXISTS idx_devices_pairing ON devices(pairing_code) WHERE pairing_code IS NOT NULL;

-- 3. Lineup Configuration
CREATE TABLE IF NOT EXISTS lineup_configs (
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL,
    revision        BIGINT NOT NULL DEFAULT 0,
    config          JSONB NOT NULL DEFAULT '{}'::jsonb,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, device_code),
    CONSTRAINT chk_lineup_config_object CHECK (jsonb_typeof(config) = 'object')
);

-- 4. Automatic Lineup Revision History (Keeps last 5 snapshots per device for 1-click Undo)
CREATE TABLE IF NOT EXISTS lineup_history (
    id              BIGSERIAL PRIMARY KEY,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL,
    revision        BIGINT NOT NULL,
    config          JSONB NOT NULL,
    saved_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_lineup_history_lookup
    ON lineup_history(account_id, device_code, saved_at DESC);

CREATE OR REPLACE FUNCTION archive_lineup_snapshot() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.revision IS DISTINCT FROM NEW.revision THEN
        INSERT INTO lineup_history (account_id, device_code, revision, config, saved_at)
        VALUES (OLD.account_id, OLD.device_code, OLD.revision, OLD.config, NOW());

        DELETE FROM lineup_history
        WHERE id IN (
            SELECT id FROM lineup_history
            WHERE account_id = OLD.account_id AND device_code = OLD.device_code
            ORDER BY saved_at DESC
            OFFSET 5
        );
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_lineup_archive ON lineup_configs;
CREATE TRIGGER trg_lineup_archive
    BEFORE UPDATE ON lineup_configs
    FOR EACH ROW EXECUTE FUNCTION archive_lineup_snapshot();

-- 5. Ordered Favorites & Custom Labels
CREATE TABLE IF NOT EXISTS favorites (
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL DEFAULT '__shared__',
    revision        BIGINT NOT NULL DEFAULT 0,
    ids             JSONB NOT NULL DEFAULT '[]'::jsonb,
    removed         JSONB NOT NULL DEFAULT '[]'::jsonb,
    labels          JSONB NOT NULL DEFAULT '{}'::jsonb,
    logos           JSONB NOT NULL DEFAULT '{}'::jsonb,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, device_code),
    CONSTRAINT chk_favorites_ids_array CHECK (jsonb_typeof(ids) = 'array'),
    CONSTRAINT chk_favorites_removed_array CHECK (jsonb_typeof(removed) = 'array')
);

-- 6. Cross-Device Continue Watching & Watch History
CREATE TABLE IF NOT EXISTS watch_history (
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    channel_id      TEXT NOT NULL,
    series_id       TEXT,
    season          INTEGER,
    name            TEXT NOT NULL,
    section         TEXT NOT NULL DEFAULT 'live',
    position_ms     BIGINT NOT NULL DEFAULT 0,
    duration_ms     BIGINT NOT NULL DEFAULT 0,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, channel_id)
);

CREATE INDEX IF NOT EXISTS idx_watch_history_recent
    ON watch_history(account_id, updated_at DESC);

-- 7. Remote DVR Scheduled Recordings & SMB Settings
CREATE TABLE IF NOT EXISTS recording_books (
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL,
    revision        BIGINT NOT NULL DEFAULT 0,
    book            JSONB NOT NULL DEFAULT '{}'::jsonb,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, device_code),
    CONSTRAINT chk_recording_book_object CHECK (jsonb_typeof(book) = 'object')
);

-- 8. Remote Program Reminders
CREATE TABLE IF NOT EXISTS reminders (
    id              TEXT NOT NULL,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL,
    channel_id      TEXT NOT NULL,
    channel_number  INTEGER NOT NULL DEFAULT 0,
    channel_name    TEXT NOT NULL DEFAULT '',
    title           TEXT NOT NULL DEFAULT '',
    start_millis    BIGINT NOT NULL,
    lead_minutes    INTEGER NOT NULL DEFAULT 15,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, device_code, id)
);

CREATE INDEX IF NOT EXISTS idx_reminders_upcoming
    ON reminders(account_id, device_code, start_millis);

-- 9. Lightweight Catalog Summary Snapshot
CREATE TABLE IF NOT EXISTS catalog_snapshots (
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL,
    library_stamp   BIGINT NOT NULL DEFAULT 0,
    channel_count   INTEGER NOT NULL DEFAULT 0,
    groups          JSONB NOT NULL DEFAULT '[]'::jsonb,
    countries       JSONB NOT NULL DEFAULT '[]'::jsonb,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, device_code),
    CONSTRAINT chk_snapshot_groups_array CHECK (jsonb_typeof(groups) = 'array'),
    CONSTRAINT chk_snapshot_countries_array CHECK (jsonb_typeof(countries) = 'array')
);

-- 10. Real-Time Push Notification Trigger (LISTEN / NOTIFY)
CREATE OR REPLACE FUNCTION notify_lineup_change() RETURNS TRIGGER AS $$
BEGIN
    PERFORM pg_notify(
        'olympus_sync',
        json_build_object(
            'table', TG_TABLE_NAME,
            'account_id', NEW.account_id,
            'device_code', NEW.device_code,
            'revision', COALESCE(NEW.revision, 0)
        )::text
    );
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_lineup_notify ON lineup_configs;
CREATE TRIGGER trg_lineup_notify
    AFTER INSERT OR UPDATE ON lineup_configs
    FOR EACH ROW EXECUTE FUNCTION notify_lineup_change();

DROP TRIGGER IF EXISTS trg_favorites_notify ON favorites;
CREATE TRIGGER trg_favorites_notify
    AFTER INSERT OR UPDATE ON favorites
    FOR EACH ROW EXECUTE FUNCTION notify_lineup_change();

DROP TRIGGER IF EXISTS trg_recordings_notify ON recording_books;
CREATE TRIGGER trg_recordings_notify
    AFTER INSERT OR UPDATE ON recording_books
    FOR EACH ROW EXECUTE FUNCTION notify_lineup_change();

-- 11. Provider login saved from the web dashboard and pulled by the device
CREATE TABLE IF NOT EXISTS provider_logins (
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL,
    revision        BIGINT NOT NULL DEFAULT 0,
    login           JSONB NOT NULL DEFAULT '{}'::jsonb,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, device_code),
    CONSTRAINT chk_provider_login_object CHECK (jsonb_typeof(login) = 'object')
);

CREATE INDEX IF NOT EXISTS idx_provider_logins_device ON provider_logins(device_code);

DROP TRIGGER IF EXISTS trg_provider_login_notify ON provider_logins;
CREATE TRIGGER trg_provider_login_notify
    AFTER INSERT OR UPDATE ON provider_logins
    FOR EACH ROW EXECUTE FUNCTION notify_lineup_change();

-- 12. Centralized Ingestion Cloud Catalog (Automated 30m Xtream Worker Sync)
CREATE TABLE IF NOT EXISTS cloud_categories (
    id              TEXT NOT NULL,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL DEFAULT '__shared__',
    name            TEXT NOT NULL,
    kind            TEXT NOT NULL DEFAULT 'live',
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, device_code, kind, id)
);

CREATE TABLE IF NOT EXISTS cloud_channels (
    id              TEXT NOT NULL,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL DEFAULT '__shared__',
    name            TEXT NOT NULL,
    stream_url      TEXT NOT NULL,
    logo_url        TEXT,
    group_title     TEXT,
    category_id     TEXT,
    kind            TEXT NOT NULL DEFAULT 'live',
    series_id       TEXT,
    season          INTEGER,
    epg_channel_id  TEXT,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, device_code, kind, id)
);

CREATE INDEX IF NOT EXISTS idx_cloud_channels_kind ON cloud_channels(account_id, device_code, kind);

CREATE TABLE IF NOT EXISTS cloud_epg (
    id              BIGSERIAL PRIMARY KEY,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL DEFAULT '__shared__',
    channel_id      TEXT NOT NULL,
    title           TEXT NOT NULL,
    start_millis    BIGINT NOT NULL,
    end_millis      BIGINT NOT NULL,
    description     TEXT,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_cloud_epg_window ON cloud_epg(account_id, device_code, channel_id, start_millis);

CREATE TABLE IF NOT EXISTS cloud_sync_logs (
    id              BIGSERIAL PRIMARY KEY,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_code     TEXT NOT NULL,
    status          TEXT NOT NULL,
    live_count      INTEGER NOT NULL DEFAULT 0,
    vod_count       INTEGER NOT NULL DEFAULT 0,
    series_count    INTEGER NOT NULL DEFAULT 0,
    duration_ms     BIGINT NOT NULL DEFAULT 0,
    detail          TEXT,
    ran_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 13. End-User Error & Crash Logs Uploaded from Devices
CREATE TABLE IF NOT EXISTS error_logs (
    id              BIGSERIAL PRIMARY KEY,
    account_id      UUID REFERENCES accounts(id) ON DELETE SET NULL,
    device_code     TEXT NOT NULL DEFAULT '__shared__',
    platform        TEXT NOT NULL DEFAULT 'android',
    tag             TEXT NOT NULL DEFAULT 'ERROR',
    message         TEXT NOT NULL,
    stack_trace     TEXT,
    app_version     TEXT,
    detail          TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_error_logs_created ON error_logs(created_at DESC);

-- ============================================================================
-- TitanPlayer web dashboard + Android TV sync (additive).
-- These objects sit beside the Olympus device API. Conflicting Olympus tables
-- (provider_sources, cloud_channels, favorites, cloud_sync_logs) are not reused.
-- ============================================================================

ALTER TABLE accounts ADD COLUMN IF NOT EXISTS username TEXT;
ALTER TABLE accounts ADD COLUMN IF NOT EXISTS password_hash TEXT;
ALTER TABLE accounts ADD COLUMN IF NOT EXISTS revision BIGINT NOT NULL DEFAULT 1;

DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint WHERE conname = 'chk_accounts_username_lower'
  ) THEN
    ALTER TABLE accounts
      ADD CONSTRAINT chk_accounts_username_lower
      CHECK (username IS NULL OR username = LOWER(TRIM(username)));
  END IF;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS idx_accounts_username
  ON accounts (username) WHERE username IS NOT NULL;

ALTER TABLE devices ADD COLUMN IF NOT EXISTS last_revision BIGINT NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS web_sessions (
    token_hash      TEXT PRIMARY KEY,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    user_agent      TEXT NOT NULL DEFAULT '',
    expires_at      TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_web_sessions_account ON web_sessions(account_id);
CREATE INDEX IF NOT EXISTS idx_web_sessions_expires ON web_sessions(expires_at);

CREATE TABLE IF NOT EXISTS titan_sources (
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

CREATE INDEX IF NOT EXISTS idx_titan_sources_account ON titan_sources(account_id, sort_order);

CREATE TABLE IF NOT EXISTS titan_categories (
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    source_id       TEXT NOT NULL REFERENCES titan_sources(id) ON DELETE CASCADE,
    kind            TEXT NOT NULL CHECK (kind IN ('live', 'movie', 'series')),
    category_id     TEXT NOT NULL,
    name            TEXT NOT NULL,
    item_count      INTEGER NOT NULL DEFAULT 0,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, source_id, kind, category_id)
);

CREATE INDEX IF NOT EXISTS idx_titan_categories_acct_kind ON titan_categories(account_id, kind);

CREATE TABLE IF NOT EXISTS titan_channels (
    account_id          UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    source_id           TEXT NOT NULL REFERENCES titan_sources(id) ON DELETE CASCADE,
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

CREATE INDEX IF NOT EXISTS idx_titan_channels_acct_kind_group
    ON titan_channels(account_id, kind, group_name);
CREATE INDEX IF NOT EXISTS idx_titan_channels_source ON titan_channels(source_id);
CREATE INDEX IF NOT EXISTS idx_titan_channels_name_fts
    ON titan_channels USING gin (to_tsvector('simple', name));

CREATE TABLE IF NOT EXISTS user_settings (
    account_id          UUID PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE,
    network_caching_ms  INTEGER NOT NULL DEFAULT 1000,
    hardware_decoding   BOOLEAN NOT NULL DEFAULT TRUE,
    open_last_channel   BOOLEAN NOT NULL DEFAULT FALSE,
    user_agent          TEXT NOT NULL DEFAULT 'TitanPlayer/1.0',
    revision            BIGINT NOT NULL DEFAULT 1,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS titan_favorites (
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    channel_key     TEXT NOT NULL,
    added_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (account_id, channel_key)
);

CREATE INDEX IF NOT EXISTS idx_titan_favorites_account ON titan_favorites(account_id, added_at DESC);

CREATE TABLE IF NOT EXISTS titan_sync_logs (
    id              BIGSERIAL PRIMARY KEY,
    account_id      UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    source_id       TEXT REFERENCES titan_sources(id) ON DELETE SET NULL,
    status          TEXT NOT NULL,
    live_count      INTEGER NOT NULL DEFAULT 0,
    movie_count     INTEGER NOT NULL DEFAULT 0,
    series_count    INTEGER NOT NULL DEFAULT 0,
    duration_ms     BIGINT NOT NULL DEFAULT 0,
    detail          TEXT,
    ran_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_titan_sync_logs_account ON titan_sync_logs(account_id, ran_at DESC);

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

DROP TRIGGER IF EXISTS trg_titan_sources_sync ON titan_sources;
CREATE TRIGGER trg_titan_sources_sync
    AFTER INSERT OR UPDATE OR DELETE ON titan_sources
    FOR EACH ROW EXECUTE FUNCTION notify_titan_sync();

DROP TRIGGER IF EXISTS trg_user_settings_sync ON user_settings;
CREATE TRIGGER trg_user_settings_sync
    AFTER INSERT OR UPDATE ON user_settings
    FOR EACH ROW EXECUTE FUNCTION notify_titan_sync();

DROP TRIGGER IF EXISTS trg_titan_favorites_sync ON titan_favorites;
CREATE TRIGGER trg_titan_favorites_sync
    AFTER INSERT OR DELETE ON titan_favorites
    FOR EACH ROW EXECUTE FUNCTION notify_titan_sync();

-- Columns the catalog queries expect. The worker used to add these lazily.
ALTER TABLE cloud_channels ADD COLUMN IF NOT EXISTS is_event_slot BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE cloud_channels ADD COLUMN IF NOT EXISTS event_start_ms BIGINT NOT NULL DEFAULT 0;
ALTER TABLE cloud_channels ADD COLUMN IF NOT EXISTS event_end_ms BIGINT NOT NULL DEFAULT 0;
ALTER TABLE cloud_channels ADD COLUMN IF NOT EXISTS source_id TEXT NOT NULL DEFAULT 'primary';
ALTER TABLE cloud_channels ADD COLUMN IF NOT EXISTS tv_archive BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE cloud_channels ADD COLUMN IF NOT EXISTS tv_archive_duration INTEGER NOT NULL DEFAULT 0;
ALTER TABLE cloud_sync_logs ADD COLUMN IF NOT EXISTS detail TEXT;
ALTER TABLE error_logs ADD COLUMN IF NOT EXISTS detail TEXT;
