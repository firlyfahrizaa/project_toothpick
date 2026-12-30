use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, RwLock};

use reqwest::Client;
use tokio::runtime::Runtime;
use tokio::sync::Semaphore;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::downloader::{
    build_http_client, download_file, probe_url, sanitize_filename, DownloadCallbacks,
};
use crate::extractors::{extract_media, extract_media_with_headers};
use crate::model::{
    DownloadItem, DownloadStatus, EngineConfig, EngineError, ExtractedMedia, HttpHeader,
    MediaCategory, ProbeResult, ProgressEvent, ProgressListener, TorrentInspection,
};
use crate::store::{now_ms, Store};
use crate::torrent::{
    download_torrent_noseed, inspect_torrent_source, is_torrent_source, parse_magnet_display_name,
};

#[derive(Clone, Copy, PartialEq, Eq)]
enum StopReason {
    Pause,
    Cancel,
}

struct ActiveTask {
    token: CancellationToken,
    stop_reason: Arc<Mutex<Option<StopReason>>>,
    delete_on_exit: Option<PathBuf>,
}

impl Drop for ActiveTask {
    fn drop(&mut self) {
        if let Some(path) = self.delete_on_exit.take() {
            let _ = remove_path(&path);
        }
    }
}

#[derive(uniffi::Object)]
pub struct ToothpickEngine {
    rt: Runtime,
    client: Client,
    store: Arc<Store>,
    listener: Arc<RwLock<Option<Box<dyn ProgressListener>>>>,
    active: Arc<Mutex<HashMap<String, ActiveTask>>>,
    semaphore: Arc<Semaphore>,
    segments_per_download: u32,
}

#[uniffi::export]
impl ToothpickEngine {
    #[uniffi::constructor]
    pub fn new(config: EngineConfig) -> Result<Self, EngineError> {
        let rt = Runtime::new().map_err(|e| EngineError::Io {
            detail: e.to_string(),
        })?;
        let client = build_http_client()?;
        let store = Arc::new(Store::open(&config.db_path)?);
        let max_concurrent = config.max_concurrent_downloads.clamp(1, 8) as usize;

        Ok(Self {
            rt,
            client,
            store,
            listener: Arc::new(RwLock::new(None)),
            active: Arc::new(Mutex::new(HashMap::new())),
            semaphore: Arc::new(Semaphore::new(max_concurrent)),
            segments_per_download: config.segments_per_download.clamp(1, 16),
        })
    }

    pub fn set_listener(&self, listener: Option<Box<dyn ProgressListener>>) {
        if let Ok(mut guard) = self.listener.write() {
            *guard = listener;
        }
    }

    pub fn probe(&self, url: String) -> Result<ProbeResult, EngineError> {
        let client = self.client.clone();
        self.rt
            .block_on(async move { probe_url(&client, &url, &[]).await })
    }

    pub fn extract(&self, url: String) -> Result<ExtractedMedia, EngineError> {
        let client = self.client.clone();
        self.rt
            .block_on(async move { extract_media(&client, &url).await })
    }

    pub fn extract_with_headers(
        &self,
        url: String,
        headers: Vec<HttpHeader>,
    ) -> Result<ExtractedMedia, EngineError> {
        let client = self.client.clone();
        self.rt
            .block_on(async move { extract_media_with_headers(&client, &url, &headers).await })
    }

    pub fn inspect_torrent(
        &self,
        source: String,
        work_dir: String,
    ) -> Result<TorrentInspection, EngineError> {
        self.rt
            .block_on(async move { inspect_torrent_source(&source, &work_dir).await })
    }

    pub fn enqueue_torrent(
        &self,
        source: String,
        save_dir: String,
        only_files: Vec<u32>,
        display_name: Option<String>,
    ) -> Result<DownloadItem, EngineError> {
        if !is_torrent_source(&source) {
            return Err(EngineError::InvalidUrl {
                detail: "Expected magnet:? link or .torrent source".to_string(),
            });
        }

        let id = Uuid::new_v4().to_string();
        let job_dir = PathBuf::from(&save_dir)
            .join(format!("bt_{id}"))
            .to_string_lossy()
            .to_string();
        let initial_name = display_name
            .filter(|s| !s.trim().is_empty())
            .or_else(|| parse_magnet_display_name(&source))
            .map(sanitize_filename)
            .unwrap_or_else(|| "BitTorrent Download".to_string());
        let ts = now_ms();

        let item = DownloadItem {
            id: id.clone(),
            url: source.trim().to_string(),
            filename: initial_name,
            mime_type: None,
            category: MediaCategory::File,
            save_path: job_dir.clone(),
            status: DownloadStatus::Queued,
            downloaded_bytes: 0,
            total_bytes: None,
            speed_bps: 0,
            active_segments: 0,
            error_message: None,
            created_at_ms: ts,
            updated_at_ms: ts,
        };

        self.store.insert(&item, &[], &only_files)?;
        self.emit(ProgressEvent {
            id: item.id.clone(),
            status: DownloadStatus::Queued,
            downloaded_bytes: 0,
            total_bytes: None,
            speed_bps: 0,
            active_segments: 0,
            error_message: None,
        });

        let selected = if only_files.is_empty() {
            None
        } else {
            Some(only_files.into_iter().map(|i| i as usize).collect())
        };
        self.spawn_torrent_download(id, job_dir, selected);
        Ok(item)
    }

    pub fn enqueue(
        &self,
        url: String,
        filename_override: Option<String>,
        save_dir: String,
    ) -> Result<DownloadItem, EngineError> {
        self.enqueue_with_headers(url, filename_override, save_dir, Vec::new())
    }

    pub fn enqueue_with_headers(
        &self,
        url: String,
        filename_override: Option<String>,
        save_dir: String,
        headers: Vec<HttpHeader>,
    ) -> Result<DownloadItem, EngineError> {
        if !url.starts_with("http://") && !url.starts_with("https://") {
            return Err(EngineError::InvalidUrl {
                detail: "Only HTTP/HTTPS URLs are supported in Phase 1".to_string(),
            });
        }

        let id = Uuid::new_v4().to_string();
        // An override or a pending probe must never share a path with another job.
        let save_dir = PathBuf::from(save_dir)
            .join(&id)
            .to_string_lossy()
            .into_owned();
        let initial_name = filename_override
            .filter(|s| !s.trim().is_empty())
            .map(sanitize_filename)
            .unwrap_or_else(|| "pending_download".to_string());
        let save_path = PathBuf::from(&save_dir)
            .join(&initial_name)
            .to_string_lossy()
            .to_string();
        let ts = now_ms();

        let item = DownloadItem {
            id: id.clone(),
            url,
            filename: initial_name,
            mime_type: None,
            category: MediaCategory::File,
            save_path,
            status: DownloadStatus::Queued,
            downloaded_bytes: 0,
            total_bytes: None,
            speed_bps: 0,
            active_segments: 0,
            error_message: None,
            created_at_ms: ts,
            updated_at_ms: ts,
        };

        self.store.insert(&item, &headers, &[])?;
        self.emit(ProgressEvent {
            id: item.id.clone(),
            status: DownloadStatus::Queued,
            downloaded_bytes: 0,
            total_bytes: None,
            speed_bps: 0,
            active_segments: 0,
            error_message: None,
        });

        self.spawn_download(
            id,
            save_dir,
            filename_override_flag(&item.filename),
            headers,
        );
        Ok(item)
    }

    pub fn pause(&self, id: String) -> Result<(), EngineError> {
        let active_guard = self.active.lock().map_err(|e| EngineError::InvalidState {
            detail: e.to_string(),
        })?;
        if let Some(task) = active_guard.get(&id) {
            if let Ok(mut reason) = task.stop_reason.lock() {
                *reason = Some(StopReason::Pause);
            }
            task.token.cancel();
            return Ok(());
        }
        Err(EngineError::NotFound { id })
    }

    pub fn resume(&self, id: String) -> Result<(), EngineError> {
        let item = self
            .store
            .get(&id)?
            .ok_or_else(|| EngineError::NotFound { id: id.clone() })?;
        if matches!(
            item.status,
            DownloadStatus::Queued
                | DownloadStatus::Downloading
                | DownloadStatus::Probing
                | DownloadStatus::Completed
        ) {
            return Ok(());
        }
        let save_dir = PathBuf::from(&item.save_path)
            .parent()
            .map(|p| p.to_string_lossy().to_string())
            .unwrap_or_default();

        if self
            .active
            .lock()
            .map_err(|e| EngineError::InvalidState {
                detail: e.to_string(),
            })?
            .contains_key(&id)
        {
            return Ok(());
        }
        let torrent = is_torrent_source(&item.url);
        let selection = if torrent {
            self.store.torrent_selection(&id)?
        } else {
            None
        };
        let headers = self.store.load_headers(&id)?;
        if !self.store.queue_for_resume(&id)? {
            return Ok(());
        }
        self.emit(ProgressEvent {
            id: id.clone(),
            status: DownloadStatus::Queued,
            downloaded_bytes: item.downloaded_bytes,
            total_bytes: item.total_bytes,
            speed_bps: 0,
            active_segments: 0,
            error_message: None,
        });
        if torrent {
            self.spawn_torrent_download(id, item.save_path, selection);
        } else {
            self.spawn_download(
                id,
                save_dir,
                filename_override_flag(&item.filename),
                headers,
            );
        }
        Ok(())
    }

    pub fn cancel(&self, id: String) -> Result<(), EngineError> {
        if let Ok(active_guard) = self.active.lock() {
            if let Some(task) = active_guard.get(&id) {
                if let Ok(mut reason) = task.stop_reason.lock() {
                    *reason = Some(StopReason::Cancel);
                }
                task.token.cancel();
                return Ok(());
            }
        }
        let item = self
            .store
            .get(&id)?
            .ok_or_else(|| EngineError::NotFound { id: id.clone() })?;
        if matches!(
            item.status,
            DownloadStatus::Completed | DownloadStatus::Cancelled
        ) {
            return Ok(());
        }
        remove_path(&job_path(&item))?;
        self.store.update_progress(
            &id,
            DownloadStatus::Cancelled,
            0,
            item.total_bytes,
            None,
            None,
        )?;
        self.emit(ProgressEvent {
            id,
            status: DownloadStatus::Cancelled,
            downloaded_bytes: 0,
            total_bytes: item.total_bytes,
            speed_bps: 0,
            active_segments: 0,
            error_message: None,
        });
        Ok(())
    }

    pub fn remove(&self, id: String, delete_file: bool) -> Result<(), EngineError> {
        let mut active = self.active.lock().map_err(|e| EngineError::InvalidState {
            detail: e.to_string(),
        })?;
        let Some(item) = self.store.get(&id)? else {
            return Ok(());
        };
        if let Some(task) = active.get_mut(&id) {
            // Stop writers before cleanup. Forgetting history is never a destructive cancel.
            self.store.delete(&id)?;
            task.delete_on_exit = delete_file.then(|| job_path(&item));
            task.token.cancel();
            return Ok(());
        }
        if delete_file {
            remove_path(&job_path(&item))?;
        }
        self.store.delete(&id)
    }

    pub fn list_downloads(&self) -> Result<Vec<DownloadItem>, EngineError> {
        self.store.list()
    }

    pub fn get_download(&self, id: String) -> Result<Option<DownloadItem>, EngineError> {
        self.store.get(&id)
    }
}

fn filename_override_flag(name: &str) -> bool {
    name != "pending_download"
}

impl ToothpickEngine {
    fn emit(&self, event: ProgressEvent) {
        if let Ok(guard) = self.listener.read() {
            if let Some(l) = guard.as_ref() {
                l.on_event(event);
            }
        }
    }

    fn spawn_torrent_download(&self, id: String, job_dir: String, only_files: Option<Vec<usize>>) {
        let token = CancellationToken::new();
        let stop_reason = Arc::new(Mutex::new(None));
        if let Ok(mut guard) = self.active.lock() {
            guard.insert(
                id.clone(),
                ActiveTask {
                    token: token.clone(),
                    stop_reason: Arc::clone(&stop_reason),
                    delete_on_exit: None,
                },
            );
        }

        let store = Arc::clone(&self.store);
        let listener = Arc::clone(&self.listener);
        let active = Arc::clone(&self.active);
        let semaphore = Arc::clone(&self.semaphore);

        self.rt.spawn(async move {
            let emit_event = |ev: ProgressEvent| {
                if let Ok(guard) = listener.read() {
                    if let Some(l) = guard.as_ref() {
                        l.on_event(ev);
                    }
                }
            };

            let _permit = tokio::select! {
                permit = semaphore.acquire() => permit,
                _ = token.cancelled() => {
                    finish_stopped(&store, &active, &id, &stop_reason, &emit_event);
                    return;
                }
            };

            if token.is_cancelled() {
                finish_stopped(&store, &active, &id, &stop_reason, &emit_event);
                return;
            }

            let Some(item) = store.get(&id).ok().flatten() else {
                if let Ok(mut g) = active.lock() {
                    g.remove(&id);
                }
                return;
            };

            let _ = store.update_progress(
                &id,
                DownloadStatus::Probing,
                item.downloaded_bytes,
                item.total_bytes,
                None,
                None,
            );
            emit_event(ProgressEvent {
                id: id.clone(),
                status: DownloadStatus::Probing,
                downloaded_bytes: item.downloaded_bytes,
                total_bytes: item.total_bytes,
                speed_bps: 0,
                active_segments: 0,
                error_message: None,
            });

            let id_cb = id.clone();
            let store_cb = Arc::clone(&store);
            let listener_cb = Arc::clone(&listener);

            let res = download_torrent_noseed(
                &item.url,
                &job_dir,
                only_files,
                token.clone(),
                move |downloaded, total, speed, peers| {
                    let _ = store_cb.update_progress(
                        &id_cb,
                        DownloadStatus::Downloading,
                        downloaded,
                        total,
                        None,
                        None,
                    );
                    if let Ok(guard) = listener_cb.read() {
                        if let Some(l) = guard.as_ref() {
                            l.on_event(ProgressEvent {
                                id: id_cb.clone(),
                                status: DownloadStatus::Downloading,
                                downloaded_bytes: downloaded,
                                total_bytes: total,
                                speed_bps: speed,
                                active_segments: peers,
                                error_message: None,
                            });
                        }
                    }
                },
            )
            .await;

            if token.is_cancelled() {
                finish_stopped(&store, &active, &id, &stop_reason, &emit_event);
                return;
            }

            match res {
                Ok(done) => {
                    let _ = store.update_metadata(
                        &id,
                        &done.primary_filename,
                        None,
                        done.category,
                        &done.primary_file_path,
                        Some(done.total_bytes),
                    );
                    let _ = store.update_progress(
                        &id,
                        DownloadStatus::Completed,
                        done.total_bytes,
                        Some(done.total_bytes),
                        None,
                        None,
                    );
                    emit_event(ProgressEvent {
                        id: id.clone(),
                        status: DownloadStatus::Completed,
                        downloaded_bytes: done.total_bytes,
                        total_bytes: Some(done.total_bytes),
                        speed_bps: 0,
                        active_segments: 0,
                        error_message: None,
                    });
                }
                Err(e) => {
                    let msg = e.to_string();
                    let _ = store.update_progress(
                        &id,
                        DownloadStatus::Failed,
                        item.downloaded_bytes,
                        item.total_bytes,
                        Some(&msg),
                        None,
                    );
                    emit_event(ProgressEvent {
                        id: id.clone(),
                        status: DownloadStatus::Failed,
                        downloaded_bytes: item.downloaded_bytes,
                        total_bytes: item.total_bytes,
                        speed_bps: 0,
                        active_segments: 0,
                        error_message: Some(msg),
                    });
                }
            }

            if let Ok(mut g) = active.lock() {
                g.remove(&id);
            }
        });
    }

    fn spawn_download(
        &self,
        id: String,
        save_dir: String,
        keep_existing_name: bool,
        extra_headers: Vec<HttpHeader>,
    ) {
        let token = CancellationToken::new();
        let stop_reason = Arc::new(Mutex::new(None));
        if let Ok(mut guard) = self.active.lock() {
            guard.insert(
                id.clone(),
                ActiveTask {
                    token: token.clone(),
                    stop_reason: Arc::clone(&stop_reason),
                    delete_on_exit: None,
                },
            );
        }

        let client = self.client.clone();
        let store = Arc::clone(&self.store);
        let listener = Arc::clone(&self.listener);
        let active = Arc::clone(&self.active);
        let semaphore = Arc::clone(&self.semaphore);
        let segments_per_download = self.segments_per_download;

        self.rt.spawn(async move {
            let emit_event = |ev: ProgressEvent| {
                if let Ok(guard) = listener.read() {
                    if let Some(l) = guard.as_ref() {
                        l.on_event(ev);
                    }
                }
            };

            let _permit = tokio::select! {
                permit = semaphore.acquire() => permit,
                _ = token.cancelled() => {
                    finish_stopped(&store, &active, &id, &stop_reason, &emit_event);
                    return;
                }
            };

            if token.is_cancelled() {
                finish_stopped(&store, &active, &id, &stop_reason, &emit_event);
                return;
            }

            let Some(item) = store.get(&id).ok().flatten() else {
                if let Ok(mut g) = active.lock() {
                    g.remove(&id);
                }
                return;
            };

            let _ = store.update_progress(
                &id,
                DownloadStatus::Probing,
                item.downloaded_bytes,
                item.total_bytes,
                None,
                None,
            );
            emit_event(ProgressEvent {
                id: id.clone(),
                status: DownloadStatus::Probing,
                downloaded_bytes: item.downloaded_bytes,
                total_bytes: item.total_bytes,
                speed_bps: 0,
                active_segments: 0,
                error_message: None,
            });

            let probe = tokio::select! {
                _ = token.cancelled() => {
                    finish_stopped(&store, &active, &id, &stop_reason, &emit_event);
                    return;
                }
                result = probe_url(&client, &item.url, &extra_headers) => result,
            };
            let probe = match probe {
                Ok(p) => p,
                Err(e) => {
                    let msg = e.to_string();
                    let _ = store.update_progress(
                        &id,
                        DownloadStatus::Failed,
                        item.downloaded_bytes,
                        item.total_bytes,
                        Some(&msg),
                        None,
                    );
                    emit_event(ProgressEvent {
                        id: id.clone(),
                        status: DownloadStatus::Failed,
                        downloaded_bytes: item.downloaded_bytes,
                        total_bytes: item.total_bytes,
                        speed_bps: 0,
                        active_segments: 0,
                        error_message: Some(msg),
                    });
                    if let Ok(mut g) = active.lock() {
                        g.remove(&id);
                    }
                    return;
                }
            };

            let final_filename = if keep_existing_name {
                item.filename.clone()
            } else {
                unique_filename(&save_dir, &probe.filename)
            };
            let final_path = if keep_existing_name {
                item.save_path.clone()
            } else {
                PathBuf::from(&save_dir)
                    .join(&final_filename)
                    .to_string_lossy()
                    .to_string()
            };

            let _ = store.update_metadata(
                &id,
                &final_filename,
                probe.mime_type.as_deref(),
                probe.category,
                &final_path,
                probe.total_bytes,
            );
            let _ = store.update_progress(
                &id,
                DownloadStatus::Downloading,
                item.downloaded_bytes,
                probe.total_bytes,
                None,
                None,
            );

            let saved_segments = store.load_segments(&id).ok().flatten();
            let id_cb = id.clone();
            let store_cb = Arc::clone(&store);
            let listener_cb = Arc::clone(&listener);

            let res = download_file(
                client,
                // Let the HTTP client apply its redirect header policy on every request.
                item.url,
                final_path.clone(),
                probe.total_bytes,
                probe.accept_ranges,
                segments_per_download,
                saved_segments,
                extra_headers,
                token.clone(),
                DownloadCallbacks {
                    on_progress: Box::new(move |downloaded, total, speed, segs, snap| {
                        if let Some(ref s) = snap {
                            let _ = store_cb.update_progress(
                                &id_cb,
                                DownloadStatus::Downloading,
                                downloaded,
                                total,
                                None,
                                Some(s),
                            );
                        }
                        if let Ok(guard) = listener_cb.read() {
                            if let Some(l) = guard.as_ref() {
                                l.on_event(ProgressEvent {
                                    id: id_cb.clone(),
                                    status: DownloadStatus::Downloading,
                                    downloaded_bytes: downloaded,
                                    total_bytes: total,
                                    speed_bps: speed,
                                    active_segments: segs,
                                    error_message: None,
                                });
                            }
                        }
                    }),
                },
            )
            .await;

            if token.is_cancelled() {
                finish_stopped(&store, &active, &id, &stop_reason, &emit_event);
                return;
            }

            match res {
                Ok(final_bytes) => {
                    let _ = store.update_progress(
                        &id,
                        DownloadStatus::Completed,
                        final_bytes,
                        probe.total_bytes.or(Some(final_bytes)),
                        None,
                        None,
                    );
                    emit_event(ProgressEvent {
                        id: id.clone(),
                        status: DownloadStatus::Completed,
                        downloaded_bytes: final_bytes,
                        total_bytes: probe.total_bytes.or(Some(final_bytes)),
                        speed_bps: 0,
                        active_segments: 0,
                        error_message: None,
                    });
                }
                Err(e) => {
                    let msg = e.to_string();
                    let cur = store
                        .get(&id)
                        .ok()
                        .flatten()
                        .map(|d| d.downloaded_bytes)
                        .unwrap_or(0);
                    let _ = store.update_progress(
                        &id,
                        DownloadStatus::Failed,
                        cur,
                        probe.total_bytes,
                        Some(&msg),
                        None,
                    );
                    emit_event(ProgressEvent {
                        id: id.clone(),
                        status: DownloadStatus::Failed,
                        downloaded_bytes: cur,
                        total_bytes: probe.total_bytes,
                        speed_bps: 0,
                        active_segments: 0,
                        error_message: Some(msg),
                    });
                }
            }

            if let Ok(mut g) = active.lock() {
                g.remove(&id);
            }
        });
    }
}

fn finish_stopped<F: Fn(ProgressEvent)>(
    store: &Arc<Store>,
    active: &Arc<Mutex<HashMap<String, ActiveTask>>>,
    id: &str,
    stop_reason: &Arc<Mutex<Option<StopReason>>>,
    emit_event: &F,
) {
    let reason = stop_reason
        .lock()
        .ok()
        .and_then(|g| *g)
        .unwrap_or(StopReason::Pause);
    let item = store.get(id).ok().flatten();
    if item.is_none() {
        if let Ok(mut g) = active.lock() {
            g.remove(id);
        }
        return;
    }
    let downloaded = item.as_ref().map(|i| i.downloaded_bytes).unwrap_or(0);
    let total = item.as_ref().and_then(|i| i.total_bytes);

    let new_status = match reason {
        StopReason::Pause => DownloadStatus::Paused,
        StopReason::Cancel => {
            if let Some(ref it) = item {
                let _ = remove_path(&job_path(it));
            }
            DownloadStatus::Cancelled
        }
    };
    let final_dl = if new_status == DownloadStatus::Cancelled {
        0
    } else {
        downloaded
    };
    let _ = store.update_progress(id, new_status, final_dl, total, None, None);
    if let Ok(mut g) = active.lock() {
        g.remove(id);
    }
    emit_event(ProgressEvent {
        id: id.to_string(),
        status: new_status,
        downloaded_bytes: final_dl,
        total_bytes: total,
        speed_bps: 0,
        active_segments: 0,
        error_message: None,
    });
}

fn job_path(item: &DownloadItem) -> PathBuf {
    let path = PathBuf::from(&item.save_path);
    // Completed torrents point to the primary file, not the owned job directory.
    let dir = if is_torrent_source(&item.url) {
        format!("bt_{}", item.id)
    } else {
        item.id.clone()
    };
    path.ancestors()
        .find(|p| p.file_name() == Some(dir.as_ref()))
        .map(PathBuf::from)
        .unwrap_or(path)
}

fn remove_path(p: &std::path::Path) -> Result<(), EngineError> {
    let result = if p.is_dir() {
        std::fs::remove_dir_all(p)
    } else {
        std::fs::remove_file(p)
    };
    match result {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(EngineError::Io {
            detail: e.to_string(),
        }),
    }
}

fn unique_filename(dir: &str, base: &str) -> String {
    let base_path = PathBuf::from(dir).join(base);
    if !base_path.exists() {
        return base.to_string();
    }
    let (stem, ext) = match base.rsplit_once('.') {
        Some((s, e)) if !s.is_empty() => (s, Some(e)),
        _ => (base, None),
    };
    for i in 1..1000 {
        let candidate = match ext {
            Some(e) => format!("{} ({}).{}", stem, i, e),
            None => format!("{} ({})", stem, i),
        };
        if !PathBuf::from(dir).join(&candidate).exists() {
            return candidate;
        }
    }
    format!("{}_{}", Uuid::new_v4(), base)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture() -> (PathBuf, EngineConfig, DownloadItem) {
        let id = Uuid::new_v4().to_string();
        let root = std::env::temp_dir().join(format!("toothpick-{id}"));
        let job = root.join(format!("bt_{id}"));
        std::fs::create_dir_all(&job).unwrap();
        let config = EngineConfig {
            db_path: root.join("queue.db").to_string_lossy().into_owned(),
            max_concurrent_downloads: 1,
            segments_per_download: 1,
        };
        let item = DownloadItem {
            id,
            url: "magnet:?xt=urn:btih:test".into(),
            filename: "file".into(),
            mime_type: None,
            category: MediaCategory::File,
            save_path: job.join("file").to_string_lossy().into_owned(),
            status: DownloadStatus::Completed,
            downloaded_bytes: 4,
            total_bytes: Some(4),
            speed_bps: 0,
            active_segments: 0,
            error_message: None,
            created_at_ms: 1,
            updated_at_ms: 1,
        };
        (root, config, item)
    }

    #[test]
    fn forget_and_delete_have_distinct_storage_semantics() {
        for delete in [false, true] {
            let (root, config, item) = fixture();
            let engine = ToothpickEngine::new(config).unwrap();
            let job = job_path(&item);
            std::fs::write(&item.save_path, b"data").unwrap();
            std::fs::write(job.join("second"), b"more").unwrap();
            engine.store.insert(&item, &[], &[1, 3]).unwrap();
            engine.cancel(item.id.clone()).unwrap();
            assert!(job.exists());
            engine.remove(item.id.clone(), delete).unwrap();
            assert!(engine.get_download(item.id).unwrap().is_none());
            assert_eq!(job.join("file").exists(), !delete);
            assert_eq!(job.join("second").exists(), !delete);
            drop(engine);
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn private_headers_never_enter_sqlite_and_old_sessions_are_scrubbed() {
        let (root, config, item) = fixture();
        let store = Store::open(&config.db_path).unwrap();
        let private = vec![HttpHeader {
            name: "cOoKie".into(),
            value: "private-test-session".into(),
        }];
        store.insert(&item, &private, &[]).unwrap();
        assert_eq!(
            store.load_headers(&item.id).unwrap()[0].value,
            private[0].value
        );
        drop(store);
        let conn = rusqlite::Connection::open(&config.db_path).unwrap();
        let raw: String = conn
            .query_row("SELECT headers_json FROM downloads", [], |row| row.get(0))
            .unwrap();
        assert!(!raw.contains("private-test-session"));
        conn.execute_batch("PRAGMA user_version=0; UPDATE downloads SET headers_json='[{\"name\":\"Authorization\",\"value\":\"legacy-test-secret\"}]';").unwrap();
        drop(conn);
        let store = Store::open(&config.db_path).unwrap();
        assert!(store.load_headers(&item.id).is_err());
        drop(store);
        let bytes = std::fs::read(&config.db_path).unwrap();
        assert!(!bytes
            .windows(b"legacy-test-secret".len())
            .any(|w| w == b"legacy-test-secret"));
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn torrent_selection_survives_reopen_and_resume_is_atomic() {
        let (root, config, mut item) = fixture();
        item.status = DownloadStatus::Downloading;
        Store::open(&config.db_path)
            .unwrap()
            .insert(&item, &[], &[2, 7])
            .unwrap();
        let store = Store::open(&config.db_path).unwrap();
        assert_eq!(store.torrent_selection(&item.id).unwrap(), Some(vec![2, 7]));
        assert!(store.queue_for_resume(&item.id).unwrap());
        assert!(!store.queue_for_resume(&item.id).unwrap());
        drop(store);
        std::fs::remove_dir_all(root).unwrap();
    }
}
