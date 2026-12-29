use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use librqbit::api::TorrentIdOrHash;
use librqbit::{
    AddTorrent, AddTorrentOptions, AddTorrentResponse, DhtSessionConfig, Session, SessionOptions,
};
use tokio_util::sync::CancellationToken;
use url::Url;

use crate::model::{EngineError, MediaCategory, TorrentFileEntry, TorrentInspection};

pub fn is_torrent_source(source: &str) -> bool {
    let trimmed = source.trim();
    let lower = trimmed.to_ascii_lowercase();
    lower.starts_with("magnet:?")
        || lower.ends_with(".torrent")
        || (lower.len() == 40 && lower.bytes().all(|b| b.is_ascii_hexdigit()))
}

pub fn parse_magnet_display_name(magnet: &str) -> Option<String> {
    let parsed = Url::parse(magnet.trim()).ok()?;
    if parsed.scheme() != "magnet" {
        return None;
    }
    parsed
        .query_pairs()
        .find(|(k, _)| k == "dn")
        .map(|(_, v)| v.trim().to_string())
        .filter(|s| !s.is_empty())
}

async fn build_noseed_session(output_dir: PathBuf) -> Result<Arc<Session>, EngineError> {
    let opts = SessionOptions {
        dht: Some(DhtSessionConfig {
            bootstrap_addrs: None,
            port: None,
            persistence: None,
        }),
        persistence: None,
        listen: None, // Strict No-Seed: no incoming BitTorrent listener
        fastresume: false,
        ..Default::default()
    };
    Session::new_with_opts(output_dir, opts)
        .await
        .map_err(|e| EngineError::Network {
            detail: format!("BitTorrent session init failed: {e}"),
        })
}

fn to_add_torrent(source: &str) -> Result<AddTorrent<'static>, EngineError> {
    let trimmed = source.trim();
    if trimmed.to_ascii_lowercase().starts_with("magnet:?")
        || trimmed.starts_with("http://")
        || trimmed.starts_with("https://")
    {
        return Ok(AddTorrent::from_url(trimmed.to_string()));
    }
    let path = Path::new(trimmed);
    if path.exists() {
        let bytes = std::fs::read(path).map_err(|e| EngineError::Io {
            detail: format!("Failed to read .torrent file: {e}"),
        })?;
        return Ok(AddTorrent::from_bytes(bytes));
    }
    Err(EngineError::InvalidUrl {
        detail: "Unsupported BitTorrent source (provide magnet:? link or .torrent file)"
            .to_string(),
    })
}

pub async fn inspect_torrent_source(
    source: &str,
    work_dir: &str,
) -> Result<TorrentInspection, EngineError> {
    let out_dir = PathBuf::from(work_dir);
    let _ = std::fs::create_dir_all(&out_dir);
    let session = build_noseed_session(out_dir).await?;
    let add = to_add_torrent(source)?;
    let opts = AddTorrentOptions {
        list_only: true,
        ..Default::default()
    };

    let resp = tokio::time::timeout(Duration::from_secs(30), session.add_torrent(add, Some(opts)))
        .await
        .map_err(|_| EngineError::Network {
            detail: "Timed out fetching torrent metadata (check peers/DHT)".to_string(),
        })?
        .map_err(|e| EngineError::Network {
            detail: format!("Torrent inspect failed: {e}"),
        })?;

    match resp {
        AddTorrentResponse::ListOnly(list) => {
            let mut files = Vec::new();
            let mut total_bytes: u64 = 0;
            for (idx, fd) in list.info.iter_file_details().enumerate() {
                let rel = fd.filename.to_pathbuf().to_string_lossy().to_string();
                let len = fd.len;
                total_bytes = total_bytes.saturating_add(len);
                files.push(TorrentFileEntry {
                    index: idx as u32,
                    category: MediaCategory::infer(None, &rel),
                    path: rel,
                    size_bytes: len,
                });
            }
            let name = list
                .info
                .name()
                .map(|s| s.to_string())
                .filter(|s| !s.trim().is_empty())
                .or_else(|| parse_magnet_display_name(source))
                .unwrap_or_else(|| format!("torrent_{}", list.info_hash.as_string()));

            Ok(TorrentInspection {
                source: source.trim().to_string(),
                info_hash: list.info_hash.as_string(),
                name,
                total_bytes,
                files,
            })
        }
        _ => Err(EngineError::InvalidState {
            detail: "Unexpected torrent response during list_only inspect".to_string(),
        }),
    }
}

pub struct TorrentDownloadResult {
    pub primary_file_path: String,
    pub primary_filename: String,
    pub category: MediaCategory,
    pub total_bytes: u64,
}

pub async fn download_torrent_noseed<F>(
    source: &str,
    save_dir: &str,
    only_files: Option<Vec<usize>>,
    token: CancellationToken,
    on_progress: F,
) -> Result<TorrentDownloadResult, EngineError>
where
    F: Fn(u64, Option<u64>, u64, u32) + Send + Sync,
{
    let out_dir = PathBuf::from(save_dir);
    std::fs::create_dir_all(&out_dir).map_err(|e| EngineError::Io {
        detail: e.to_string(),
    })?;

    let session = build_noseed_session(out_dir.clone()).await?;
    let add = to_add_torrent(source)?;
    let opts = AddTorrentOptions {
        overwrite: true,
        only_files,
        ..Default::default()
    };

    let added = session
        .add_torrent(add, Some(opts))
        .await
        .map_err(|e| EngineError::Network {
            detail: format!("Failed to start torrent: {e}"),
        })?;

    let (torrent_id, handle) = match added {
        AddTorrentResponse::Added(id, h) | AddTorrentResponse::AlreadyManaged(id, h) => (id, h),
        AddTorrentResponse::ListOnly(_) => {
            return Err(EngineError::InvalidState {
                detail: "Torrent unexpectedly returned list_only".to_string(),
            });
        }
    };

    let mut ticker = tokio::time::interval(Duration::from_millis(500));
    loop {
        tokio::select! {
            _ = token.cancelled() => {
                // Immediately disconnect from swarm on pause/cancel; keep downloaded files on disk
                let _ = session.delete(TorrentIdOrHash::Id(torrent_id), false).await;
                let stats = handle.stats();
                return Ok(TorrentDownloadResult {
                    primary_file_path: out_dir.to_string_lossy().to_string(),
                    primary_filename: parse_magnet_display_name(source).unwrap_or_else(|| "torrent".to_string()),
                    category: MediaCategory::File,
                    total_bytes: stats.progress_bytes,
                });
            }
            _ = ticker.tick() => {
                let stats = handle.stats();
                if let Some(err) = stats.error {
                    let _ = session.delete(TorrentIdOrHash::Id(torrent_id), false).await;
                    return Err(EngineError::Network { detail: err });
                }
                let speed_bps = stats
                    .live
                    .as_ref()
                    .map(|l| l.download_speed.as_bytes())
                    .unwrap_or(0);
                let live_peers = stats
                    .live
                    .as_ref()
                    .map(|l| l.snapshot.peer_stats.live as u32)
                    .unwrap_or(0);
                let total_opt = if stats.total_bytes > 0 {
                    Some(stats.total_bytes)
                } else {
                    None
                };
                on_progress(stats.progress_bytes, total_opt, speed_bps, live_peers);

                if stats.finished {
                    // Strict No-Seed: disconnect from swarm immediately upon 100% completion
                    let final_bytes = stats.progress_bytes.max(stats.total_bytes);
                    let primary = resolve_primary_output(&out_dir, source);
                    let _ = session.delete(TorrentIdOrHash::Id(torrent_id), false).await;
                    return Ok(TorrentDownloadResult {
                        category: MediaCategory::infer(None, &primary.1),
                        primary_file_path: primary.0,
                        primary_filename: primary.1,
                        total_bytes: final_bytes,
                    });
                }
            }
        }
    }
}

fn resolve_primary_output(dir: &Path, source: &str) -> (String, String) {
    let mut largest: Option<(u64, PathBuf)> = None;
    collect_largest_file(dir, &mut largest);
    if let Some((_, path)) = largest {
        let name = path
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_else(|| "torrent_file".to_string());
        return (path.to_string_lossy().to_string(), name);
    }
    let fallback_name = parse_magnet_display_name(source).unwrap_or_else(|| "torrent".to_string());
    (dir.to_string_lossy().to_string(), fallback_name)
}

fn collect_largest_file(dir: &Path, best: &mut Option<(u64, PathBuf)>) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_dir() {
            collect_largest_file(&path, best);
        } else if let Ok(meta) = entry.metadata() {
            let sz = meta.len();
            if best.as_ref().map(|(b, _)| sz > *b).unwrap_or(true) {
                *best = Some((sz, path));
            }
        }
    }
}
