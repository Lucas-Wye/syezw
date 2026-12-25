# Syezw Android and backend overview

Android stores records in Room and diary images in shared storage. Users start uploads and
downloads from Settings. The Rust service uses Actix Web and a SQLx connection pool to store
records and encrypted image frames in SQLite. The diary detail screen can also fetch a missing
image independently.

## What sync covers

The [Room database](../app/src/main/java/org/syezw/data/AppDatabase.kt) is named
`syezw_database` and uses schema version 6. The [backend schema](../backend/sql/schema.sql)
defines the corresponding SQLite tables.

| Data | Room table | Backend table | Sync identity | Encrypted JSON fields |
| --- | --- | --- | --- | --- |
| Diary entries | `diary_list` | `diary_sync` | `uuid` | Content, tags, location, image file names |
| Tasks | `todo_list` | `todo_sync` | `uuid` | Task name |
| Period records | `period_records` | `period_sync` | `startDate` | Notes |
| Product offers | `product_offers` | `product_sync` | Local `uuid` maps to server `id` | Merchant, price, discount, quantity, unit, notes |

The fifth Room table, `gps_locations`, stays local. DataStore holds preferences, trade record
state and sync logs. Remote sync excludes these values and the Love screen background.
Local import and export are separate operations. Settings also provides a check for unused
diary images in `Download/syezw_diary_images/`.

### What the server can read

Android [derives the AES-128 key](../app/src/main/java/org/syezw/sync/Crypto.kt) from the
MD5 digest of the UTF-8 passphrase. Each record payload uses AES-GCM with a random 12-byte IV
and a 16-byte tag. SQLite stores the Base64 IV and encrypted payload in `payload_iv` and
`payload_data`. The HTTP service stores and returns ciphertext. Devices need the same
passphrase to read each other's data.

Identifiers, timestamps, authors, task status and period dates remain readable. Product names,
discounts and notes also appear in plaintext columns, even though the encrypted product payload
includes discounts and notes. Image references expose file names, diary UUIDs, hashes and
update times. Image metadata exposes file sizes and upload progress.

## Record sync

All endpoints use POST. The [Android sync controller](../app/src/main/java/org/syezw/model/SettingsViewModel.kt)
requires a base URL, API key and AES passphrase. It sends the API key in `X-API-Key`.

1. **Upload.** Android requests `/sync/meta` and compares each record's identity and
   `updatedAt` with the server metadata. It encrypts missing or strictly newer records
   and sends them by record type to `/sync/upload`. The `images` array must be empty.
   Android targets 512 KiB per batch of serialized items. A single large record can exceed
   that target. Image uploads and reference updates follow the record batches.
2. **Download.** Android sends local identities and timestamps to `/sync/download`.
   The server returns missing or strictly newer records. Android decrypts and merges them
   into Room, then synchronizes image files separately.

Equal timestamps do not trigger a record transfer. Sync uses upserts and has no deletion
markers. Deleting a local record does not delete its remote copy. A later download can
restore it. Record batches and image transfers commit independently, so an interrupted
sync may leave some records already saved.

## Diary image sync

The [Android transfer code](../app/src/main/java/org/syezw/sync/ImageUploadBody.kt) and
[backend handlers](../backend/src/parts.rs) use the SHA-256 digest of the complete plaintext
file as its identity. Multiple diary references can share one stored image.

| Table | Key | Contents |
| --- | --- | --- |
| `diary_images` | `hash` | Plaintext byte counts for total `size` and contiguous bytes `received` |
| `diary_image_parts` | `(hash, position)` | One encrypted binary `frame` at a plaintext byte offset |
| `diary_image_refs` | `(diary_uuid, file_name)` | Image hash and `updated_at` |

### Batch and frame format

**Each upload request body and download response body is limited to 30 MiB
(31,457,280 bytes), including frame overhead.** Android packs up to 1,024 frames into a
batch. Small files can share a batch and a single file can span many batches. Both ends
process frames incrementally.

Each frame holds up to 512 KiB of file data. Only the last frame of a file may be shorter.
The 108 bytes of overhead count toward the batch limit.

| Byte offset | Length | Field |
| --- | --- | --- |
| 0 | 64 | Lowercase ASCII hex SHA-256 of the complete file |
| 64 | 8 | Plaintext file size, big-endian |
| 72 | 8 | Plaintext offset, big-endian, aligned to 512 KiB |
| 80 | 12 | Random AES-GCM IV |
| 92 | Up to 524,288 | Ciphertext for the next portion of the file |
| After ciphertext | 16 | AES-GCM authentication tag |

Android authenticates the first 80 bytes as additional authenticated data for each frame.
The server can validate frame boundaries and ordering without the passphrase.

### Upload and resume

1. `/images/hashes` returns an `offsets` map from hash to committed plaintext bytes.
   An empty image table returns an empty map.
2. Android scans diary files, hashes them incrementally and deduplicates by content. It
   skips complete hashes and starts partial uploads at the returned offset. Missing local
   files are skipped. An empty file causes an upload error.
3. `/images/upload` accepts consecutive frames as `application/octet-stream`. SQLite
   commits each complete frame and its new offset in one transaction. Repeated committed
   positions are idempotent. A gap returns HTTP 409. After interruption, the next sync
   reads the committed offsets again.
4. Android sends reference batches to `/images/refs/upsert`, including references to
   previously uploaded files. The server accepts a reference only when `received = size`.

### Download and resume

1. `/images/refs` lists references to complete images and their plaintext sizes. Full sync
   compares local file sizes and hashes. Diary detail filters the same list by diary UUID
   and file name. Android groups missing files by hash.
2. Android checks the private cache file `<hash>.part` and discards any incomplete frame
   at its end. It sends an ordered JSON array of `{hash, size, offset}` descriptors to
   `/images/fetch`. The response streams binary frames in the requested order.
3. Android checks each header and authenticates each frame before appending plaintext to
   the cache file. If the transfer stops, the next sync can reuse complete frames while
   the cache remains available. Clearing the cache causes a fresh download.
4. Android verifies the complete SHA-256 before publishing the file under
   `Download/syezw_diary_images/`. New files use MediaStore's pending flag. Replacements
   use a temporary file and rename. The cache file is removed after publication.

## Deployment and diagnostics

Deploy the Android client and backend together. Start the service with a fresh SQLite
database for this schema. [Startup](../backend/src/main.rs) creates missing tables and
indexes. It does not rebuild existing tables. Keep a backup before replacing a database.

| Backend setting | Behavior |
| --- | --- |
| `BIND_ADDR` | Defaults to `0.0.0.0:8080` |
| `DATABASE_URL` | Defaults to `sqlite://syezw.db` |
| `API_KEY` | Set a nonempty key to enforce the `X-API-Key` check |

The service reads environment variables and loads a local `.env` when present. Use HTTPS
for remote connections. Configure the reverse proxy to accept at least 30 MiB for image
uploads. The Actix JSON extractor has a separate 50 MiB limit.

Settings tracks upload and download cooldowns separately. Each direction has a 30-second
interval after success. A failed attempt allows an immediate retry. The backend shares
a rate limit across routes with a burst of 10 requests and one additional request every
two seconds. The client's `executeSync` helper retries HTTP 429 up to three times for
record upload batches and image operations.

Settings shows progress and lets users export sync logs to Downloads. The backend logs
HTTP requests. For offline inspection, [decrypt_db](../backend/src/bin/decrypt_db.rs)
uses the passphrase to export a plaintext SQLite database and verified image files.
Protect these decrypted outputs.

## Verification

Run from the repository root.

```sh
./gradlew assembleDebug testDebugUnitTest
(cd backend && cargo test)
```

- [Android image tests](../app/src/test/java/org/syezw/sync/ImageUploadBodyTest.kt)
  cover mixed batches with an 80 MiB file, interrupted downloads and tampered ciphertext.
- [Backend integration tests](../backend/tests/sync_tests.rs) use isolated in-memory
  SQLite databases. They cover record sync, an empty image table, interrupted and repeated
  uploads, reference visibility, ordered downloads and size limits.
- On Android, verify both full sync and diary detail downloads. Interrupt a large transfer,
  retry it and compare the saved file's SHA-256 with the original. Check that an incomplete
  download never replaces a previously saved image.
