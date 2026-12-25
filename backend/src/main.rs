use actix_governor::{Governor, GovernorConfigBuilder};
use actix_web::{middleware::Logger, web, App, HttpServer};
use dotenvy::dotenv;
use env_logger::Env;
use log::info;
use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};
use std::str::FromStr;
use syezw_sync_backend::db::{build_db_url, EnvConfig};
use syezw_sync_backend::{
    image_fetch, image_hashes, image_refs, image_refs_upsert, image_upload, sync_download,
    sync_upload, AppState,
};

#[actix_web::main]
async fn main() -> std::io::Result<()> {
    dotenv().ok();
    env_logger::init_from_env(Env::default().default_filter_or("info"));
    let env = EnvConfig::from_env();
    let db_url = build_db_url(&env);
    let options = SqliteConnectOptions::from_str(&db_url)
        .expect("valid SQLite DATABASE_URL")
        .create_if_missing(true)
        .busy_timeout(std::time::Duration::from_secs(5));
    let pool = SqlitePoolOptions::new()
        .max_connections(5)
        .connect_with(options)
        .await
        .expect("connect database");
    for statement in include_str!("../sql/schema.sql")
        .split(';')
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        sqlx::query(statement)
            .execute(&pool)
            .await
            .expect("initialize database schema");
    }
    let bind_addr = std::env::var("BIND_ADDR").unwrap_or_else(|_| "0.0.0.0:8080".to_string());
    info!("Starting server on {}", bind_addr);

    let governor_conf = GovernorConfigBuilder::default()
        // 限制2秒一次请求
        .seconds_per_request(2)
        .burst_size(10)
        .finish()
        .expect("failed to build governor config");

    HttpServer::new(move || {
        let json_cfg = web::JsonConfig::default().limit(50 * 1024 * 1024); // JSON records only. Binary image batches have a separate limit.
        App::new()
            .wrap(Logger::default())
            .wrap(Governor::new(&governor_conf))
            .app_data(json_cfg)
            .app_data(web::Data::new(AppState {
                env: env.clone(),
                pool: pool.clone(),
            }))
            .route("/sync/upload", web::post().to(sync_upload))
            .route("/sync/download", web::post().to(sync_download))
            .route("/sync/meta", web::post().to(syezw_sync_backend::sync_meta))
            .route("/images/fetch", web::post().to(image_fetch))
            .route("/images/hashes", web::post().to(image_hashes))
            .route("/images/refs", web::post().to(image_refs))
            .route("/images/upload", web::post().to(image_upload))
            .route("/images/refs/upsert", web::post().to(image_refs_upsert))
    })
    .bind(bind_addr)?
    .run()
    .await
}
