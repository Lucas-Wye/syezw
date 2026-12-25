CREATE TABLE IF NOT EXISTS diary_sync (
    uuid TEXT PRIMARY KEY,
    author TEXT NOT NULL,
    timestamp BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    payload_iv TEXT NOT NULL,
    payload_data TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS todo_sync (
    uuid TEXT PRIMARY KEY,
    author TEXT NOT NULL,
    is_completed BOOLEAN NOT NULL,
    created_at BIGINT NOT NULL,
    completed_at BIGINT NULL,
    updated_at BIGINT NOT NULL,
    payload_iv TEXT NOT NULL,
    payload_data TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS period_sync (
    start_date DATE PRIMARY KEY,
    end_date DATE NOT NULL,
    updated_at BIGINT NOT NULL,
    payload_iv TEXT NOT NULL,
    payload_data TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS product_sync (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    timestamp BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    discount REAL NOT NULL DEFAULT 1.0,
    notes TEXT NOT NULL DEFAULT '',
    payload_iv TEXT NOT NULL,
    payload_data TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS diary_images (
    hash TEXT PRIMARY KEY,
    size INTEGER NOT NULL CHECK(size > 0),
    received INTEGER NOT NULL CHECK(received BETWEEN 0 AND size)
);

CREATE TABLE IF NOT EXISTS diary_image_parts (
    hash TEXT NOT NULL REFERENCES diary_images(hash) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    frame BLOB NOT NULL,
    PRIMARY KEY(hash, position)
);

CREATE TABLE IF NOT EXISTS diary_image_refs (
    diary_uuid TEXT NOT NULL,
    file_name TEXT NOT NULL,
    hash TEXT NOT NULL,
    updated_at BIGINT NOT NULL,
    PRIMARY KEY (diary_uuid, file_name)
);

CREATE INDEX IF NOT EXISTS idx_diary_image_refs_hash ON diary_image_refs(hash);
