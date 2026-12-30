use std::collections::HashSet;
use std::time::Duration;

use reqwest::Client;
use serde_json::Value;
use url::Url;

use crate::downloader::sanitize_filename;
use crate::extractors::{extract_meta_content, html_unescape, unescape_json_url};
use crate::model::{EngineError, ExtractedMedia, HttpHeader, MediaAsset, MediaCategory, Platform};

const REDDIT_API_UA: &str = "android:com.toothpick.downloader:v0.1 (by /u/toothpick_app)";
const DESKTOP_CHROME_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";
const EMBED_BOT_UA: &str = "Mozilla/5.0 (compatible; Discordbot/2.0; +https://discordapp.com)";

fn find_cookie(extra_headers: &[HttpHeader]) -> Option<&str> {
    extra_headers
        .iter()
        .find(|h| h.name.eq_ignore_ascii_case("cookie") && !h.value.trim().is_empty())
        .map(|h| h.value.as_str())
}

pub async fn extract(
    client: &Client,
    raw_url: &str,
    extra_headers: &[HttpHeader],
) -> Result<ExtractedMedia, EngineError> {
    extract_with_policy(client, raw_url, extra_headers, extra_headers.is_empty()).await
}

pub(super) async fn extract_with_policy(
    client: &Client,
    raw_url: &str,
    extra_headers: &[HttpHeader],
    allow_mirrors: bool,
) -> Result<ExtractedMedia, EngineError> {
    let parsed = Url::parse(raw_url.trim()).map_err(|e| EngineError::InvalidUrl {
        detail: e.to_string(),
    })?;
    let cookie = find_cookie(extra_headers).filter(|_| trusted_reddit_url(&parsed));
    let needs_redirect = parsed.host_str().unwrap_or("").contains("redd.it")
        || parsed.path().contains("/s/");

    let canonical = if needs_redirect {
        resolve_reddit_redirect(client, raw_url.trim(), cookie)
            .await
            .filter(trusted_reddit_url)
            .unwrap_or(parsed)
    } else {
        parsed
    };

    // 1. Primary: when logged in, try authenticated www.reddit.com JSON FIRST (required for private subreddits);
    //    otherwise try old.reddit.com then www.reddit.com with Reddit-compliant API User-Agent.
    let hosts = if cookie.is_some() {
        ["www.reddit.com", "old.reddit.com"]
    } else {
        ["old.reddit.com", "www.reddit.com"]
    };
    for host in hosts {
        let json_url = build_reddit_json_url(&canonical, host);
        let mut req = client
            .get(&json_url)
            .timeout(Duration::from_secs(5))
            .header("User-Agent", REDDIT_API_UA)
            .header("Accept", "application/json");
        if let Some(c) = cookie {
            req = req.header("Cookie", c);
        }
        if let Ok(resp) = req.send().await {
            if resp.status().is_success() {
                if let Ok(body) = resp.text().await {
                    if let Ok(media) = parse_reddit_json(canonical.as_str(), &body) {
                        if !media.items.is_empty() {
                            return Ok(media);
                        }
                    }
                }
            }
        }
    }

    // Fallback: Desktop Chrome Shreddit HTML (extracts shreddit-post / packaged-media-json / i.redd.it)
    let mut html_req = client
        .get(canonical.as_str())
        .timeout(Duration::from_secs(6))
        .header("User-Agent", DESKTOP_CHROME_UA)
        .header(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        .header("Accept-Language", "en-US,en;q=0.9")
        .header("Sec-Fetch-Dest", "document")
        .header("Sec-Fetch-Mode", "navigate")
        .header("Sec-Fetch-Site", "none")
        .header("Sec-Fetch-User", "?1");
    if let Some(c) = cookie {
        html_req = html_req.header("Cookie", c);
    }
    if let Ok(resp) = html_req.send().await {
        if resp.status().is_success() {
            if let Ok(html) = resp.text().await {
                let media = parse_reddit_html(canonical.as_str(), &html);
                if !media.items.is_empty() {
                    return Ok(media);
                }
            }
        }
    }

    // Try the embed service only after first-party requests have failed.
    if let Some(rx_url) = build_rxddit_url(&canonical).filter(|_| allow_mirrors) {
        if let Ok(resp) = client
            .get(&rx_url)
            .timeout(Duration::from_secs(5))
            .header("User-Agent", EMBED_BOT_UA)
            .header("Accept", "text/html,application/xhtml+xml")
            .send()
            .await
        {
            if resp.status().is_success() {
                if let Ok(html) = resp.text().await {
                    let media = parse_reddit_html(canonical.as_str(), &html);
                    if !media.items.is_empty() {
                        return Ok(media);
                    }
                }
            }
        }
    }

    Ok(ExtractedMedia {
        platform: Platform::Reddit,
        source_url: canonical.to_string(),
        title: "Reddit Post".to_string(),
        author: None,
        thumbnail_url: None,
        items: Vec::new(),
        requires_ytdlp_fallback: true,
    })
}

async fn resolve_reddit_redirect(client: &Client, raw_url: &str, cookie: Option<&str>) -> Option<Url> {
    let mut head = client
        .head(raw_url)
        .timeout(Duration::from_secs(4))
        .header("User-Agent", DESKTOP_CHROME_UA);
    if let Some(c) = cookie {
        head = head.header("Cookie", c);
    }
    if let Ok(r) = head.send().await {
        if r.url().as_str() != raw_url {
            return Some(r.url().clone());
        }
    }
    // Reddit /s/ share links sometimes reject HEAD; fall back to GET to follow 302
    let mut get = client
        .get(raw_url)
        .timeout(Duration::from_secs(5))
        .header("User-Agent", DESKTOP_CHROME_UA);
    if let Some(c) = cookie {
        get = get.header("Cookie", c);
    }
    get.send().await.ok().map(|r| r.url().clone())
}

fn build_reddit_json_url(url: &Url, target_host: &str) -> String {
    let mut clean = url.clone();
    let _ = clean.set_host(Some(target_host));
    clean.set_query(Some("raw_json=1"));
    clean.set_fragment(None);
    let path = clean.path().trim_end_matches('/');
    if !path.ends_with(".json") {
        clean.set_path(&format!("{}.json", path));
    }
    clean.to_string()
}

fn trusted_reddit_url(url: &Url) -> bool {
    url.scheme() == "https"
        && url.username().is_empty() && url.password().is_none() && url.port().is_none()
        && url.host_str().is_some_and(|h| h == "redd.it" || h == "reddit.com" || h.ends_with(".reddit.com"))
}

fn build_rxddit_url(url: &Url) -> Option<String> {
    if !trusted_reddit_url(url) {
        return None;
    }
    let mut clean = url.clone();
    clean.set_host(Some("rxddit.com")).ok()?;
    clean.set_query(None);
    clean.set_fragment(None);
    Some(clean.to_string())
}

pub fn parse_reddit_html(source_url: &str, html: &str) -> ExtractedMedia {
    let title = extract_meta_content(html, "og:title")
        .filter(|t| !t.trim().eq_ignore_ascii_case("reddit"))
        .unwrap_or_else(|| "Reddit Post".to_string());
    let thumb = extract_meta_content(html, "og:image").filter(|u| is_reddit_media_url(u));
    let base_name = sanitize_filename(format!(
        "reddit_{}",
        title.chars().take(48).collect::<String>()
    ));

    let mut assets = Vec::new();
    let mut seen = HashSet::new();

    // 1. OpenGraph / Twitter video (rxddit.com & shreddit meta tags)
    for key in ["og:video:secure_url", "og:video:url", "og:video", "twitter:player:stream"] {
        if let Some(vurl) = extract_meta_content(html, key) {
            if vurl.starts_with("http") && !vurl.contains(".m3u8") && seen.insert(vurl.clone()) {
                assets.push(MediaAsset {
                    id: format!("rd_vid_{}", assets.len()),
                    url: vurl.clone(),
                    filename: format!("{}.mp4", base_name),
                    mime_type: Some("video/mp4".to_string()),
                    category: MediaCategory::Video,
                    quality_label: "Video (MP4)".to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: Vec::new(),
                });
            }
        }
    }

    // 2. Embedded v.redd.it DASH MP4 URLs in shreddit packaged-media-json
    for raw_url in find_prefix_urls(html, "https://v.redd.it/") {
        let clean = html_unescape(&unescape_json_url(&raw_url));
        if clean.contains(".mp4") && !clean.contains("AUDIO") && seen.insert(clean.clone()) {
            let label = infer_vreddit_label(&clean);
            let idx = assets.len();
            assets.push(MediaAsset {
                id: format!("rd_vid_{}", idx),
                url: clean.clone(),
                filename: format!("{}_{}.mp4", base_name, idx + 1),
                mime_type: Some("video/mp4".to_string()),
                category: MediaCategory::Video,
                quality_label: label,
                width: None,
                height: None,
                size_bytes: None,
                is_audio_only: false,
                headers: Vec::new(),
            });
        }
    }

    // 3. Direct i.redd.it images (single photo or gallery slides) — only when no video was found
    if assets.is_empty() {
        for raw_url in find_prefix_urls(html, "https://i.redd.it/") {
            let clean = html_unescape(&unescape_json_url(&raw_url));
            if is_reddit_media_url(&clean) && seen.insert(clean.clone()) {
                let lower = clean.to_ascii_lowercase();
                let (ext, mime, cat) = if lower.contains(".mp4") {
                    ("mp4", "video/mp4", MediaCategory::Video)
                } else if lower.contains(".png") {
                    ("png", "image/png", MediaCategory::Photo)
                } else if lower.contains(".gif") {
                    ("gif", "image/gif", MediaCategory::Photo)
                } else if lower.contains(".webp") {
                    ("webp", "image/webp", MediaCategory::Photo)
                } else {
                    ("jpg", "image/jpeg", MediaCategory::Photo)
                };
                let idx = assets.len() + 1;
                assets.push(MediaAsset {
                    id: format!("rd_media_{}", idx),
                    url: clean,
                    filename: format!("{}_{}.{}", base_name, idx, ext),
                    mime_type: Some(mime.to_string()),
                    category: cat,
                    quality_label: if cat == MediaCategory::Video {
                        "Video (MP4)".to_string()
                    } else {
                        format!("Photo {}", idx)
                    },
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: Vec::new(),
                });
            }
        }
    }

    // 4. Fallback to og:image if valid Reddit media URL
    if assets.is_empty() {
        if let Some(img) = thumb.clone() {
            if seen.insert(img.clone()) {
                let ext = if img.to_ascii_lowercase().contains(".png") {
                    "png"
                } else {
                    "jpg"
                };
                assets.push(MediaAsset {
                    id: "rd_og_img".to_string(),
                    url: img,
                    filename: format!("{}.{}", base_name, ext),
                    mime_type: Some("image/jpeg".to_string()),
                    category: MediaCategory::Photo,
                    quality_label: "Photo".to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: Vec::new(),
                });
            }
        }
    }

    let needs_fallback = assets.is_empty();
    ExtractedMedia {
        platform: Platform::Reddit,
        source_url: source_url.to_string(),
        title,
        author: None,
        thumbnail_url: thumb,
        items: assets,
        requires_ytdlp_fallback: needs_fallback,
    }
}

fn is_reddit_media_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    (lower.contains("i.redd.it/")
        || lower.contains("preview.redd.it/")
        || lower.contains("v.redd.it/")
        || lower.contains("rxddit.com/"))
        && !lower.contains("redditstatic.com")
        && !lower.contains("styles.redditmedia.com")
        && !lower.contains("icon")
}

fn infer_vreddit_label(url: &str) -> String {
    for h in [1080, 720, 480, 360, 240] {
        if url.contains(&format!("DASH_{}", h)) || url.contains(&format!("_{}.mp4", h)) {
            return format!("{}p Video (MP4)", h);
        }
    }
    "Video (MP4)".to_string()
}

fn find_prefix_urls(haystack: &str, prefix: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cursor = 0;
    while let Some(pos) = haystack[cursor..].find(prefix) {
        let start = cursor + pos;
        let rest = &haystack[start..];
        let end = rest
            .find(|c: char| matches!(c, '"' | '\'' | '<' | '>' | ' ' | '\n' | '\r' | '\\'))
            .unwrap_or(rest.len());
        if end > prefix.len() {
            out.push(rest[..end].to_string());
        }
        cursor = start + end.max(1);
        if out.len() >= 25 {
            break;
        }
    }
    out
}

pub fn parse_reddit_json(source_url: &str, body: &str) -> Result<ExtractedMedia, EngineError> {
    let root: Value = serde_json::from_str(body).map_err(|e| EngineError::Network {
        detail: format!("Reddit JSON parse failed: {}", e),
    })?;

    let post_raw = root
        .pointer("/0/data/children/0/data")
        .ok_or_else(|| EngineError::Network {
            detail: "Reddit post data missing".to_string(),
        })?;

    // Unwrap crosspost if present
    let post = post_raw
        .pointer("/crosspost_parent_list/0")
        .unwrap_or(post_raw);

    let id = post.get("id").and_then(Value::as_str).unwrap_or("reddit");
    let title = post
        .get("title")
        .and_then(Value::as_str)
        .unwrap_or("Reddit Media")
        .to_string();
    let author = post
        .get("author")
        .and_then(Value::as_str)
        .map(|a| format!("u/{}", a));
    let thumb = post
        .pointer("/preview/images/0/source/url")
        .and_then(Value::as_str)
        .map(html_unescape)
        .filter(|t| t.starts_with("http"))
        .or_else(|| {
            post.get("thumbnail")
                .and_then(Value::as_str)
                .filter(|t| t.starts_with("http"))
                .map(ToString::to_string)
        });

    let base_name = sanitize_filename(format!("reddit_{}_{}", id, title.chars().take(48).collect::<String>()));
    let mut assets = Vec::new();

    // 1. Reddit Video (v.redd.it)
    if let Some(rv) = post
        .pointer("/secure_media/reddit_video")
        .or_else(|| post.pointer("/media/reddit_video"))
    {
        if let Some(fallback_url) = rv.get("fallback_url").and_then(Value::as_str) {
            let clean_url = html_unescape(fallback_url);
            let w = rv.get("width").and_then(Value::as_u64).map(|v| v as u32);
            let h = rv.get("height").and_then(Value::as_u64).map(|v| v as u32);
            let fps = rv.get("fps").and_then(Value::as_u64).unwrap_or(0) as u32;
            let fps_tag = if fps >= 55 {
                "60fps".to_string()
            } else if fps > 35 {
                format!("{}fps", fps)
            } else {
                String::new()
            };
            let label = match h {
                Some(height) => format!("{}p{} Video MP4", height, fps_tag),
                None => "Video MP4".to_string(),
            };
            assets.push(MediaAsset {
                id: "rd_video".to_string(),
                url: clean_url.clone(),
                filename: format!("{}.mp4", base_name),
                mime_type: Some("video/mp4".to_string()),
                category: MediaCategory::Video,
                quality_label: label,
                width: w,
                height: h,
                size_bytes: None,
                is_audio_only: false,
                headers: Vec::new(),
            });

            // Audio track derived from v.redd.it base
            if let Some(base) = clean_url.rsplit_once('/').map(|(b, _)| b) {
                assets.push(MediaAsset {
                    id: "rd_audio".to_string(),
                    url: format!("{}/DASH_AUDIO_128.mp4", base),
                    filename: format!("{}_audio.m4a", base_name),
                    mime_type: Some("audio/mp4".to_string()),
                    category: MediaCategory::Audio,
                    quality_label: "Audio Track (M4A)".to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: true,
                    headers: Vec::new(),
                });
            }
        }
    }

    // 2. Multi-image Gallery Carousel
    if let (Some(items), Some(meta)) = (
        post.pointer("/gallery_data/items").and_then(Value::as_array),
        post.get("media_metadata").and_then(Value::as_object),
    ) {
        for (idx, item) in items.iter().enumerate() {
            let Some(media_id) = item.get("media_id").and_then(Value::as_str) else {
                continue;
            };
            let Some(entry) = meta.get(media_id) else {
                continue;
            };
            let s = entry.get("s");
            let img_url = s
                .and_then(|v| v.get("u").or_else(|| v.get("gif")).or_else(|| v.get("mp4")))
                .and_then(Value::as_str)
                .map(html_unescape);
            if let Some(u) = img_url {
                let is_mp4 = u.contains(".mp4");
                let ext = if is_mp4 { "mp4" } else if u.contains(".png") { "png" } else { "jpg" };
                let cat = if is_mp4 { MediaCategory::Video } else { MediaCategory::Photo };
                let w = s.and_then(|v| v.get("x")).and_then(Value::as_u64).map(|v| v as u32);
                let h = s.and_then(|v| v.get("y")).and_then(Value::as_u64).map(|v| v as u32);
                assets.push(MediaAsset {
                    id: format!("rd_gallery_{}", idx),
                    url: u,
                    filename: format!("{}_{}.{}", base_name, idx + 1, ext),
                    mime_type: Some(if is_mp4 { "video/mp4" } else { "image/jpeg" }.to_string()),
                    category: cat,
                    quality_label: format!("Slide {}", idx + 1),
                    width: w,
                    height: h,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: Vec::new(),
                });
            }
        }
    }

    // 3. Single direct image / gif
    if assets.is_empty() {
        if let Some(dest) = post.get("url_overridden_by_dest").and_then(Value::as_str) {
            let lower = dest.to_ascii_lowercase();
            if lower.ends_with(".jpg")
                || lower.ends_with(".jpeg")
                || lower.ends_with(".png")
                || lower.ends_with(".webp")
                || lower.ends_with(".gif")
            {
                let ext = dest.rsplit('.').next().unwrap_or("jpg");
                assets.push(MediaAsset {
                    id: "rd_photo_0".to_string(),
                    url: html_unescape(dest),
                    filename: format!("{}.{}", base_name, ext),
                    mime_type: Some("image/jpeg".to_string()),
                    category: MediaCategory::Photo,
                    quality_label: "Original Photo".to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: Vec::new(),
                });
            }
        }
    }

    let needs_fallback = assets.is_empty();
    Ok(ExtractedMedia {
        platform: Platform::Reddit,
        source_url: source_url.to_string(),
        title,
        author,
        thumbnail_url: thumb,
        items: assets,
        requires_ytdlp_fallback: needs_fallback,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_untrusted_reddit_redirects_and_mirror_inputs() {
        for link in ["http://reddit.com/", "https://reddit.com.evil.test/", "https://a:b@reddit.com/"] {
            let url = Url::parse(link).unwrap();
            assert!(!trusted_reddit_url(&url));
            assert!(build_rxddit_url(&url).is_none());
        }
    }

    #[test]
    fn builds_old_reddit_json_and_rxddit_urls() {
        let u = Url::parse("https://www.reddit.com/r/pics/comments/abc123/cool_shot/?utm_source=share").unwrap();
        assert_eq!(
            build_reddit_json_url(&u, "old.reddit.com"),
            "https://old.reddit.com/r/pics/comments/abc123/cool_shot.json?raw_json=1"
        );
        assert_eq!(
            build_rxddit_url(&u).as_deref(),
            Some("https://rxddit.com/r/pics/comments/abc123/cool_shot/")
        );
    }

    #[test]
    fn parses_rxddit_and_shreddit_html_without_login() {
        let rx_html = r#"
            <html><head>
                <meta property="og:title" content="Cat Jump" />
                <meta property="og:video:secure_url" content="https://rxddit.com/v/abc123.mp4" />
            </head></html>
        "#;
        let v = parse_reddit_html("https://www.reddit.com/r/cats/comments/abc123/cat_jump/", rx_html);
        assert!(!v.requires_ytdlp_fallback);
        assert_eq!(v.items.len(), 1);
        assert_eq!(v.items[0].category, MediaCategory::Video);

        let shreddit_html = r#"
            <html><head><meta property="og:title" content="Gallery Post" /></head>
            <body>
                <img src="https://i.redd.it/one111.jpg" />
                <img src="https://i.redd.it/two222.png" />
            </body></html>
        "#;
        let g = parse_reddit_html("https://www.reddit.com/r/pics/comments/xyz/gallery/", shreddit_html);
        assert_eq!(g.items.len(), 2);
        assert!(g.items[1].filename.ends_with(".png"));
    }
}
