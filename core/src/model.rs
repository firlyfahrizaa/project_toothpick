use serde::{Deserialize, Serialize};
use thiserror::Error;

#[derive(Debug, Error, uniffi::Error)]
pub enum EngineError {
    #[error("Invalid URL: {detail}")]
    InvalidUrl { detail: String },
    #[error("Network error: {detail}")]
    Network { detail: String },
    #[error("I/O error: {detail}")]
    Io { detail: String },
    #[error("Database error: {detail}")]
    Database { detail: String },
    #[error("Download not found: {id}")]
    NotFound { id: String },
    #[error("Invalid state: {detail}")]
    InvalidState { detail: String },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum DownloadStatus {
    Queued,
    Probing,
    Downloading,
    Paused,
    Completed,
    Failed,
    Cancelled,
}

impl DownloadStatus {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Queued => "queued",
            Self::Probing => "probing",
            Self::Downloading => "downloading",
            Self::Paused => "paused",
            Self::Completed => "completed",
            Self::Failed => "failed",
            Self::Cancelled => "cancelled",
        }
    }

    pub fn from_str(s: &str) -> Self {
        match s {
            "queued" => Self::Queued,
            "probing" => Self::Probing,
            "downloading" => Self::Downloading,
            "paused" => Self::Paused,
            "completed" => Self::Completed,
            "failed" => Self::Failed,
            "cancelled" => Self::Cancelled,
            _ => Self::Failed,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum MediaCategory {
    Video,
    Audio,
    Photo,
    File,
}

impl MediaCategory {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Video => "video",
            Self::Audio => "audio",
            Self::Photo => "photo",
            Self::File => "file",
        }
    }

    pub fn from_str(s: &str) -> Self {
        match s {
            "video" => Self::Video,
            "audio" => Self::Audio,
            "photo" => Self::Photo,
            _ => Self::File,
        }
    }

    pub fn infer(mime: Option<&str>, filename: &str) -> Self {
        if let Some(m) = mime {
            let lower = m.to_ascii_lowercase();
            if lower.starts_with("video/") {
                return Self::Video;
            }
            if lower.starts_with("audio/") {
                return Self::Audio;
            }
            if lower.starts_with("image/") {
                return Self::Photo;
            }
        }
        let ext = filename
            .rsplit('.')
            .next()
            .unwrap_or("")
            .to_ascii_lowercase();
        match ext.as_str() {
            "mp4" | "mkv" | "webm" | "mov" | "avi" | "m4v" | "ts" => Self::Video,
            "mp3" | "m4a" | "opus" | "ogg" | "flac" | "wav" | "aac" => Self::Audio,
            "jpg" | "jpeg" | "png" | "webp" | "gif" | "heic" | "avif" => Self::Photo,
            _ => Self::File,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum Platform {
    TikTok,
    YouTube,
    Reddit,
    TwitterX,
    Instagram,
    Threads,
    Facebook,
    BitTorrent,
    Direct,
    GenericWeb,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TorrentFileEntry {
    pub index: u32,
    pub path: String,
    pub size_bytes: u64,
    pub category: MediaCategory,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TorrentInspection {
    pub source: String,
    pub info_hash: String,
    pub name: String,
    pub total_bytes: u64,
    pub files: Vec<TorrentFileEntry>,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct HttpHeader {
    pub name: String,
    pub value: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MediaAsset {
    pub id: String,
    pub url: String,
    pub filename: String,
    pub mime_type: Option<String>,
    pub category: MediaCategory,
    pub quality_label: String,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub size_bytes: Option<u64>,
    pub is_audio_only: bool,
    pub headers: Vec<HttpHeader>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ExtractedMedia {
    pub platform: Platform,
    pub source_url: String,
    pub title: String,
    pub author: Option<String>,
    pub thumbnail_url: Option<String>,
    pub items: Vec<MediaAsset>,
    pub requires_ytdlp_fallback: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ProbeResult {
    pub url: String,
    pub filename: String,
    pub mime_type: Option<String>,
    pub total_bytes: Option<u64>,
    pub accept_ranges: bool,
    pub category: MediaCategory,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct DownloadItem {
    pub id: String,
    pub url: String,
    pub filename: String,
    pub mime_type: Option<String>,
    pub category: MediaCategory,
    pub save_path: String,
    pub status: DownloadStatus,
    pub downloaded_bytes: u64,
    pub total_bytes: Option<u64>,
    pub speed_bps: u64,
    pub active_segments: u32,
    pub error_message: Option<String>,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ProgressEvent {
    pub id: String,
    pub status: DownloadStatus,
    pub downloaded_bytes: u64,
    pub total_bytes: Option<u64>,
    pub speed_bps: u64,
    pub active_segments: u32,
    pub error_message: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct EngineConfig {
    pub db_path: String,
    pub max_concurrent_downloads: u32,
    pub segments_per_download: u32,
}

#[uniffi::export(callback_interface)]
pub trait ProgressListener: Send + Sync {
    fn on_event(&self, event: ProgressEvent);
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SegmentSnapshot {
    pub start: u64,
    pub end: u64, // inclusive
    pub current: u64,
}
