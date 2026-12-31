use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use futures_util::StreamExt;
use reqwest::header::{
    HeaderMap, HeaderName, HeaderValue, ACCEPT_RANGES, CONTENT_DISPOSITION, CONTENT_LENGTH,
    CONTENT_RANGE, CONTENT_TYPE, RANGE,
};
use reqwest::{Client, StatusCode};
use tokio::fs::{File, OpenOptions};
use tokio::io::{AsyncSeekExt, AsyncWriteExt, BufWriter, SeekFrom};
use tokio_util::sync::CancellationToken;
use url::Url;

use crate::model::{EngineError, HttpHeader, MediaCategory, ProbeResult, SegmentSnapshot};

pub fn to_header_map(headers: &[HttpHeader]) -> HeaderMap {
    let mut map = HeaderMap::new();
    for h in headers {
        // Preview metadata carries signed CDN URLs and must never be sent as HTTP headers.
        if h.name.to_ascii_lowercase().starts_with("x-preview-") {
            continue;
        }
        if let (Ok(name), Ok(val)) = (
            HeaderName::from_bytes(h.name.as_bytes()),
            HeaderValue::from_str(&h.value),
        ) {
            map.insert(name, val);
        }
    }
    map
}

const MIN_SEGMENTED_SIZE: u64 = 1024 * 1024; // 1 MiB
const MIN_STEAL_REMAINING: u64 = 512 * 1024; // 512 KiB
const WRITE_BUFFER_BYTES: usize = 256 * 1024; // 256 KiB per worker
const MAX_RETRIES: u32 = 3;

pub fn build_http_client() -> Result<Client, EngineError> {
    Client::builder()
        .user_agent("Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36 Toothpick/0.1")
        .pool_max_idle_per_host(32)
        .pool_idle_timeout(Duration::from_secs(60))
        .tcp_keepalive(Duration::from_secs(30))
        .tcp_nodelay(true)
        .connect_timeout(Duration::from_secs(15))
        .build()
        .map_err(|e| EngineError::Network {
            detail: e.to_string(),
        })
}

pub async fn probe_url(
    client: &Client,
    raw_url: &str,
    extra_headers: &[HttpHeader],
) -> Result<ProbeResult, EngineError> {
    let parsed = Url::parse(raw_url).map_err(|e| EngineError::InvalidUrl {
        detail: e.to_string(),
    })?;
    if parsed.scheme() != "http" && parsed.scheme() != "https" {
        return Err(EngineError::InvalidUrl {
            detail: format!("Unsupported scheme: {}", parsed.scheme()),
        });
    }

    let hdr_map = to_header_map(extra_headers);
    let mut total_bytes: Option<u64> = None;
    let mut accept_ranges = false;
    let mut mime_type: Option<String> = None;
    let mut cd_filename: Option<String> = None;
    let mut final_url = raw_url.to_string();

    let head_resp = client.head(raw_url).headers(hdr_map.clone()).send().await;
    let need_range_fallback = match head_resp {
        Ok(resp) if resp.status().is_success() => {
            final_url = resp.url().to_string();
            let headers = resp.headers();
            total_bytes = headers
                .get(CONTENT_LENGTH)
                .and_then(|v| v.to_str().ok())
                .and_then(|s| s.parse::<u64>().ok());
            accept_ranges = headers
                .get(ACCEPT_RANGES)
                .and_then(|v| v.to_str().ok())
                .map(|s| s.eq_ignore_ascii_case("bytes"))
                .unwrap_or(false);
            mime_type = headers
                .get(CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .map(|s| s.split(';').next().unwrap_or(s).trim().to_string());
            cd_filename = headers
                .get(CONTENT_DISPOSITION)
                .and_then(|v| v.to_str().ok())
                .and_then(parse_content_disposition_filename);
            total_bytes.is_none() || !accept_ranges
        }
        _ => true,
    };

    if need_range_fallback {
        let resp = client
            .get(&final_url)
            .headers(hdr_map)
            .header(RANGE, "bytes=0-0")
            .send()
            .await
            .map_err(|e| EngineError::Network {
                detail: e.to_string(),
            })?;
        if !matches!(resp.status(), StatusCode::OK | StatusCode::PARTIAL_CONTENT) {
            return Err(EngineError::Network {
                detail: format!("HTTP {}", resp.status()),
            });
        }
        final_url = resp.url().to_string();
        let headers = resp.headers();
        if resp.status() == StatusCode::PARTIAL_CONTENT {
            accept_ranges = true;
            if let Some(cr) = headers
                .get(CONTENT_RANGE)
                .and_then(|v| v.to_str().ok())
                .and_then(parse_content_range_total)
            {
                total_bytes = Some(cr);
            }
        } else if total_bytes.is_none() {
            total_bytes = headers
                .get(CONTENT_LENGTH)
                .and_then(|v| v.to_str().ok())
                .and_then(|s| s.parse::<u64>().ok());
        }
        if mime_type.is_none() {
            mime_type = headers
                .get(CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .map(|s| s.split(';').next().unwrap_or(s).trim().to_string());
        }
        if cd_filename.is_none() {
            cd_filename = headers
                .get(CONTENT_DISPOSITION)
                .and_then(|v| v.to_str().ok())
                .and_then(parse_content_disposition_filename);
        }
    }

    let filename = sanitize_filename(
        cd_filename
            .or_else(|| filename_from_url(&final_url))
            .unwrap_or_else(|| "download.bin".to_string()),
    );
    let category = MediaCategory::infer(mime_type.as_deref(), &filename);

    Ok(ProbeResult {
        url: final_url,
        filename,
        mime_type,
        total_bytes,
        accept_ranges,
        category,
    })
}

pub fn parse_content_disposition_filename(header: &str) -> Option<String> {
    for part in header.split(';').skip(1) {
        let trimmed = part.trim();
        let lower = trimmed.to_ascii_lowercase();
        if lower.starts_with("filename*=") {
            let val = trimmed[10..].trim().trim_matches('"');
            let raw = val.split("''").nth(1).unwrap_or(val);
            if let Ok(decoded) = percent_decode(raw) {
                if !decoded.is_empty() {
                    return Some(decoded);
                }
            }
        } else if lower.starts_with("filename=") {
            let val = trimmed[9..].trim().trim_matches('"');
            if !val.is_empty() {
                return Some(val.to_string());
            }
        }
    }
    None
}

fn percent_decode(input: &str) -> Result<String, std::string::FromUtf8Error> {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8(out)
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn parse_content_range_total(header: &str) -> Option<u64> {
    header.rsplit('/').next()?.trim().parse::<u64>().ok()
}

fn parse_content_range_start(header: &str) -> Option<u64> {
    let rest = header.trim().strip_prefix("bytes ")?.trim();
    let range_part = rest.split('/').next()?;
    range_part.split('-').next()?.trim().parse::<u64>().ok()
}

fn filename_from_url(raw: &str) -> Option<String> {
    let parsed = Url::parse(raw).ok()?;
    let seg = parsed.path_segments()?.rfind(|s| !s.is_empty())?;
    let decoded = percent_decode(seg).unwrap_or_else(|_| seg.to_string());
    if decoded.is_empty() {
        None
    } else {
        Some(decoded)
    }
}

pub fn sanitize_filename(name: String) -> String {
    let cleaned: String = name
        .chars()
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' | '\0' => '_',
            c if c.is_control() => '_',
            c => c,
        })
        .collect();
    let trimmed = cleaned.trim().trim_matches('.');
    if trimmed.is_empty() {
        "download.bin".to_string()
    } else {
        trimmed.chars().take(180).collect()
    }
}

struct LiveSegment {
    start: u64,
    end: AtomicU64,     // inclusive
    current: AtomicU64, // next byte to write
    claimed: AtomicBool,
}

impl LiveSegment {
    fn snapshot(&self) -> SegmentSnapshot {
        SegmentSnapshot {
            start: self.start,
            end: self.end.load(Ordering::Acquire),
            current: self.current.load(Ordering::Acquire),
        }
    }

    fn is_done(&self) -> bool {
        self.current.load(Ordering::Acquire) > self.end.load(Ordering::Acquire)
    }

    fn remaining(&self) -> u64 {
        let cur = self.current.load(Ordering::Acquire);
        let end = self.end.load(Ordering::Acquire);
        if cur > end {
            0
        } else {
            end - cur + 1
        }
    }
}

pub struct DownloadCallbacks {
    pub on_progress:
        Box<dyn Fn(u64, Option<u64>, u64, u32, Option<Vec<SegmentSnapshot>>) + Send + Sync>,
}

pub async fn download_file(
    client: Client,
    url: String,
    save_path: String,
    total_bytes: Option<u64>,
    accept_ranges: bool,
    segments_count: u32,
    resume_segments: Option<Vec<SegmentSnapshot>>,
    extra_headers: Vec<HttpHeader>,
    cancel: CancellationToken,
    callbacks: DownloadCallbacks,
) -> Result<u64, EngineError> {
    if let Some(parent) = Path::new(&save_path).parent() {
        if !parent.as_os_str().is_empty() {
            tokio::fs::create_dir_all(parent)
                .await
                .map_err(|e| EngineError::Io {
                    detail: e.to_string(),
                })?;
        }
    }

    let hdr_map = Arc::new(to_header_map(&extra_headers));
    let callbacks = Arc::new(callbacks);
    let worker_count = segments_count.clamp(1, 16);
    if accept_ranges {
        if let Some(total) = total_bytes {
            if total >= MIN_SEGMENTED_SIZE && worker_count > 1 {
                return download_segmented(
                    client,
                    url,
                    save_path,
                    total,
                    worker_count,
                    resume_segments,
                    hdr_map,
                    cancel,
                    callbacks,
                )
                .await;
            }
        }
    }

    download_single_stream(
        client,
        url,
        save_path,
        total_bytes,
        accept_ranges && resume_segments.is_none(),
        hdr_map,
        cancel,
        callbacks,
    )
    .await
}

fn valid_snapshot(snaps: &mut [SegmentSnapshot], total: u64) -> bool {
    snaps.sort_unstable_by_key(|s| s.start);
    let mut next = 0;
    for s in snaps {
        if s.start != next
            || s.end < s.start
            || s.end >= total
            || !(s.start..=s.end + 1).contains(&s.current)
        {
            return false;
        }
        next = s.end + 1;
    }
    next == total && total > 0
}

async fn download_segmented(
    client: Client,
    url: String,
    save_path: String,
    total_bytes: u64,
    worker_count: u32,
    resume_segments: Option<Vec<SegmentSnapshot>>,
    extra_headers: Arc<HeaderMap>,
    cancel: CancellationToken,
    callbacks: Arc<DownloadCallbacks>,
) -> Result<u64, EngineError> {
    // Pre-allocate file without truncating if resuming
    let file = OpenOptions::new()
        .create(true)
        .read(true)
        .write(true)
        .open(&save_path)
        .await
        .map_err(|e| EngineError::Io {
            detail: e.to_string(),
        })?;
    let meta = file.metadata().await.map_err(|e| EngineError::Io {
        detail: e.to_string(),
    })?;
    if meta.len() != total_bytes {
        file.set_len(total_bytes)
            .await
            .map_err(|e| EngineError::Io {
                detail: e.to_string(),
            })?;
    }
    drop(file);

    let resume_segments = resume_segments
        .and_then(|mut snaps| valid_snapshot(&mut snaps, total_bytes).then_some(snaps));
    let initial_segments: Vec<Arc<LiveSegment>> = match resume_segments {
        Some(snaps) if meta.len() == total_bytes => snaps
            .into_iter()
            .map(|s| {
                Arc::new(LiveSegment {
                    start: s.start,
                    end: AtomicU64::new(s.end),
                    current: AtomicU64::new(s.current),
                    claimed: AtomicBool::new(false),
                })
            })
            .collect(),
        _ => {
            let chunk = total_bytes / worker_count as u64;
            (0..worker_count)
                .map(|i| {
                    let start = i as u64 * chunk;
                    let end = if i == worker_count - 1 {
                        total_bytes - 1
                    } else {
                        (i as u64 + 1) * chunk - 1
                    };
                    Arc::new(LiveSegment {
                        start,
                        end: AtomicU64::new(end),
                        current: AtomicU64::new(start),
                        claimed: AtomicBool::new(false),
                    })
                })
                .collect()
        }
    };

    let already_done: u64 = initial_segments
        .iter()
        .map(|s| s.current.load(Ordering::Acquire).saturating_sub(s.start))
        .sum();
    let total_downloaded = Arc::new(AtomicU64::new(already_done));
    let active_workers = Arc::new(AtomicU32::new(0));
    let segments = Arc::new(Mutex::new(initial_segments));
    let range_unsupported = Arc::new(AtomicBool::new(false));
    let seg_cancel = cancel.child_token();

    // Progress ticker task
    let ticker_cancel = seg_cancel.child_token();
    let ticker_done = Arc::new(AtomicBool::new(false));
    let ticker_handle = {
        let total_downloaded = Arc::clone(&total_downloaded);
        let active_workers = Arc::clone(&active_workers);
        let segments = Arc::clone(&segments);
        let callbacks = Arc::clone(&callbacks);
        let ticker_done = Arc::clone(&ticker_done);
        tokio::spawn(async move {
            let mut last_bytes = total_downloaded.load(Ordering::Acquire);
            let mut last_time = Instant::now();
            let mut ema_speed: f64 = 0.0;
            let mut tick_count: u32 = 0;

            loop {
                tokio::select! {
                    _ = ticker_cancel.cancelled() => break,
                    _ = tokio::time::sleep(Duration::from_millis(200)) => {}
                }
                if ticker_done.load(Ordering::Acquire) {
                    break;
                }
                let now = Instant::now();
                let cur_bytes = total_downloaded.load(Ordering::Acquire);
                let dt = now.duration_since(last_time).as_secs_f64().max(0.001);
                let inst_speed = cur_bytes.saturating_sub(last_bytes) as f64 / dt;
                ema_speed = if ema_speed == 0.0 {
                    inst_speed
                } else {
                    0.35 * inst_speed + 0.65 * ema_speed
                };
                last_bytes = cur_bytes;
                last_time = now;
                tick_count = tick_count.wrapping_add(1);

                // Persist segment snapshot every ~1s (5 ticks)
                let snap = if tick_count % 5 == 0 {
                    segments
                        .lock()
                        .ok()
                        .map(|g| g.iter().map(|s| s.snapshot()).collect())
                } else {
                    None
                };

                (callbacks.on_progress)(
                    cur_bytes,
                    Some(total_bytes),
                    ema_speed as u64,
                    active_workers.load(Ordering::Acquire),
                    snap,
                );
            }
        })
    };

    let mut handles = Vec::with_capacity(worker_count as usize);
    for _ in 0..worker_count {
        let client = client.clone();
        let url = url.clone();
        let save_path = save_path.clone();
        let segments = Arc::clone(&segments);
        let total_downloaded = Arc::clone(&total_downloaded);
        let active_workers = Arc::clone(&active_workers);
        let extra_headers = Arc::clone(&extra_headers);
        let range_unsupported = Arc::clone(&range_unsupported);
        let seg_cancel = seg_cancel.clone();

        handles.push(tokio::spawn(async move {
            worker_loop(
                client,
                url,
                save_path,
                segments,
                total_downloaded,
                active_workers,
                extra_headers,
                range_unsupported,
                seg_cancel,
            )
            .await
        }));
    }

    let mut first_err: Option<EngineError> = None;
    for handle in handles {
        match handle.await {
            Ok(Ok(())) => {}
            Ok(Err(e)) => {
                if first_err.is_none() {
                    first_err = Some(e);
                }
                seg_cancel.cancel();
            }
            Err(join_err) => {
                if first_err.is_none() {
                    first_err = Some(EngineError::Io {
                        detail: join_err.to_string(),
                    });
                }
                seg_cancel.cancel();
            }
        }
    }

    ticker_done.store(true, Ordering::Release);
    let _ = ticker_handle.await;

    // If CDN ignored Range (returned 200 OK or mismatched Content-Range), fall back to clean single-stream
    if range_unsupported.load(Ordering::Acquire) && !cancel.is_cancelled() {
        (callbacks.on_progress)(0, Some(total_bytes), 0, 1, Some(Vec::new()));
        let _ = tokio::fs::remove_file(&save_path).await;
        return download_single_stream(
            client,
            url,
            save_path,
            Some(total_bytes),
            false,
            extra_headers,
            cancel,
            callbacks,
        )
        .await;
    }

    let final_snap: Vec<SegmentSnapshot> = segments
        .lock()
        .map(|g| g.iter().map(|s| s.snapshot()).collect())
        .unwrap_or_default();
    let final_bytes = total_downloaded.load(Ordering::Acquire);
    (callbacks.on_progress)(final_bytes, Some(total_bytes), 0, 0, Some(final_snap));

    if let Some(err) = first_err {
        return Err(err);
    }

    if !cancel.is_cancelled() && !segments.lock().is_ok_and(|g| g.iter().all(|s| s.is_done())) {
        return Err(EngineError::Network {
            detail: "Incomplete segmented download".into(),
        });
    }
    Ok(final_bytes)
}

fn acquire_or_steal_segment(
    segments: &Arc<Mutex<Vec<Arc<LiveSegment>>>>,
) -> Option<Arc<LiveSegment>> {
    let mut guard = segments.lock().ok()?;

    // 1. Pick any unclaimed incomplete segment
    for seg in guard.iter() {
        if !seg.is_done() && !seg.claimed.swap(true, Ordering::AcqRel) {
            return Some(Arc::clone(seg));
        }
    }

    // 2. Work-stealing: split largest active segment in half if remaining > MIN_STEAL_REMAINING
    let mut best: Option<(usize, u64)> = None;
    for (idx, seg) in guard.iter().enumerate() {
        let rem = seg.remaining();
        if rem > MIN_STEAL_REMAINING {
            if best.map(|(_, b)| rem > b).unwrap_or(true) {
                best = Some((idx, rem));
            }
        }
    }

    if let Some((idx, _)) = best {
        let victim = &guard[idx];
        let cur = victim.current.load(Ordering::Acquire);
        let old_end = victim.end.load(Ordering::Acquire);
        if old_end > cur && (old_end - cur) > MIN_STEAL_REMAINING {
            let mid = cur + (old_end - cur) / 2;
            // Shrink victim's end atomically
            if victim
                .end
                .compare_exchange(old_end, mid, Ordering::AcqRel, Ordering::Acquire)
                .is_ok()
            {
                let stolen = Arc::new(LiveSegment {
                    start: mid + 1,
                    end: AtomicU64::new(old_end),
                    current: AtomicU64::new(mid + 1),
                    claimed: AtomicBool::new(true),
                });
                guard.push(Arc::clone(&stolen));
                return Some(stolen);
            }
        }
    }

    None
}

async fn worker_loop(
    client: Client,
    url: String,
    save_path: String,
    segments: Arc<Mutex<Vec<Arc<LiveSegment>>>>,
    total_downloaded: Arc<AtomicU64>,
    active_workers: Arc<AtomicU32>,
    extra_headers: Arc<HeaderMap>,
    range_unsupported: Arc<AtomicBool>,
    cancel: CancellationToken,
) -> Result<(), EngineError> {
    let mut file = OpenOptions::new()
        .write(true)
        .open(&save_path)
        .await
        .map_err(|e| EngineError::Io {
            detail: e.to_string(),
        })?;

    loop {
        if cancel.is_cancelled() {
            return Ok(());
        }
        let Some(seg) = acquire_or_steal_segment(&segments) else {
            return Ok(());
        };

        active_workers.fetch_add(1, Ordering::AcqRel);
        let result = download_segment_with_retries(
            &client,
            &url,
            &mut file,
            &seg,
            &total_downloaded,
            &active_workers,
            &extra_headers,
            &cancel,
        )
        .await;
        active_workers.fetch_sub(1, Ordering::AcqRel);
        seg.claimed.store(false, Ordering::Release);

        match result {
            Ok(WorkerOutcome::Done) => {}
            Ok(WorkerOutcome::BackoffRetire) => return Ok(()),
            Ok(WorkerOutcome::RangeUnsupported) => {
                range_unsupported.store(true, Ordering::Release);
                cancel.cancel();
                return Ok(());
            }
            Err(e) => return Err(e),
        }
    }
}

enum WorkerOutcome {
    Done,
    BackoffRetire,
    RangeUnsupported,
}

async fn download_segment_with_retries(
    client: &Client,
    url: &str,
    file: &mut File,
    seg: &LiveSegment,
    total_downloaded: &AtomicU64,
    active_workers: &AtomicU32,
    extra_headers: &HeaderMap,
    cancel: &CancellationToken,
) -> Result<WorkerOutcome, EngineError> {
    let mut attempt = 0u32;

    loop {
        if cancel.is_cancelled() || seg.is_done() {
            return Ok(WorkerOutcome::Done);
        }

        let start_offset = seg.current.load(Ordering::Acquire);
        let end_offset = seg.end.load(Ordering::Acquire);
        if start_offset > end_offset {
            return Ok(WorkerOutcome::Done);
        }

        let range_header = format!("bytes={}-{}", start_offset, end_offset);
        let req_fut = client
            .get(url)
            .headers(extra_headers.clone())
            .header(RANGE, range_header)
            .send();

        let resp = tokio::select! {
            _ = cancel.cancelled() => return Ok(WorkerOutcome::Done),
            r = req_fut => r,
        };

        match resp {
            Ok(r)
                if r.status() == StatusCode::TOO_MANY_REQUESTS
                    || r.status() == StatusCode::SERVICE_UNAVAILABLE =>
            {
                // Adaptive concurrency backoff: retire extra workers if > 1 active
                if active_workers.load(Ordering::Acquire) > 1 {
                    return Ok(WorkerOutcome::BackoffRetire);
                }
                attempt += 1;
                if attempt > MAX_RETRIES {
                    return Err(EngineError::Network {
                        detail: format!("HTTP {} after retries", r.status()),
                    });
                }
                tokio::time::sleep(Duration::from_millis(500 * attempt as u64)).await;
                continue;
            }
            Ok(r) if r.status() == StatusCode::PARTIAL_CONTENT || r.status().is_success() => {
                // Guard against CDNs that ignore Range and return 200 OK from byte 0
                if r.status() != StatusCode::PARTIAL_CONTENT {
                    return Ok(WorkerOutcome::RangeUnsupported);
                }
                if r.headers()
                    .get(CONTENT_RANGE)
                    .and_then(|v| v.to_str().ok())
                    .and_then(parse_content_range_start)
                    != Some(start_offset)
                {
                    return Ok(WorkerOutcome::RangeUnsupported);
                }
                file.seek(SeekFrom::Start(start_offset))
                    .await
                    .map_err(|e| EngineError::Io {
                        detail: e.to_string(),
                    })?;
                let mut writer = BufWriter::with_capacity(WRITE_BUFFER_BYTES, &mut *file);
                let mut stream = r.bytes_stream();
                let mut cur = start_offset;
                let mut stream_failed = false;

                loop {
                    let next_chunk = tokio::select! {
                        _ = cancel.cancelled() => {
                            let _ = writer.flush().await;
                            return Ok(WorkerOutcome::Done);
                        }
                        chunk = stream.next() => chunk,
                    };

                    let Some(chunk_res) = next_chunk else {
                        break;
                    };

                    let bytes = match chunk_res {
                        Ok(b) => b,
                        Err(_) => {
                            stream_failed = true;
                            break;
                        }
                    };

                    // Respect dynamic work-stealing end boundary
                    let current_end = seg.end.load(Ordering::Acquire);
                    if cur > current_end {
                        break;
                    }
                    let max_take = (current_end - cur + 1) as usize;
                    let slice = if bytes.len() > max_take {
                        &bytes[..max_take]
                    } else {
                        &bytes[..]
                    };

                    writer.write_all(slice).await.map_err(|e| EngineError::Io {
                        detail: e.to_string(),
                    })?;
                    let written = slice.len() as u64;
                    cur += written;
                    seg.current.store(cur, Ordering::Release);
                    total_downloaded.fetch_add(written, Ordering::AcqRel);

                    if cur > current_end {
                        break;
                    }
                }

                writer.flush().await.map_err(|e| EngineError::Io {
                    detail: e.to_string(),
                })?;

                if !stream_failed && seg.is_done() {
                    return Ok(WorkerOutcome::Done);
                }
                attempt += 1;
                if attempt > MAX_RETRIES {
                    return Err(EngineError::Network {
                        detail: "Stream interrupted after retries".to_string(),
                    });
                }
                tokio::time::sleep(Duration::from_millis(400 * attempt as u64)).await;
            }
            Ok(r) => {
                return Err(EngineError::Network {
                    detail: format!("Unexpected HTTP {}", r.status()),
                });
            }
            Err(e) => {
                attempt += 1;
                if attempt > MAX_RETRIES {
                    return Err(EngineError::Network {
                        detail: e.to_string(),
                    });
                }
                tokio::time::sleep(Duration::from_millis(400 * attempt as u64)).await;
            }
        }
    }
}

async fn download_single_stream(
    client: Client,
    url: String,
    save_path: String,
    total_bytes: Option<u64>,
    accept_ranges: bool,
    extra_headers: Arc<HeaderMap>,
    cancel: CancellationToken,
    callbacks: Arc<DownloadCallbacks>,
) -> Result<u64, EngineError> {
    let existing_len = if accept_ranges {
        tokio::fs::metadata(&save_path)
            .await
            .map(|m| m.len())
            .unwrap_or(0)
    } else {
        0
    };

    if let Some(total) = total_bytes {
        if accept_ranges && existing_len == total && total > 0 {
            (callbacks.on_progress)(total, Some(total), 0, 0, None);
            return Ok(total);
        }
    }

    let mut req = client.get(&url).headers((*extra_headers).clone());
    let mut resume_offset = 0u64;
    if accept_ranges && existing_len > 0 {
        req = req.header(RANGE, format!("bytes={}-", existing_len));
        resume_offset = existing_len;
    }

    let resp = tokio::select! {
        _ = cancel.cancelled() => return Ok(resume_offset),
        r = req.send() => r.map_err(|e| EngineError::Network { detail: e.to_string() })?,
    };

    if !matches!(resp.status(), StatusCode::OK | StatusCode::PARTIAL_CONTENT) {
        return Err(EngineError::Network {
            detail: format!("HTTP {}", resp.status()),
        });
    }

    let resp_status = resp.status();
    let resp_content_length = resp.content_length();
    if resp_content_length == Some(0) && total_bytes.is_some_and(|size| size > 0) {
        return Err(EngineError::Network {
            detail: "Empty response from server".into(),
        });
    }
    let resp_content_range_total = resp
        .headers()
        .get(CONTENT_RANGE)
        .and_then(|v| v.to_str().ok())
        .and_then(parse_content_range_total);

    let (mut downloaded, expected_total) = if resp_status == StatusCode::PARTIAL_CONTENT {
        let range = resp
            .headers()
            .get(CONTENT_RANGE)
            .and_then(|v| v.to_str().ok());
        if range.and_then(parse_content_range_start) != Some(resume_offset)
            || (total_bytes.is_some() && resp_content_range_total != total_bytes)
        {
            return Err(EngineError::Network {
                detail: "Invalid resume Content-Range".into(),
            });
        }
        (resume_offset, resp_content_range_total.or(total_bytes))
    } else {
        // Fresh 200 OK full response: trust the actual GET Content-Length (if uncompressed and known)
        // rather than rejecting valid CDN responses whose HEAD/Range probe size differed.
        (0u64, resp_content_length)
    };

    let display_total = expected_total.or(total_bytes);

    let file = if downloaded > 0 {
        OpenOptions::new()
            .create(true)
            .append(true)
            .open(&save_path)
            .await
    } else {
        OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(&save_path)
            .await
    }
    .map_err(|e| EngineError::Io {
        detail: e.to_string(),
    })?;

    let mut writer = BufWriter::with_capacity(WRITE_BUFFER_BYTES, file);
    let mut stream = resp.bytes_stream();
    let mut last_tick = Instant::now();
    let mut last_bytes = downloaded;

    loop {
        let next = tokio::select! {
            _ = cancel.cancelled() => {
                let _ = writer.flush().await;
                (callbacks.on_progress)(downloaded, display_total, 0, 0, None);
                return Ok(downloaded);
            }
            c = stream.next() => c,
        };

        let Some(chunk_res) = next else {
            break;
        };
        let chunk = chunk_res.map_err(|e| EngineError::Network {
            detail: e.to_string(),
        })?;
        writer
            .write_all(&chunk)
            .await
            .map_err(|e| EngineError::Io {
                detail: e.to_string(),
            })?;
        downloaded += chunk.len() as u64;

        let now = Instant::now();
        if now.duration_since(last_tick) >= Duration::from_millis(200) {
            let dt = now.duration_since(last_tick).as_secs_f64().max(0.001);
            let speed = (downloaded.saturating_sub(last_bytes) as f64 / dt) as u64;
            (callbacks.on_progress)(downloaded, display_total, speed, 1, None);
            last_tick = now;
            last_bytes = downloaded;
        }
    }

    writer.flush().await.map_err(|e| EngineError::Io {
        detail: e.to_string(),
    })?;
    if let Some(expected) = expected_total {
        if downloaded != expected {
            return Err(EngineError::Network {
                detail: format!(
                    "Incomplete download ({} of {} bytes received)",
                    downloaded, expected
                ),
            });
        }
    }
    if downloaded == 0 && total_bytes.is_some_and(|expected| expected > 0) {
        return Err(EngineError::Network {
            detail: "Empty response from server".into(),
        });
    }
    let final_total = expected_total.or(if downloaded > 0 { Some(downloaded) } else { total_bytes });
    (callbacks.on_progress)(downloaded, final_total, 0, 0, None);
    Ok(downloaded)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_stale_or_overlapping_resume_ranges() {
        let mut parts = [
            SegmentSnapshot {
                start: 5,
                end: 9,
                current: 10,
            },
            SegmentSnapshot {
                start: 0,
                end: 4,
                current: 2,
            },
        ];
        assert!(valid_snapshot(&mut parts, 10));
        assert!(!valid_snapshot(&mut parts, 11));
        parts[1].start = 4;
        assert!(!valid_snapshot(&mut parts, 10));
    }

    #[test]
    fn parses_content_range_start_and_total() {
        assert_eq!(
            parse_content_range_start("bytes 1024-2047/4096"),
            Some(1024)
        );
        assert_eq!(parse_content_range_start("bytes 0-0/999"), Some(0));
        assert_eq!(parse_content_range_start("bytes */4096"), None);
        assert_eq!(
            parse_content_range_total("bytes 1024-2047/4096"),
            Some(4096)
        );
    }

    #[tokio::test]
    async fn single_stream_accepts_complete_get_when_size_differs_from_probe() {
        check_single_stream(b"complete-video-payload-with-different-length", 999_999, true).await;
    }

    #[tokio::test]
    async fn single_stream_rejects_empty_get_for_nonempty_probe() {
        check_single_stream(b"", 100, false).await;
        check_single_stream(b"", 0, true).await;
    }

    async fn check_single_stream(body: &'static [u8], probe: u64, success: bool) {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            let (mut sock, _) = listener.accept().await.unwrap();
            let mut buf = [0u8; 1024];
            let _ = sock.read(&mut buf).await;
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                body.len()
            );
            sock.write_all(resp.as_bytes()).await.unwrap();
            sock.write_all(body).await.unwrap();
            sock.shutdown().await.unwrap();
        });

        let client = build_http_client().unwrap();
        let tmp = std::env::temp_dir()
            .join(format!("tp_probe_diff_{}_{probe}.bin", std::process::id()));
        let got = download_single_stream(
            client,
            format!("http://{}/video.mp4", addr),
            tmp.to_string_lossy().to_string(),
            Some(probe),
            false,
            Arc::new(HeaderMap::new()),
            CancellationToken::new(),
            Arc::new(DownloadCallbacks {
                on_progress: Box::new(|_, _, _, _, _| {}),
            }),
        )
        .await;

        server.await.unwrap();
        if success {
            assert_eq!(got.unwrap(), body.len() as u64);
            assert_eq!(tokio::fs::read(&tmp).await.unwrap(), body);
        } else {
            assert!(matches!(got, Err(EngineError::Network { .. })));
        }
        let _ = tokio::fs::remove_file(&tmp).await;
    }
}
