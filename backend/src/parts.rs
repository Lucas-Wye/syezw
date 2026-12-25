use crate::{check_api_key, AppState};
use actix_web::{
    error::{ErrorBadRequest, ErrorInternalServerError as db},
    web, HttpRequest, HttpResponse, Result,
};
use futures_util::{stream, StreamExt};
use serde::Deserialize;

const LIMIT: usize = 30 * 1024 * 1024;
const BLOCK: i64 = 512 * 1024;
// SHA-256 hex, big-endian size and offset, IV, AES-GCM tag.
const HEADER: usize = 80;
const OVERHEAD: usize = HEADER + 12 + 16;

#[derive(Deserialize)]
pub struct Part {
    hash: String,
    size: i64,
    offset: i64,
}

impl Part {
    fn length(&self) -> Result<usize> {
        if self.hash.len() != 64
            || !self.hash.bytes().all(|b| b.is_ascii_hexdigit())
            || self.offset < 0
            || self.offset >= self.size
            || self.offset % BLOCK != 0
        {
            return Err(ErrorBadRequest("invalid image part"));
        }
        Ok(OVERHEAD + (self.size - self.offset).min(BLOCK) as usize)
    }

    fn parse(header: &[u8]) -> Result<Self> {
        Ok(Self {
            hash: std::str::from_utf8(&header[..64])
                .map_err(ErrorBadRequest)?
                .into(),
            size: i64::from_be_bytes(header[64..72].try_into().unwrap()),
            offset: i64::from_be_bytes(header[72..80].try_into().unwrap()),
        })
    }
}

// Commit each complete frame so a disconnected client can resume at received.
async fn save(pool: &sqlx::SqlitePool, part: Part, frame: &[u8]) -> Result<()> {
    let mut tx = pool.begin().await.map_err(db)?;
    sqlx::query("INSERT OR IGNORE INTO diary_images(hash,size,received) VALUES(?,?,0)")
        .bind(&part.hash)
        .bind(part.size)
        .execute(&mut *tx)
        .await
        .map_err(db)?;
    let end = part.offset + (frame.len() - OVERHEAD) as i64;
    let changed =
        sqlx::query("UPDATE diary_images SET received=? WHERE hash=? AND size=? AND received=?")
            .bind(end)
            .bind(&part.hash)
            .bind(part.size)
            .bind(part.offset)
            .execute(&mut *tx)
            .await
            .map_err(db)?
            .rows_affected();
    if changed == 1 {
        sqlx::query("INSERT INTO diary_image_parts(hash,position,frame) VALUES(?,?,?)")
            .bind(&part.hash)
            .bind(part.offset)
            .bind(frame)
            .execute(&mut *tx)
            .await
            .map_err(db)?;
    } else if sqlx::query("SELECT 1 FROM diary_images WHERE hash=? AND size=? AND received>=?")
        .bind(&part.hash)
        .bind(part.size)
        .bind(end)
        .fetch_optional(&mut *tx)
        .await
        .map_err(db)?
        .is_none()
    {
        return Err(actix_web::error::ErrorConflict("missing preceding part"));
    }
    tx.commit().await.map_err(db)?;
    Ok(())
}

pub async fn image_upload(
    state: web::Data<AppState>,
    req: HttpRequest,
    mut body: web::Payload,
) -> Result<HttpResponse> {
    if let Some(r) = check_api_key(&req, &state) {
        return Ok(r);
    }
    if req
        .headers()
        .get("content-length")
        .and_then(|h| h.to_str().ok()?.parse::<u64>().ok())
        .is_some_and(|n| n > LIMIT as u64)
    {
        return Ok(HttpResponse::PayloadTooLarge().finish());
    }
    let mut buffer = web::BytesMut::new();
    let mut total = 0;
    while let Some(chunk) = body.next().await {
        let bytes = chunk?;
        total += bytes.len();
        if total > LIMIT {
            return Ok(HttpResponse::PayloadTooLarge().finish());
        }
        buffer.extend_from_slice(&bytes);
        while buffer.len() >= HEADER {
            let part = Part::parse(&buffer)?;
            let len = part.length()?;
            if buffer.len() < len {
                break;
            }
            save(&state.pool, part, &buffer.split_to(len)).await?;
        }
    }
    if total == 0 || !buffer.is_empty() {
        return Err(ErrorBadRequest("truncated image"));
    }
    Ok(HttpResponse::Ok().finish())
}

pub async fn image_fetch(
    state: web::Data<AppState>,
    req: HttpRequest,
    parts: web::Json<Vec<Part>>,
) -> Result<HttpResponse> {
    if let Some(r) = check_api_key(&req, &state) {
        return Ok(r);
    }
    if parts.is_empty() || parts.len() > 1024 {
        return Err(ErrorBadRequest("invalid batch size"));
    }
    let mut total = 0;
    for p in parts.iter() {
        total += p.length()?;
        if total > LIMIT {
            return Ok(HttpResponse::PayloadTooLarge().finish());
        }
    }
    // Validate each unique image before sending HTTP 200 and starting the stream.
    let mut checked = std::collections::HashSet::new();
    for p in parts.iter() {
        if checked.insert((&p.hash, p.size))
            && sqlx::query("SELECT 1 FROM diary_images WHERE hash=? AND size=? AND received=size")
                .bind(&p.hash)
                .bind(p.size)
                .fetch_optional(&state.pool)
                .await
                .map_err(db)?
                .is_none()
        {
            return Ok(HttpResponse::NotFound().finish());
        }
    }
    let pool = state.pool.clone();
    let frames = stream::iter(parts.into_inner()).then(move |p| {
        let pool = pool.clone();
        async move {
            let bytes: Vec<u8> = sqlx::query_scalar(
                "SELECT frame FROM diary_image_parts WHERE hash=? AND position=?",
            )
            .bind(p.hash)
            .bind(p.offset)
            .fetch_one(&pool)
            .await?;
            Ok::<_, sqlx::Error>(web::Bytes::from(bytes))
        }
    });
    Ok(HttpResponse::Ok()
        .content_type("application/octet-stream")
        .no_chunking(total as u64)
        .streaming(frames))
}
