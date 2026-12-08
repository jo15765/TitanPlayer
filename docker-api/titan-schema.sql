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
