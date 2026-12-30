use std::time::Duration;

use reqwest::Client;
use serde_json::Value;

use crate::downloader::sanitize_filename;
use crate::extractors::extract_tag_inner;
use crate::model::{EngineError, ExtractedMedia, HttpHeader, MediaAsset, MediaCategory, Platform};

pub async fn extract(client: &Client, raw_url: &str) -> Result<ExtractedMedia, EngineError> {
    extract_with_policy(client, raw_url, true).await
}

fn mirror_link(raw_url: &str) -> Option<url::Url> {
    let mut url = url::Url::parse(raw_url).ok()?;
    let host = url.host_str()?;
    if !matches!(url.scheme(), "https" | "http")
        || !(host == "tiktok.com" || host.ends_with(".tiktok.com"))
        || !url.username().is_empty() || url.password().is_some() || url.port().is_some()
    {
        return None;
    }
    url.set_query(None);
    url.set_fragment(None);
    Some(url)
}

pub(super) async fn extract_with_policy(
    client: &Client,
    raw_url: &str,
    allow_mirrors: bool,
) -> Result<ExtractedMedia, EngineError> {
    // Only anonymous requests may use TikWM for Live Photo motion clips.
    if let Some(public_url) = mirror_link(raw_url).filter(|_| allow_mirrors) {
        if let Ok(api_url) = url::Url::parse_with_params(
            "https://www.tikwm.com/api/",
            &[("url", public_url.as_str()), ("hd", "1")],
        ) {
            if let Ok(resp) = client
                .get(api_url)
                .timeout(Duration::from_secs(6))
                .header("Referer", "https://www.tikwm.com/")
                .send()
                .await
            {
                if resp.status().is_success() {
                    if let Ok(body) = resp.text().await {
                        if let Ok(parsed) = parse_tikwm_json(raw_url, &body) {
                            if !parsed.items.is_empty() {
                                return Ok(parsed);
                            }
                        }
                    }
                }
            }
        }
    }

    // Direct TikTok HTML rehydration JSON
    let resp = client
        .get(raw_url)
        .timeout(Duration::from_secs(8))
        .header("Referer", "https://www.tiktok.com/")
        .send()
        .await
        .map_err(|e| EngineError::Network {
            detail: e.to_string(),
        })?;
    let final_url = resp.url().to_string();
    let html = resp.text().await.map_err(|e| EngineError::Network {
        detail: e.to_string(),
    })?;

    if let Some(json_str) = extract_tag_inner(
        &html,
        "<script id=\"__UNIVERSAL_DATA_FOR_REHYDRATION__\" type=\"application/json\">",
        "</script>",
    ) {
        if let Ok(parsed) = parse_rehydration_json(&final_url, &json_str) {
            if !parsed.items.is_empty() {
                return Ok(parsed);
            }
        }
    }

    Ok(ExtractedMedia {
        platform: Platform::TikTok,
        source_url: final_url,
        title: "TikTok Media".to_string(),
        author: None,
        thumbnail_url: None,
        items: Vec::new(),
        requires_ytdlp_fallback: true,
    })
}

pub fn parse_tikwm_json(source_url: &str, json_str: &str) -> Result<ExtractedMedia, EngineError> {
    let root: Value = serde_json::from_str(json_str).map_err(|e| EngineError::Network {
        detail: format!("TikWM JSON parse failed: {}", e),
    })?;
    if root.get("code").and_then(Value::as_i64) != Some(0) {
        return Err(EngineError::Network {
            detail: "TikWM returned non-zero status".to_string(),
        });
    }
    let data = root.get("data").ok_or_else(|| EngineError::Network {
        detail: "TikWM missing data".to_string(),
    })?;

    let id = data.get("id").and_then(Value::as_str).unwrap_or("tiktok");
    let title = data
        .get("title")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .unwrap_or("TikTok Post")
        .to_string();
    let author = data
        .pointer("/author/unique_id")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .map(|s| format!("@{}", s));
    let thumb = data
        .get("cover")
        .and_then(Value::as_str)
        .map(ToString::to_string);

    let base_name = sanitize_filename(format!("tiktok_{}", id));
    let mut assets = Vec::new();

    // Photo slideshow / Live Photo (TikWM exposes real per-slide motion MP4 clips in `live_images`)
    let live_clips = data
        .get("live_images")
        .or_else(|| data.get("live_photo"))
        .or_else(|| data.get("live_photos"))
        .and_then(Value::as_array);
    if let Some(images) = data.get("images").and_then(Value::as_array) {
        for (idx, img) in images.iter().enumerate() {
            let img_url = img.as_str().or_else(|| {
                img.get("image")
                    .or_else(|| img.get("url"))
                    .and_then(Value::as_str)
            });
            if let Some(u) = img_url.filter(|s| s.starts_with("http")) {
                let mut img_headers = Vec::new();
                let clip_url = live_clips
                    .and_then(|arr| arr.get(idx))
                    .and_then(Value::as_str)
                    .or_else(|| {
                        img.get("live_image")
                            .or_else(|| img.get("live_photo"))
                            .or_else(|| img.get("video"))
                            .and_then(Value::as_str)
                    })
                    .filter(|s| s.starts_with("http"));
                if let Some(clip) = clip_url {
                    img_headers.push(HttpHeader {
                        name: "X-Live-Clip-Url".to_string(),
                        value: clip.to_string(),
                    });
                }
                assets.push(MediaAsset {
                    id: format!("tt_photo_{}", idx),
                    url: u.to_string(),
                    filename: format!("{}_photo_{}.jpg", base_name, idx + 1),
                    mime_type: Some("image/jpeg".to_string()),
                    category: MediaCategory::Photo,
                    quality_label: if clip_url.is_some() {
                        format!("Live Photo {}", idx + 1)
                    } else {
                        format!("Photo {}", idx + 1)
                    },
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: img_headers,
                });
            }
        }
    }

    // Only add video if not a photo-only slideshow
    if assets.is_empty() {
        if let Some(hd) = data
            .get("hdplay")
            .and_then(Value::as_str)
            .filter(|s| s.starts_with("http"))
        {
            assets.push(MediaAsset {
                id: "tt_video_hd".to_string(),
                url: hd.to_string(),
                filename: format!("{}_hd.mp4", base_name),
                mime_type: Some("video/mp4".to_string()),
                category: MediaCategory::Video,
                quality_label: "HD No-Watermark MP4".to_string(),
                width: None,
                height: None,
                size_bytes: data.get("hd_size").and_then(Value::as_u64),
                is_audio_only: false,
                headers: Vec::new(),
            });
        }
        if let Some(sd) = data
            .get("play")
            .and_then(Value::as_str)
            .filter(|s| s.starts_with("http"))
        {
            assets.push(MediaAsset {
                id: "tt_video_sd".to_string(),
                url: sd.to_string(),
                filename: format!("{}.mp4", base_name),
                mime_type: Some("video/mp4".to_string()),
                category: MediaCategory::Video,
                quality_label: "Standard No-Watermark MP4".to_string(),
                width: None,
                height: None,
                size_bytes: data.get("size").and_then(Value::as_u64),
                is_audio_only: false,
                headers: Vec::new(),
            });
        }
    }

    // Audio / Sound track
    if let Some(music) = data
        .get("music")
        .and_then(Value::as_str)
        .filter(|s| s.starts_with("http"))
    {
        let music_title = data
            .pointer("/music_info/title")
            .and_then(Value::as_str)
            .unwrap_or("Sound");
        assets.push(MediaAsset {
            id: "tt_audio".to_string(),
            url: music.to_string(),
            filename: sanitize_filename(format!("{}_{}.mp3", base_name, music_title)),
            mime_type: Some("audio/mpeg".to_string()),
            category: MediaCategory::Audio,
            quality_label: format!("TikTok Sound ({})", music_title.chars().take(28).collect::<String>()),
            width: None,
            height: None,
            size_bytes: None,
            is_audio_only: true,
            headers: Vec::new(),
        });
    }

    let needs_fallback = assets.is_empty();
    Ok(ExtractedMedia {
        platform: Platform::TikTok,
        source_url: source_url.to_string(),
        title: title.chars().take(120).collect(),
        author,
        thumbnail_url: thumb,
        items: assets,
        requires_ytdlp_fallback: needs_fallback,
    })
}

pub fn parse_rehydration_json(source_url: &str, json_str: &str) -> Result<ExtractedMedia, EngineError> {
    let root: Value = serde_json::from_str(json_str).map_err(|e| EngineError::Network {
        detail: format!("TikTok JSON parse failed: {}", e),
    })?;

    let item = root
        .pointer("/__DEFAULT_SCOPE__/webapp.video-detail/itemInfo/itemStruct")
        .ok_or_else(|| EngineError::Network {
            detail: "TikTok itemStruct not found".to_string(),
        })?;

    let id = item.get("id").and_then(Value::as_str).unwrap_or("tiktok");
    let desc = item
        .get("desc")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .unwrap_or("TikTok Post");
    let author = item
        .pointer("/author/uniqueId")
        .and_then(Value::as_str)
        .map(|s| format!("@{}", s));
    let thumb = item
        .pointer("/video/cover")
        .and_then(Value::as_str)
        .map(ToString::to_string);

    let headers = vec![HttpHeader {
        name: "Referer".to_string(),
        value: "https://www.tiktok.com/".to_string(),
    }];

    let mut assets = Vec::new();
    let base_name = sanitize_filename(format!("tiktok_{}", id));

    // Photo slideshow / carousel / Live Photo
    if let Some(images) = item.pointer("/imagePost/images").and_then(Value::as_array) {
        for (idx, img) in images.iter().enumerate() {
            if let Some(u) = img
                .pointer("/imageURL/urlList/0")
                .and_then(Value::as_str)
            {
                let w = img.get("imageWidth").and_then(Value::as_u64).map(|v| v as u32);
                let h = img.get("imageHeight").and_then(Value::as_u64).map(|v| v as u32);
                let mut img_headers = headers.clone();
                let clip_url = img
                    .pointer("/video/playAddr")
                    .or_else(|| img.pointer("/video/play_addr/url_list/0"))
                    .or_else(|| img.pointer("/livePhoto/playAddr"))
                    .or_else(|| img.pointer("/live_photo/play_addr/url_list/0"))
                    .and_then(Value::as_str)
                    .filter(|s| s.starts_with("http"));
                if let Some(clip) = clip_url {
                    img_headers.push(HttpHeader {
                        name: "X-Live-Clip-Url".to_string(),
                        value: clip.to_string(),
                    });
                }
                assets.push(MediaAsset {
                    id: format!("tt_photo_{}", idx),
                    url: u.to_string(),
                    filename: format!("{}_photo_{}.jpg", base_name, idx + 1),
                    mime_type: Some("image/jpeg".to_string()),
                    category: MediaCategory::Photo,
                    quality_label: if clip_url.is_some() {
                        format!("Live Photo {}", idx + 1)
                    } else {
                        format!("Photo {}", idx + 1)
                    },
                    width: w,
                    height: h,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: img_headers,
                });
            }
        }
    }

    // Video variants from bitrateInfo (multiple resolutions/FPS) with fallback to playAddr
    let mut added_bitrate = false;
    if let Some(bitrates) = item.pointer("/video/bitrateInfo").and_then(Value::as_array) {
        let mut variants: Vec<(u32, u32, u64, String)> = Vec::new();
        for b in bitrates {
            let Some(u) = b
                .pointer("/PlayAddr/UrlList/0")
                .and_then(Value::as_str)
                .filter(|s| s.starts_with("http"))
            else {
                continue;
            };
            let w = b.pointer("/PlayAddr/Width").and_then(Value::as_u64).unwrap_or(0) as u32;
            let h = b.pointer("/PlayAddr/Height").and_then(Value::as_u64).unwrap_or(0) as u32;
            let eff_h = if w > 0 && h > w { w } else { h };
            let fps = b.get("FPS").and_then(Value::as_u64).unwrap_or(0) as u32;
            let fps_tier = if fps >= 55 { 60 } else if fps > 35 { fps } else { 0 };
            let sz = b
                .pointer("/PlayAddr/DataSize")
                .and_then(|v| v.as_u64().or_else(|| v.as_str().and_then(|s| s.parse().ok())))
                .unwrap_or(0);
            variants.push((eff_h, fps_tier, sz, u.to_string()));
        }
        variants.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| b.1.cmp(&a.1)).then_with(|| b.2.cmp(&a.2)));
        let mut seen = std::collections::HashSet::new();
        for (v_idx, (h, fps_tier, sz, u)) in variants.into_iter().enumerate() {
            if !seen.insert((h, fps_tier)) {
                continue;
            }
            let label = match (h > 0, fps_tier > 0) {
                (true, true) => format!("{}p{}fps No-Watermark MP4", h, fps_tier),
                (true, false) => format!("{}p No-Watermark MP4", h),
                (false, true) => format!("{}fps No-Watermark MP4", fps_tier),
                (false, false) => "No-Watermark MP4".to_string(),
            };
            assets.push(MediaAsset {
                id: format!("tt_video_{}_{}", h, fps_tier),
                url: u,
                filename: format!("{}_{}.mp4", base_name, v_idx + 1),
                mime_type: Some("video/mp4".to_string()),
                category: MediaCategory::Video,
                quality_label: label,
                width: None,
                height: if h > 0 { Some(h) } else { None },
                size_bytes: if sz > 0 { Some(sz) } else { None },
                is_audio_only: false,
                headers: headers.clone(),
            });
            added_bitrate = true;
        }
    }
    if !added_bitrate {
        if let Some(play_addr) = item
            .pointer("/video/playAddr")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            let w = item.pointer("/video/width").and_then(Value::as_u64).map(|v| v as u32);
            let h = item.pointer("/video/height").and_then(Value::as_u64).map(|v| v as u32);
            let label = match h {
                Some(height) => format!("{}p No-Watermark MP4", height),
                None => "No-Watermark MP4".to_string(),
            };
            assets.push(MediaAsset {
                id: "tt_video_nowm".to_string(),
                url: play_addr.to_string(),
                filename: format!("{}.mp4", base_name),
                mime_type: Some("video/mp4".to_string()),
                category: MediaCategory::Video,
                quality_label: label,
                width: w,
                height: h,
                size_bytes: None,
                is_audio_only: false,
                headers: headers.clone(),
            });
        }
    }

    // Audio track
    if let Some(music_url) = item
        .pointer("/music/playUrl")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        let music_title = item
            .pointer("/music/title")
            .and_then(Value::as_str)
            .unwrap_or("Audio");
        assets.push(MediaAsset {
            id: "tt_audio".to_string(),
            url: music_url.to_string(),
            filename: sanitize_filename(format!("{}_{}.mp3", base_name, music_title)),
            mime_type: Some("audio/mpeg".to_string()),
            category: MediaCategory::Audio,
            quality_label: "Audio MP3".to_string(),
            width: None,
            height: None,
            size_bytes: None,
            is_audio_only: true,
            headers,
        });
    }

    let needs_fallback = assets.is_empty();
    Ok(ExtractedMedia {
        platform: Platform::TikTok,
        source_url: source_url.to_string(),
        title: desc.chars().take(120).collect(),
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
    fn mirror_links_exclude_query_fragment_credentials_and_foreign_hosts() {
        let clean = super::mirror_link("https://vm.tiktok.com/post/?token=private#fragment").unwrap();
        assert_eq!(clean.as_str(), "https://vm.tiktok.com/post/");
        assert!(super::mirror_link("https://user:secret@www.tiktok.com/post/").is_none());
        assert!(super::mirror_link("https://tiktok.com.evil.test/post/").is_none());
    }

    #[test]
    fn parses_tikwm_live_images_motion_clip_header() {
        let json = r#"{
            "code": 0,
            "data": {
                "id": "7718393584378039570",
                "title": "Live Photo Test",
                "author": { "unique_id": "firlyfahrizaa" },
                "images": [
                    "https://p16-common-sign.tiktokcdn-us.com/photo1.jpeg",
                    "https://p16-common-sign.tiktokcdn-us.com/photo2.jpeg"
                ],
                "live_images": [
                    "https://v16m.tiktokcdn-us.com/clip1.mp4",
                    ""
                ],
                "music": "https://v16-ies-music.tiktokcdn-us.com/sound.mp3",
                "music_info": { "title": "Sierra Leone" }
            }
        }"#;

        let media = parse_tikwm_json("https://www.tiktok.com/@firlyfahrizaa/photo/7718393584378039570", json)
            .expect("should parse TikWM live_images");

        assert_eq!(media.items.len(), 3);
        assert_eq!(media.items[0].quality_label, "Live Photo 1");
        assert!(media.items[0].headers.iter().any(|h| {
            h.name == "X-Live-Clip-Url" && h.value == "https://v16m.tiktokcdn-us.com/clip1.mp4"
        }));
        assert_eq!(media.items[1].quality_label, "Photo 2");
        assert!(media.items[1].headers.is_empty());
        assert_eq!(media.items[2].category, MediaCategory::Audio);
    }
}
