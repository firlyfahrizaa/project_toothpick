use std::collections::BTreeMap;
use std::time::Duration;

use reqwest::Client;
use serde_json::{json, Value};
use url::Url;

use crate::downloader::sanitize_filename;
use crate::model::{EngineError, ExtractedMedia, HttpHeader, MediaAsset, MediaCategory, Platform};

const BROWSER_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36";

/// Extract YouTube Community Post ID from `/post/<id>` or `/.../community?lb=<id>`.
pub fn extract_community_post_id(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    let host = parsed.host_str()?.to_ascii_lowercase();
    let host = host.strip_prefix("www.").unwrap_or(&host);
    let host = host.strip_prefix("m.").unwrap_or(host);
    if host != "youtube.com" {
        return None;
    }
    let segs: Vec<&str> = parsed.path_segments()?.filter(|s| !s.is_empty()).collect();
    if segs.len() >= 2 && segs[0] == "post" {
        return Some(segs[1].to_string());
    }
    if segs.iter().any(|s| *s == "community") {
        if let Some((_, lb)) = parsed.query_pairs().find(|(k, _)| k == "lb") {
            let trimmed = lb.trim();
            if !trimmed.is_empty() {
                return Some(trimmed.to_string());
            }
        }
    }
    None
}

/// Extract YouTube video ID from watch, youtu.be, shorts, live, or embed URLs.
pub fn extract_video_id(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    let host = parsed.host_str()?.to_ascii_lowercase();
    let host = host.strip_prefix("www.").unwrap_or(&host);
    let host = host.strip_prefix("m.").unwrap_or(host);

    if host == "youtu.be" {
        return parsed
            .path_segments()?
            .next()
            .filter(|s| s.len() == 11)
            .map(ToString::to_string);
    }
    if host == "youtube.com" || host == "music.youtube.com" {
        if let Some((_, v)) = parsed.query_pairs().find(|(k, _)| k == "v") {
            if v.len() == 11 {
                return Some(v.to_string());
            }
        }
        let segs: Vec<&str> = parsed.path_segments()?.collect();
        if segs.len() >= 2 && matches!(segs[0], "shorts" | "embed" | "live" | "v") {
            if segs[1].len() == 11 {
                return Some(segs[1].to_string());
            }
        }
    }
    None
}

async fn query_innertube(
    client: &Client,
    video_id: &str,
    client_body: Value,
    user_agent: &str,
    client_name_id: &str,
    client_version: &str,
) -> Option<String> {
    let body = json!({
        "videoId": video_id,
        "context": { "client": client_body },
        "contentCheckOk": true,
        "racyCheckOk": true
    });

    let resp = client
        .post("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
        .timeout(Duration::from_secs(5))
        .header("Content-Type", "application/json")
        .header("User-Agent", user_agent)
        .header("X-YouTube-Client-Name", client_name_id)
        .header("X-YouTube-Client-Version", client_version)
        .body(body.to_string())
        .send()
        .await
        .ok()?;

    if !resp.status().is_success() {
        return None;
    }
    resp.text().await.ok()
}

/// Fast native InnerTube probe (~250-400ms, no Python cold boot) for public YouTube videos,
/// plus native HTML/ytInitialData extraction for YouTube Community Posts (`/post/...`, `/community?lb=...`).
/// Falls back to yt-dlp for playlists, age-gated, or private videos.
pub async fn extract(
    client: &Client,
    raw_url: &str,
    extra_headers: &[HttpHeader],
) -> Result<ExtractedMedia, EngineError> {
    let trimmed = raw_url.trim();
    if let Some(post_id) = extract_community_post_id(trimmed) {
        return extract_community_post(client, trimmed, &post_id, extra_headers).await;
    }

    if trimmed.contains("/playlist")
        || (trimmed.contains("list=") && !trimmed.contains("v=") && !trimmed.contains("youtu.be/"))
    {
        return Ok(fallback_stub(trimmed));
    }

    let Some(video_id) = extract_video_id(trimmed) else {
        return Ok(fallback_stub(trimmed));
    };

    extract_video_by_id(client, trimmed, &video_id).await
}

// CDN playback must use the client that requested this signed stream URL.
fn with_preview_agent(mut media: ExtractedMedia, user_agent: &str) -> ExtractedMedia {
    for item in &mut media.items {
        item.headers.push(HttpHeader {
            name: "User-Agent".into(),
            value: user_agent.into(),
        });
    }
    media
}

async fn extract_video_by_id(
    client: &Client,
    source_url: &str,
    video_id: &str,
) -> Result<ExtractedMedia, EngineError> {
    const VR_UA: &str = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip";
    let vr_res = query_innertube(
        client,
        video_id,
        json!({
            "clientName": "ANDROID_VR",
            "clientVersion": "1.60.19",
            "deviceMake": "Oculus",
            "deviceModel": "Quest 3",
            "osName": "Android",
            "osVersion": "12L",
            "androidSdkVersion": 32,
            "hl": "en",
            "gl": "US"
        }),
        VR_UA,
        "28",
        "1.60.19",
    )
    .await
    .and_then(|txt| parse_innertube_player(source_url, video_id, &txt).ok())
    .map(|media| with_preview_agent(media, VR_UA));

    if let Some(ref media) = vr_res {
        if media.items.len() >= 2 {
            return Ok(media.clone());
        }
    }

    // Fallback/supplement with IOS client to retrieve full adaptiveFormats (1080p/720p/480p/360p)
    const IOS_UA: &str = "com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)";
    let ios_res = query_innertube(
        client,
        video_id,
        json!({
            "clientName": "IOS",
            "clientVersion": "20.03.02",
            "deviceMake": "Apple",
            "deviceModel": "iPhone16,2",
            "osName": "iPhone",
            "osVersion": "18.2.1.22C161",
            "hl": "en",
            "gl": "US"
        }),
        IOS_UA,
        "5",
        "20.03.02",
    )
    .await
    .and_then(|txt| parse_innertube_player(source_url, video_id, &txt).ok())
    .map(|media| with_preview_agent(media, IOS_UA));

    match (vr_res, ios_res) {
        (Some(vr), Some(ios)) => {
            if ios.items.len() >= vr.items.len() {
                Ok(ios)
            } else {
                Ok(vr)
            }
        }
        (None, Some(ios)) => Ok(ios),
        (Some(vr), None) => {
            if vr.items.len() >= 2 {
                Ok(vr)
            } else {
                // Only 1 resolution returned; let yt-dlp + QuickJS list all qualities
                Ok(fallback_stub(source_url))
            }
        }
        (None, None) => Ok(fallback_stub(source_url)),
    }
}

enum PostParseOutcome {
    Media(ExtractedMedia),
    AttachedVideo(String),
}

async fn extract_community_post(
    client: &Client,
    source_url: &str,
    post_id: &str,
    extra_headers: &[HttpHeader],
) -> Result<ExtractedMedia, EngineError> {
    let canonical = format!("https://www.youtube.com/post/{}", post_id);
    let mut cookie_val = String::from("SOCS=CAI");
    let mut req = client
        .get(&canonical)
        .timeout(Duration::from_secs(12))
        .header("User-Agent", BROWSER_UA)
        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .header("Accept-Language", "en-US,en;q=0.9");

    for h in extra_headers {
        if h.name.eq_ignore_ascii_case("cookie") {
            if !h.value.trim().is_empty() {
                cookie_val = if h.value.contains("SOCS=") {
                    h.value.clone()
                } else {
                    format!("{}; SOCS=CAI", h.value.trim())
                };
            }
        } else {
            req = req.header(&h.name, &h.value);
        }
    }
    req = req.header("Cookie", cookie_val);

    let resp = req.send().await.map_err(|e| EngineError::Network {
        detail: format!("Failed to fetch YouTube post: {}", e),
    })?;
    if !resp.status().is_success() {
        return Err(EngineError::Network {
            detail: format!("YouTube post returned HTTP {}", resp.status().as_u16()),
        });
    }
    let html = resp.text().await.map_err(|e| EngineError::Network {
        detail: format!("Failed to read YouTube post HTML: {}", e),
    })?;

    match parse_community_post_html(source_url, post_id, &html)? {
        PostParseOutcome::Media(media) => Ok(media),
        PostParseOutcome::AttachedVideo(vid) => {
            let watch_url = format!("https://www.youtube.com/watch?v={}", vid);
            extract_video_by_id(client, &watch_url, &vid).await
        }
    }
}

fn parse_community_post_html(
    source_url: &str,
    post_id: &str,
    html: &str,
) -> Result<PostParseOutcome, EngineError> {
    let json_str = extract_json_object_after(html, "var ytInitialData =")
        .or_else(|| extract_json_object_after(html, "window[\"ytInitialData\"] ="))
        .or_else(|| extract_json_object_after(html, "ytInitialData ="))
        .ok_or_else(|| EngineError::Network {
            detail: "Could not parse YouTube post data (post may be private or unavailable)".to_string(),
        })?;

    let root: Value = serde_json::from_str(json_str).map_err(|e| EngineError::Network {
        detail: format!("Invalid YouTube post JSON: {}", e),
    })?;

    let post = find_backstage_post(&root, Some(post_id))
        .or_else(|| find_backstage_post(&root, None))
        .ok_or_else(|| EngineError::Network {
            detail: "YouTube post not found (may require login or be deleted)".to_string(),
        })?;

    let author = extract_yt_text(post.get("authorText"));
    let raw_text = extract_yt_text(post.get("contentText")).unwrap_or_default();
    let title = if raw_text.trim().is_empty() {
        author
            .as_deref()
            .map(|a| format!("{} · YouTube Post", a))
            .unwrap_or_else(|| format!("YouTube Post {}", post_id))
    } else {
        raw_text
            .lines()
            .map(str::trim)
            .filter(|l| !l.is_empty())
            .collect::<Vec<_>>()
            .join(" ")
            .chars()
            .take(100)
            .collect()
    };

    let mut image_entries: Vec<(String, Option<u32>, Option<u32>)> = Vec::new();
    let mut attached_video_id: Option<String> = None;

    if let Some(att) = post.get("backstageAttachment") {
        collect_post_attachment_media(att, &mut image_entries, &mut attached_video_id);
    }

    if image_entries.is_empty() {
        if let Some(vid) = attached_video_id {
            return Ok(PostParseOutcome::AttachedVideo(vid));
        }
        return Err(EngineError::Network {
            detail: "YouTube post contains no downloadable photo or video".to_string(),
        });
    }

    let base_name = sanitize_filename(format!(
        "{}_{}",
        title.chars().take(50).collect::<String>(),
        post_id.chars().take(12).collect::<String>()
    ));
    let headers = vec![
        HttpHeader {
            name: "Referer".to_string(),
            value: "https://www.youtube.com/".to_string(),
        },
        HttpHeader {
            name: "User-Agent".to_string(),
            value: BROWSER_UA.to_string(),
        },
    ];

    let total = image_entries.len();
    let thumb = image_entries.first().map(|(u, _, _)| u.clone());
    let mut items = Vec::with_capacity(total);
    for (idx, (raw_img_url, w, h)) in image_entries.into_iter().enumerate() {
        let img_url = upgrade_yt_image_url(&raw_img_url);
        let (ext, mime) = guess_yt_image_type(&img_url);
        let label = if total == 1 {
            "Original Photo".to_string()
        } else {
            format!("Photo {} / {}", idx + 1, total)
        };
        let filename = if total == 1 {
            format!("{}.{}", base_name, ext)
        } else {
            format!("{}_{:02}.{}", base_name, idx + 1, ext)
        };
        items.push(MediaAsset {
            id: format!("yt_post_{}_{}", post_id, idx + 1),
            url: img_url,
            filename,
            mime_type: Some(mime.to_string()),
            category: MediaCategory::Photo,
            quality_label: label,
            width: w,
            height: h,
            size_bytes: None,
            is_audio_only: false,
            headers: headers.clone(),
        });
    }

    Ok(PostParseOutcome::Media(ExtractedMedia {
        platform: Platform::YouTube,
        source_url: source_url.to_string(),
        title,
        author,
        thumbnail_url: thumb,
        items,
        requires_ytdlp_fallback: false,
    }))
}

fn extract_json_object_after<'a>(html: &'a str, marker: &str) -> Option<&'a str> {
    let start_idx = html.find(marker)? + marker.len();
    let rest = &html[start_idx..];
    let brace_offset = rest.find('{')?;
    let bytes = rest[brace_offset..].as_bytes();
    let mut depth: i32 = 0;
    let mut in_str = false;
    let mut escaped = false;
    for (i, &b) in bytes.iter().enumerate() {
        if in_str {
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                in_str = false;
            }
            continue;
        }
        match b {
            b'"' => in_str = true,
            b'{' => depth += 1,
            b'}' => {
                depth -= 1;
                if depth == 0 {
                    return Some(&rest[brace_offset..brace_offset + i + 1]);
                }
            }
            _ => {}
        }
    }
    None
}

fn find_backstage_post<'a>(val: &'a Value, target_post_id: Option<&str>) -> Option<&'a Value> {
    match val {
        Value::Object(map) => {
            if let Some(post) = map.get("backstagePostRenderer") {
                match target_post_id {
                    Some(tid) => {
                        if post.get("postId").and_then(Value::as_str) == Some(tid) {
                            return Some(post);
                        }
                    }
                    None => return Some(post),
                }
            }
            if let Some(shared) = map.get("sharedPostRenderer") {
                if let Some(orig) = shared.pointer("/originalPost/backstagePostRenderer") {
                    match target_post_id {
                        Some(tid) => {
                            if shared.get("postId").and_then(Value::as_str) == Some(tid)
                                || orig.get("postId").and_then(Value::as_str) == Some(tid)
                            {
                                return Some(orig);
                            }
                        }
                        None => return Some(orig),
                    }
                }
            }
            for v in map.values() {
                if let Some(found) = find_backstage_post(v, target_post_id) {
                    return Some(found);
                }
            }
            None
        }
        Value::Array(arr) => {
            for v in arr {
                if let Some(found) = find_backstage_post(v, target_post_id) {
                    return Some(found);
                }
            }
            None
        }
        _ => None,
    }
}

fn extract_yt_text(val: Option<&Value>) -> Option<String> {
    let v = val?;
    if let Some(s) = v.get("simpleText").and_then(Value::as_str) {
        let t = s.trim();
        if !t.is_empty() {
            return Some(t.to_string());
        }
    }
    if let Some(runs) = v.get("runs").and_then(Value::as_array) {
        let joined: String = runs
            .iter()
            .filter_map(|r| r.get("text").and_then(Value::as_str))
            .collect();
        let t = joined.trim();
        if !t.is_empty() {
            return Some(t.to_string());
        }
    }
    None
}

fn pick_best_thumbnail(image_obj: &Value) -> Option<(String, Option<u32>, Option<u32>)> {
    let thumbs = image_obj.get("thumbnails").and_then(Value::as_array)?;
    let best = thumbs.iter().max_by_key(|t| {
        let w = t.get("width").and_then(Value::as_u64).unwrap_or(0);
        let h = t.get("height").and_then(Value::as_u64).unwrap_or(0);
        w.saturating_mul(h)
    })?;
    let mut url = best.get("url").and_then(Value::as_str)?.trim().to_string();
    if url.is_empty() {
        return None;
    }
    if url.starts_with("//") {
        url = format!("https:{}", url);
    }
    let w = best.get("width").and_then(Value::as_u64).map(|x| x as u32);
    let h = best.get("height").and_then(Value::as_u64).map(|x| x as u32);
    Some((url, w, h))
}

fn collect_post_attachment_media(
    att: &Value,
    images: &mut Vec<(String, Option<u32>, Option<u32>)>,
    video_id: &mut Option<String>,
) {
    // 1. Single image / GIF
    if let Some(img) = att.pointer("/backstageImageRenderer/image") {
        if let Some(entry) = pick_best_thumbnail(img) {
            images.push(entry);
        }
    }
    // 2. Multi-image carousel
    if let Some(arr) = att.pointer("/postMultiImageRenderer/images").and_then(Value::as_array) {
        for item in arr {
            if let Some(img) = item.pointer("/backstageImageRenderer/image") {
                if let Some(entry) = pick_best_thumbnail(img) {
                    images.push(entry);
                }
            }
        }
    }
    // 3. Image poll / quiz choices
    for ptr in ["/pollRenderer/choices", "/quizRenderer/choices"] {
        if let Some(choices) = att.pointer(ptr).and_then(Value::as_array) {
            for ch in choices {
                if let Some(img) = ch.get("image") {
                    if let Some(entry) = pick_best_thumbnail(img) {
                        images.push(entry);
                    }
                }
            }
        }
    }
    // 4. Attached video or Short
    if video_id.is_none() {
        let vid = att
            .pointer("/videoRenderer/videoId")
            .and_then(Value::as_str)
            .or_else(|| att.pointer("/reelItemRenderer/videoId").and_then(Value::as_str))
            .or_else(|| {
                att.pointer("/shortsLockupViewModel/onTap/innertubeCommand/reelWatchEndpoint/videoId")
                    .and_then(Value::as_str)
            });
        if let Some(v) = vid.filter(|s| s.len() == 11) {
            *video_id = Some(v.to_string());
        }
    }
}

/// Upgrade Google FIFE image URL (`=s640-...` -> `=s0-...`) so YouTube Community images download at original HD resolution.
fn upgrade_yt_image_url(url: &str) -> String {
    if !url.contains("ggpht.com") && !url.contains("googleusercontent.com") {
        return url.to_string();
    }
    let Some(eq_idx) = url.rfind("=s") else {
        return url.to_string();
    };
    let after = &url[eq_idx + 2..];
    let digit_len = after.bytes().take_while(|b| b.is_ascii_digit()).count();
    if digit_len == 0 {
        return url.to_string();
    }
    let tail = &after[digit_len..];
    if !tail.is_empty() && !tail.starts_with('-') {
        return url.to_string();
    }
    format!("{}=s0{}", &url[..eq_idx], tail)
}

fn guess_yt_image_type(url: &str) -> (&'static str, &'static str) {
    let lower = url.to_ascii_lowercase();
    if lower.contains(".gif") {
        ("gif", "image/gif")
    } else if lower.contains(".png") {
        ("png", "image/png")
    } else if lower.contains(".webp") || lower.contains("-rw") {
        ("webp", "image/webp")
    } else {
        ("jpg", "image/jpeg")
    }
}

pub fn parse_innertube_player(
    source_url: &str,
    video_id: &str,
    json_str: &str,
) -> Result<ExtractedMedia, EngineError> {
    let root: Value = serde_json::from_str(json_str).map_err(|e| EngineError::Network {
        detail: e.to_string(),
    })?;

    let status = root
        .pointer("/playabilityStatus/status")
        .and_then(Value::as_str)
        .unwrap_or("");
    if status != "OK" {
        return Err(EngineError::Network {
            detail: format!("YouTube playability status: {}", status),
        });
    }

    let title = root
        .pointer("/videoDetails/title")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .unwrap_or("YouTube Video")
        .to_string();
    let author = root
        .pointer("/videoDetails/author")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .map(ToString::to_string);
    let duration_sec = root
        .pointer("/videoDetails/lengthSeconds")
        .and_then(Value::as_str)
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(0);
    let thumb = root
        .pointer("/videoDetails/thumbnail/thumbnails")
        .and_then(Value::as_array)
        .and_then(|arr| arr.last())
        .and_then(|t| t.get("url"))
        .and_then(Value::as_str)
        .map(ToString::to_string);

    // Keep one playable encoding per language, not one per bitrate/codec.
    let mut best_audio_bytes: u64 = 0;
    let mut audio_picks: BTreeMap<String, ((i8, u64), &str)> = BTreeMap::new();
    if let Some(arr) = root.pointer("/streamingData/adaptiveFormats").and_then(Value::as_array) {
        for f in arr {
            let mime = f.get("mimeType").and_then(Value::as_str).unwrap_or("");
            if !mime.starts_with("audio/") {
                continue;
            }
            let sz = format_size_bytes(f, duration_sec);
            if sz > best_audio_bytes {
                best_audio_bytes = sz;
            }
            if let Some(aurl) = f
                .get("url")
                .and_then(Value::as_str)
                .filter(|u| u.starts_with("https://") || u.starts_with("http://"))
            {
                let track = &f["audioTrack"];
                let mut language = track["id"]
                    .as_str()
                    .unwrap_or_default()
                    .split('.')
                    .next()
                    .unwrap_or_default()
                    .trim()
                    .replace('_', "-")
                    .to_ascii_lowercase();
                let name = track["displayName"]
                    .as_str()
                    .unwrap_or_default()
                    .to_ascii_lowercase();
                let preference = if name.contains("descriptive") {
                    if !language.is_empty() {
                        language.push_str("-desc");
                    }
                    -10
                } else if name.contains("original") {
                    10
                } else if track["audioIsDefault"].as_bool() == Some(true) {
                    5
                } else {
                    0
                };
                let mp4_bonus = if mime.contains("audio/mp4") { 10_000_000 } else { 0 };
                let bitrate = f.get("bitrate").and_then(Value::as_u64).unwrap_or(0);
                let score = (preference, bitrate.saturating_add(mp4_bonus));
                let pick = audio_picks.entry(language).or_insert((score, aurl));
                if score > pick.0 {
                    *pick = (score, aurl);
                }
            }
        }
    }
    if best_audio_bytes == 0 && duration_sec > 0 {
        best_audio_bytes = (128_000 * duration_sec) / 8;
    }

    let mut tracks: Vec<_> = audio_picks.into_iter().collect();
    tracks.sort_by_key(|(_, (score, _))| std::cmp::Reverse(*score));
    let best_audio_url = tracks.first().map(|(_, (_, url))| *url);

    // Map (resolution_bucket, fps_tier) -> (estimated_total_bytes, best_preview_url, is_muxed, preview_score)
    let mut bucket_info: BTreeMap<(u32, u32), (u64, Option<String>, bool, u64)> = BTreeMap::new();
    let mut collect_formats = |ptr: &str, is_muxed: bool| {
        if let Some(arr) = root.pointer(ptr).and_then(Value::as_array) {
            for f in arr {
                let mime = f.get("mimeType").and_then(Value::as_str).unwrap_or("");
                if !mime.starts_with("video/") {
                    continue;
                }
                let h = f.get("height").and_then(Value::as_u64).unwrap_or(0) as u32;
                let w = f.get("width").and_then(Value::as_u64).unwrap_or(0) as u32;
                let fps = f.get("fps").and_then(Value::as_u64).unwrap_or(0) as u32;
                let fps_tier = if fps >= 55 {
                    60
                } else if fps > 35 {
                    fps
                } else {
                    0
                };
                let effective = if w > 0 && h > w { w } else { h };
                if effective >= 144 {
                    let bucket = match effective {
                        2000.. => 2160,
                        1350..=1999 => 1440,
                        1000..=1349 => 1080,
                        680..=999 => 720,
                        440..=679 => 480,
                        320..=439 => 360,
                        220..=319 => 240,
                        _ => 144,
                    };
                    let raw_sz = format_size_bytes(f, duration_sec);
                    let total_sz = if raw_sz > 0 {
                        if is_muxed { raw_sz } else { raw_sz.saturating_add(best_audio_bytes) }
                    } else {
                        0
                    };
                    let stream_url = f
                        .get("url")
                        .and_then(Value::as_str)
                        .filter(|u| u.starts_with("http"))
                        .map(ToString::to_string);
                    let mp4_bonus: u64 = if mime.contains("video/mp4") { 100_000_000 } else { 0 };
                    let avc_bonus: u64 = if mime.contains("avc1") { 50_000_000 } else { 0 };
                    let mux_bonus: u64 = if is_muxed { 200_000_000 } else { 0 };
                    let bitrate = f.get("bitrate").and_then(Value::as_u64).unwrap_or(0);
                    let score = mux_bonus + mp4_bonus + avc_bonus + bitrate;

                    let entry = bucket_info
                        .entry((bucket, fps_tier))
                        .or_insert((0, None, false, 0));
                    if total_sz > entry.0 {
                        entry.0 = total_sz;
                    }
                    if let Some(u) = stream_url {
                        if entry.1.is_none() || score > entry.3 {
                            entry.1 = Some(u);
                            entry.2 = is_muxed;
                            entry.3 = score;
                        }
                    }
                }
            }
        }
    };
    collect_formats("/streamingData/adaptiveFormats", false);
    collect_formats("/streamingData/formats", true);

    if bucket_info.is_empty() {
        return Err(EngineError::Network {
            detail: "No playable video formats returned by InnerTube".to_string(),
        });
    }

    let base_name = sanitize_filename(format!(
        "{}_{}",
        title.chars().take(60).collect::<String>(),
        video_id
    ));
    let dur_u32 = if duration_sec > 0 { Some(duration_sec as u32) } else { None };

    let mut items = Vec::new();
    for ((h, fps_tier), (est_bytes, preview_url, is_muxed, _)) in bucket_info.into_iter().rev() {
        let fps_suffix = if fps_tier > 0 {
            format!("{}fps", fps_tier)
        } else {
            String::new()
        };
        let label = match (h, fps_tier > 0) {
            (2160, true) => format!("2160p{} 4K (MP4)", fps_suffix),
            (2160, false) => "2160p 4K (MP4)".to_string(),
            (1440, true) => format!("1440p{} 2K (MP4)", fps_suffix),
            (1440, false) => "1440p 2K (MP4)".to_string(),
            (1080, true) => format!("1080p{} Full HD (MP4)", fps_suffix),
            (1080, false) => "1080p Full HD (MP4)".to_string(),
            (720, true) => format!("720p{} HD (MP4)", fps_suffix),
            (720, false) => "720p HD (MP4)".to_string(),
            (480, true) => format!("480p{} SD (MP4)", fps_suffix),
            (480, false) => "480p SD (MP4)".to_string(),
            (_, true) => format!("{}p{} (MP4)", h, fps_suffix),
            (_, false) => format!("{}p (MP4)", h),
        };
        let id = if fps_tier > 0 {
            format!("yt_{}p_{}", h, fps_tier)
        } else {
            format!("yt_{}p", h)
        };
        let fname = if fps_tier > 0 {
            format!("{}_{}p{}.mp4", base_name, h, fps_tier)
        } else {
            format!("{}_{}p.mp4", base_name, h)
        };
        let mut item_headers = Vec::new();
        if let Some(purl) = preview_url {
            item_headers.push(HttpHeader {
                name: "X-Preview-Url".to_string(),
                value: purl,
            });
            if !is_muxed {
                if let Some(aurl) = best_audio_url {
                    item_headers.push(HttpHeader {
                        name: "X-Preview-Audio-Url".to_string(),
                        value: aurl.to_owned(),
                    });
                }
            }
        }
        items.push(MediaAsset {
            id,
            url: source_url.to_string(),
            filename: fname,
            mime_type: Some("video/mp4".to_string()),
            category: MediaCategory::Video,
            quality_label: label,
            width: dur_u32, // carries duration_sec for YouTube UI without changing UniFFI ABI
            height: Some(h),
            size_bytes: if est_bytes > 0 { Some(est_bytes) } else { None },
            is_audio_only: false,
            headers: item_headers,
        });
    }

    // Internal UniFFI metadata, shared by all qualities. Don't duplicate signed URLs per item.
    let languages: Vec<_> = tracks
        .iter()
        .filter(|(lang, _)| !lang.is_empty() && lang != "und")
        .map(|(lang, (_, url))| json!({ "language": lang, "url": url }))
        .collect();
    if languages.len() > 1 {
        items[0].headers.push(HttpHeader {
            name: "X-Preview-Audio-Tracks".to_owned(),
            value: Value::Array(languages).to_string(),
        });
    }
    Ok(ExtractedMedia {
        platform: Platform::YouTube,
        source_url: source_url.to_string(),
        title,
        author,
        thumbnail_url: thumb,
        items,
        requires_ytdlp_fallback: false,
    })
}

fn format_size_bytes(f: &Value, duration_sec: u64) -> u64 {
    if let Some(cl) = f
        .get("contentLength")
        .and_then(Value::as_str)
        .and_then(|s| s.parse::<u64>().ok())
    {
        if cl > 0 {
            return cl;
        }
    }
    if let Some(cl) = f.get("contentLength").and_then(Value::as_u64) {
        if cl > 0 {
            return cl;
        }
    }
    let bitrate = f
        .get("averageBitrate")
        .and_then(Value::as_u64)
        .or_else(|| f.get("bitrate").and_then(Value::as_u64))
        .unwrap_or(0);
    if bitrate > 0 && duration_sec > 0 {
        return (bitrate.saturating_mul(duration_sec)) / 8;
    }
    0
}

fn fallback_stub(url: &str) -> ExtractedMedia {
    ExtractedMedia {
        platform: Platform::YouTube,
        source_url: url.to_string(),
        title: "YouTube Media".to_string(),
        author: None,
        thumbnail_url: None,
        items: Vec::new(),
        requires_ytdlp_fallback: true,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preview_shares_ranked_audio_languages_across_qualities() {
        let player = json!({
            "playabilityStatus": {"status":"OK"},
            "streamingData": {
                "adaptiveFormats": [
                    {"mimeType":"video/mp4", "height":720, "url":"https://cdn/video"},
                    {"mimeType":"audio/mp4", "audioTrack":{"id":"pt-BR.1"}, "url":"https://cdn/low", "bitrate":64000},
                    {"mimeType":"audio/mp4", "audioTrack":{"id":"pt-BR.1"}, "url":"https://cdn/high", "bitrate":192000},
                    {"mimeType":"audio/mp4", "audioTrack":{"id":"en.4", "audioIsDefault":true}, "url":"https://cdn/en", "bitrate":96000},
                    {"mimeType":"audio/mp4", "audioTrack":{"id":"fr.2"}, "signatureCipher":"unavailable"}
                ],
                "formats": [{"mimeType":"video/mp4", "height":360, "url":"https://cdn/muxed"}]
            }
        });
        let media = parse_innertube_player("https://youtu.be/example", "example", &player.to_string()).unwrap();
        let headers = &media.items[0].headers;
        let meta = headers.iter().find(|h| h.name == "X-Preview-Audio-Tracks").unwrap();
        assert_eq!(serde_json::from_str::<Value>(&meta.value).unwrap(), json!([
            {"language":"en", "url":"https://cdn/en"},
            {"language":"pt-br", "url":"https://cdn/high"}
        ]));
        assert!(headers.iter().any(|h| h.name == "X-Preview-Audio-Url" && h.value == "https://cdn/en"));
        assert!(media.items[1].headers.iter().all(|h| !h.name.starts_with("X-Preview-Audio")));
        assert!(crate::downloader::to_header_map(headers).is_empty());
    }

    #[test]
    fn detects_community_post_urls() {
        assert_eq!(
            extract_community_post_id("https://www.youtube.com/post/UgkxABC12345"),
            Some("UgkxABC12345".to_string())
        );
        assert_eq!(
            extract_community_post_id("https://m.youtube.com/post/UgkxMobile99?lc=xyz"),
            Some("UgkxMobile99".to_string())
        );
        assert_eq!(
            extract_community_post_id("https://www.youtube.com/channel/UC123/community?lb=UgkxChan77"),
            Some("UgkxChan77".to_string())
        );
        assert_eq!(
            extract_community_post_id("https://www.youtube.com/@creator/community?lb=UgkxHandle88"),
            Some("UgkxHandle88".to_string())
        );
        assert_eq!(
            extract_community_post_id("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
            None
        );
    }

    #[test]
    fn parses_multi_image_community_post_and_upgrades_fife_url() {
        let html = r#"
            <html><script>
            var ytInitialData = {
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "backstagePostRenderer": {
                      "postId": "UgkxTestMulti",
                      "authorText": {"runs": [{"text": "Toothpick Creator"}]},
                      "contentText": {"runs": [{"text": "Gallery update! {braces} inside text"}]},
                      "backstageAttachment": {
                        "postMultiImageRenderer": {
                          "images": [
                            {"backstageImageRenderer": {"image": {"thumbnails": [
                              {"url": "https://yt3.ggpht.com/img1=s288-nd-v1", "width": 288, "height": 288},
                              {"url": "https://yt3.ggpht.com/img1=s640-c-fcrop64=0000-nd-v1", "width": 640, "height": 640}
                            ]}}},
                            {"backstageImageRenderer": {"image": {"thumbnails": [
                              {"url": "https://yt3.ggpht.com/img2=s1024-nd-v1", "width": 1024, "height": 768}
                            ]}}}
                          ]
                        }
                      }
                    }
                  }]
                }
              }
            };
            </script></html>
        "#;

        let outcome = parse_community_post_html(
            "https://www.youtube.com/post/UgkxTestMulti",
            "UgkxTestMulti",
            html,
        )
        .expect("should parse multi-image post");

        match outcome {
            PostParseOutcome::Media(media) => {
                assert_eq!(media.platform, Platform::YouTube);
                assert_eq!(media.author.as_deref(), Some("Toothpick Creator"));
                assert_eq!(media.items.len(), 2);
                assert_eq!(media.items[0].category, MediaCategory::Photo);
                assert_eq!(
                    media.items[0].url,
                    "https://yt3.ggpht.com/img1=s0-c-fcrop64=0000-nd-v1"
                );
                assert_eq!(media.items[1].url, "https://yt3.ggpht.com/img2=s0-nd-v1");
            }
            PostParseOutcome::AttachedVideo(_) => panic!("expected photo carousel"),
        }
    }

    #[test]
    fn parses_community_post_with_attached_video() {
        let html = r#"
            <script>var ytInitialData = {
              "backstagePostRenderer": {
                "postId": "UgkxVidPost",
                "backstageAttachment": {
                  "videoRenderer": {"videoId": "dQw4w9WgXcQ"}
                }
              }
            };</script>
        "#;
        let outcome = parse_community_post_html(
            "https://www.youtube.com/post/UgkxVidPost",
            "UgkxVidPost",
            html,
        )
        .expect("should parse attached video");
        match outcome {
            PostParseOutcome::AttachedVideo(vid) => assert_eq!(vid, "dQw4w9WgXcQ"),
            PostParseOutcome::Media(_) => panic!("expected attached video"),
        }
    }
}
