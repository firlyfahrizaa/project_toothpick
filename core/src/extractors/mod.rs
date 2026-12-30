pub mod meta;
pub mod reddit;
pub mod tiktok;
pub mod twitter;
pub mod youtube;

use reqwest::Client;
use url::Url;

use crate::downloader::{probe_url, sanitize_filename};
use crate::model::{EngineError, ExtractedMedia, HttpHeader, MediaAsset, MediaCategory, Platform};

pub fn detect_platform(raw_url: &str) -> Platform {
    if crate::torrent::is_torrent_source(raw_url) {
        return Platform::BitTorrent;
    }
    let Ok(parsed) = Url::parse(raw_url.trim()) else {
        return Platform::Direct;
    };
    let host = parsed
        .host_str()
        .unwrap_or("")
        .to_ascii_lowercase();
    let host = host.strip_prefix("www.").unwrap_or(&host);

    if host == "tiktok.com"
        || host.ends_with(".tiktok.com")
        || host == "tikwm.com"
    {
        return Platform::TikTok;
    }
    if host == "youtube.com"
        || host.ends_with(".youtube.com")
        || host == "youtu.be"
    {
        return Platform::YouTube;
    }
    if host == "reddit.com"
        || host.ends_with(".reddit.com")
        || host == "redd.it"
        || host == "rxddit.com"
        || host == "vxreddit.com"
    {
        return Platform::Reddit;
    }
    if host == "x.com"
        || host.ends_with(".x.com")
        || host == "twitter.com"
        || host.ends_with(".twitter.com")
        || host == "fxtwitter.com"
        || host == "vxtwitter.com"
    {
        return Platform::TwitterX;
    }
    if host == "instagram.com"
        || host.ends_with(".instagram.com")
        || host == "instagr.am"
    {
        return Platform::Instagram;
    }
    if host == "threads.net"
        || host.ends_with(".threads.net")
        || host == "threads.com"
        || host.ends_with(".threads.com")
    {
        return Platform::Threads;
    }
    if host == "facebook.com"
        || host.ends_with(".facebook.com")
        || host == "fb.watch"
        || host == "fb.com"
    {
        return Platform::Facebook;
    }

    let path_lower = parsed.path().to_ascii_lowercase();
    let direct_exts = [
        ".mp4", ".mkv", ".webm", ".mov", ".mp3", ".m4a", ".opus", ".ogg", ".wav", ".flac",
        ".jpg", ".jpeg", ".png", ".webp", ".gif", ".pdf", ".zip", ".7z", ".rar", ".tar",
        ".gz", ".apk", ".exe", ".iso", ".bin",
    ];
    if direct_exts.iter().any(|ext| path_lower.ends_with(ext)) {
        return Platform::Direct;
    }

    Platform::GenericWeb
}

pub async fn extract_media(client: &Client, raw_url: &str) -> Result<ExtractedMedia, EngineError> {
    extract_impl(client, raw_url, &[], true).await
}

pub async fn extract_media_with_headers(
    client: &Client,
    raw_url: &str,
    extra_headers: &[HttpHeader],
) -> Result<ExtractedMedia, EngineError> {
    // Even an anonymous retry in an account flow must not disclose the link to a mirror.
    extract_impl(client, raw_url, extra_headers, false).await
}

async fn extract_impl(
    client: &Client,
    raw_url: &str,
    extra_headers: &[HttpHeader],
    allow_mirrors: bool,
) -> Result<ExtractedMedia, EngineError> {
    let trimmed = raw_url.trim();
    let platform = detect_platform(trimmed);

    match platform {
        Platform::TikTok => tiktok::extract_with_policy(client, trimmed, allow_mirrors).await,
        Platform::Reddit => reddit::extract_with_policy(client, trimmed, extra_headers, allow_mirrors).await,
        Platform::TwitterX => twitter::extract_with_policy(client, trimmed, extra_headers, allow_mirrors).await,
        Platform::Instagram => meta::extract_instagram(client, trimmed, extra_headers).await,
        Platform::Threads => meta::extract_threads(client, trimmed, extra_headers).await,
        Platform::Facebook => meta::extract_facebook(client, trimmed, extra_headers).await,
        Platform::YouTube => youtube::extract(client, trimmed, extra_headers).await,
        Platform::BitTorrent => Ok(ExtractedMedia {
            platform: Platform::BitTorrent,
            source_url: trimmed.to_string(),
            title: crate::torrent::parse_magnet_display_name(trimmed)
                .unwrap_or_else(|| "BitTorrent Magnet".to_string()),
            author: None,
            thumbnail_url: None,
            items: Vec::new(),
            requires_ytdlp_fallback: false,
        }),
        Platform::Direct => extract_direct(client, trimmed).await,
        Platform::GenericWeb => extract_generic_web(client, trimmed).await,
    }
}

async fn extract_direct(client: &Client, url: &str) -> Result<ExtractedMedia, EngineError> {
    let probe = probe_url(client, url, &[]).await?;
    let label = match probe.total_bytes {
        Some(sz) if sz > 0 => format!("Direct ({:.1} MB)", sz as f64 / 1_048_576.0),
        _ => "Direct File".to_string(),
    };
    let asset = MediaAsset {
        id: "direct_0".to_string(),
        url: probe.url.clone(),
        filename: probe.filename.clone(),
        mime_type: probe.mime_type.clone(),
        category: probe.category,
        quality_label: label,
        width: None,
        height: None,
        size_bytes: probe.total_bytes,
        is_audio_only: probe.category == MediaCategory::Audio,
        headers: Vec::new(),
    };
    Ok(ExtractedMedia {
        platform: Platform::Direct,
        source_url: url.to_string(),
        title: probe.filename,
        author: None,
        thumbnail_url: None,
        items: vec![asset],
        requires_ytdlp_fallback: false,
    })
}

async fn extract_generic_web(client: &Client, url: &str) -> Result<ExtractedMedia, EngineError> {
    // First probe; if non-HTML, treat as Direct file!
    if let Ok(probe) = probe_url(client, url, &[]).await {
        let is_html = probe
            .mime_type
            .as_deref()
            .map(|m| m.to_ascii_lowercase().contains("text/html"))
            .unwrap_or(false);
        if !is_html {
            return Ok(ExtractedMedia {
                platform: Platform::Direct,
                source_url: url.to_string(),
                title: probe.filename.clone(),
                author: None,
                thumbnail_url: None,
                items: vec![MediaAsset {
                    id: "direct_0".to_string(),
                    url: probe.url,
                    filename: probe.filename,
                    mime_type: probe.mime_type,
                    category: probe.category,
                    quality_label: "Direct File".to_string(),
                    width: None,
                    height: None,
                    size_bytes: probe.total_bytes,
                    is_audio_only: probe.category == MediaCategory::Audio,
                    headers: Vec::new(),
                }],
                requires_ytdlp_fallback: false,
            });
        }
    }

    let resp = client.get(url).send().await.map_err(|e| EngineError::Network {
        detail: e.to_string(),
    })?;
    let final_url = resp.url().to_string();
    let html = resp.text().await.map_err(|e| EngineError::Network {
        detail: e.to_string(),
    })?;
    Ok(parse_generic_html(&final_url, &html))
}

pub fn parse_generic_html(source_url: &str, html: &str) -> ExtractedMedia {
    let title = extract_meta_content(html, "og:title")
        .or_else(|| extract_tag_inner(html, "<title>", "</title>"))
        .unwrap_or_else(|| "Web Media".to_string());
    let thumb = extract_meta_content(html, "og:image");
    let mut items = Vec::new();
    let mut seen = std::collections::HashSet::new();

    for key in ["og:video:secure_url", "og:video:url", "og:video", "twitter:player:stream"] {
        if let Some(vurl) = extract_meta_content(html, key) {
            let abs = resolve_relative_url(source_url, &vurl);
            if seen.insert(abs.clone()) {
                items.push(MediaAsset {
                    id: format!("web_vid_{}", items.len()),
                    url: abs,
                    filename: sanitize_filename(format!("{}.mp4", title)),
                    mime_type: Some("video/mp4".to_string()),
                    category: MediaCategory::Video,
                    quality_label: "Web Video".to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: Vec::new(),
                });
            }
        }
    }

    for src in extract_media_src_attrs(html) {
        let abs = resolve_relative_url(source_url, &src);
        if seen.insert(abs.clone()) {
            let cat = MediaCategory::infer(None, &abs);
            let ext = match cat {
                MediaCategory::Video => "mp4",
                MediaCategory::Audio => "mp3",
                MediaCategory::Photo => "jpg",
                MediaCategory::File => "bin",
            };
            items.push(MediaAsset {
                id: format!("web_src_{}", items.len()),
                url: abs,
                filename: sanitize_filename(format!("{}_{}.{}", title, items.len() + 1, ext)),
                mime_type: None,
                category: cat,
                quality_label: match cat {
                    MediaCategory::Video => "Embedded Video".to_string(),
                    MediaCategory::Audio => "Embedded Audio".to_string(),
                    MediaCategory::Photo => "Image".to_string(),
                    MediaCategory::File => "File".to_string(),
                },
                width: None,
                height: None,
                size_bytes: None,
                is_audio_only: cat == MediaCategory::Audio,
                headers: Vec::new(),
            });
        }
    }

    if items.is_empty() {
        if let Some(img) = thumb.clone() {
            let abs = resolve_relative_url(source_url, &img);
            items.push(MediaAsset {
                id: "web_img_0".to_string(),
                url: abs,
                filename: sanitize_filename(format!("{}.jpg", title)),
                mime_type: Some("image/jpeg".to_string()),
                category: MediaCategory::Photo,
                quality_label: "Preview Image".to_string(),
                width: None,
                height: None,
                size_bytes: None,
                is_audio_only: false,
                headers: Vec::new(),
            });
        }
    }

    let needs_fallback = items.is_empty();
    ExtractedMedia {
        platform: Platform::GenericWeb,
        source_url: source_url.to_string(),
        title,
        author: None,
        thumbnail_url: thumb,
        items,
        requires_ytdlp_fallback: needs_fallback,
    }
}

pub fn extract_meta_content(html: &str, key: &str) -> Option<String> {
    let lower = html.to_ascii_lowercase();
    let needles = [
        format!("property=\"{}\"", key.to_ascii_lowercase()),
        format!("name=\"{}\"", key.to_ascii_lowercase()),
        format!("property='{}'", key.to_ascii_lowercase()),
        format!("name='{}'", key.to_ascii_lowercase()),
    ];
    for needle in &needles {
        if let Some(pos) = lower.find(needle) {
            let tag_start = lower[..pos].rfind('<')?;
            let tag_end = lower[pos..].find('>')? + pos;
            let tag = &html[tag_start..=tag_end];
            if let Some(val) = extract_attr(tag, "content") {
                let decoded = html_unescape(&val);
                if !decoded.is_empty() {
                    return Some(decoded);
                }
            }
        }
    }
    None
}

pub fn extract_attr(tag: &str, attr: &str) -> Option<String> {
    let lower = tag.to_ascii_lowercase();
    for quote in ['"', '\''] {
        let pattern = format!("{}={}", attr.to_ascii_lowercase(), quote);
        if let Some(idx) = lower.find(&pattern) {
            let start = idx + pattern.len();
            let rest = &tag[start..];
            if let Some(end) = rest.find(quote) {
                return Some(rest[..end].to_string());
            }
        }
    }
    None
}

pub fn extract_tag_inner(html: &str, open: &str, close: &str) -> Option<String> {
    let lower = html.to_ascii_lowercase();
    let start = lower.find(&open.to_ascii_lowercase())? + open.len();
    let end = lower[start..].find(&close.to_ascii_lowercase())? + start;
    let text = html_unescape(html[start..end].trim());
    if text.is_empty() { None } else { Some(text) }
}

fn extract_media_src_attrs(html: &str) -> Vec<String> {
    let mut out = Vec::new();
    let lower = html.to_ascii_lowercase();
    for tag_name in ["<video", "<source", "<audio"] {
        let mut cursor = 0;
        while let Some(pos) = lower[cursor..].find(tag_name) {
            let abs_pos = cursor + pos;
            let Some(end) = lower[abs_pos..].find('>') else {
                break;
            };
            let tag = &html[abs_pos..=abs_pos + end];
            if let Some(src) = extract_attr(tag, "src") {
                let cleaned = html_unescape(src.trim());
                if cleaned.starts_with("http://") || cleaned.starts_with("https://") || cleaned.starts_with('/') {
                    out.push(cleaned);
                }
            }
            cursor = abs_pos + end + 1;
        }
    }
    out
}

pub fn resolve_relative_url(base: &str, candidate: &str) -> String {
    if candidate.starts_with("http://") || candidate.starts_with("https://") {
        return candidate.to_string();
    }
    Url::parse(base)
        .ok()
        .and_then(|b| b.join(candidate).ok())
        .map(|u| u.to_string())
        .unwrap_or_else(|| candidate.to_string())
}

pub fn html_unescape(s: &str) -> String {
    s.replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("\\u0026", "&")
        .replace("\\/", "/")
}

pub fn unescape_json_url(s: &str) -> String {
    s.replace("\\u0026", "&")
        .replace("\\u002F", "/")
        .replace("\\u002f", "/")
        .replace("\\/", "/")
}
