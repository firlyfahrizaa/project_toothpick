use std::collections::{HashMap, HashSet};
use std::time::Duration;

use reqwest::Client;
use url::Url;

use crate::downloader::sanitize_filename;
use crate::extractors::{extract_meta_content, extract_tag_inner, unescape_json_url};
use crate::model::{EngineError, ExtractedMedia, HttpHeader, MediaAsset, MediaCategory, Platform};

const DESKTOP_CHROME_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";
const FB_CRAWLER_UA: &str = "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)";

fn find_cookie_header(extra_headers: &[HttpHeader]) -> Option<&str> {
    extra_headers
        .iter()
        .find(|h| h.name.eq_ignore_ascii_case("cookie") && !h.value.trim().is_empty())
        .map(|h| h.value.as_str())
}

fn extract_cookie_value(cookie: &str, name: &str) -> Option<String> {
    for part in cookie.split(';') {
        if let Some((k, v)) = part.trim().split_once('=') {
            if k.trim().eq_ignore_ascii_case(name) {
                let val = v.trim();
                if !val.is_empty() {
                    return Some(val.to_string());
                }
            }
        }
    }
    None
}

pub fn ig_shortcode_to_media_id(shortcode: &str) -> Option<u128> {
    const ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let clean = shortcode.split('?').next()?.trim().trim_matches('/');
    if clean.is_empty() {
        return None;
    }
    let mut id: u128 = 0;
    for &b in clean.as_bytes() {
        let idx = ALPHABET.iter().position(|&c| c == b)? as u128;
        id = id.checked_mul(64)?.checked_add(idx)?;
    }
    Some(id)
}

fn extract_ig_shortcode_or_media_id(raw_url: &str) -> (Option<String>, Option<u128>) {
    let Ok(parsed) = Url::parse(raw_url.trim()) else {
        return (None, None);
    };
    let segs: Vec<&str> = parsed
        .path_segments()
        .map(|s| s.filter(|p| !p.is_empty()).collect())
        .unwrap_or_default();
    if segs.len() >= 3 && segs[0] == "stories" {
        if let Ok(mid) = segs[2].parse::<u128>() {
            return (None, Some(mid));
        }
    }
    for i in 0..segs.len() {
        if matches!(segs[i], "p" | "reel" | "reels" | "tv") {
            if let Some(&sc) = segs.get(i + 1) {
                return (Some(sc.to_string()), ig_shortcode_to_media_id(sc));
            }
        }
    }
    (None, None)
}

pub fn parse_instagram_api_v1_json(
    source_url: &str,
    json_str: &str,
    extra_headers: &[HttpHeader],
) -> Option<ExtractedMedia> {
    let root: serde_json::Value = serde_json::from_str(json_str).ok()?;
    let post = root
        .pointer("/items/0")
        .or_else(|| root.pointer("/graphql/shortcode_media"))
        .or_else(|| root.pointer("/data/xdt_shortcode_media"))
        .or_else(|| root.pointer("/data/shortcode_media"))
        .or_else(|| root.get("shortcode_media"))?;

    let author = post
        .pointer("/user/username")
        .or_else(|| post.pointer("/owner/username"))
        .and_then(|v| v.as_str())
        .map(|u| format!("@{}", u));
    let title = post
        .pointer("/caption/text")
        .or_else(|| post.pointer("/edge_media_to_caption/edges/0/node/text"))
        .and_then(|v| v.as_str())
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .map(|s| s.chars().take(100).collect::<String>())
        .unwrap_or_else(|| {
            author
                .as_ref()
                .map(|a| format!("Post by {}", a.trim_start_matches('@')))
                .unwrap_or_else(|| "Instagram Post".to_string())
        });

    let mut headers = vec![
        HttpHeader {
            name: "Referer".to_string(),
            value: "https://www.instagram.com/".to_string(),
        },
        HttpHeader {
            name: "User-Agent".to_string(),
            value: DESKTOP_CHROME_UA.to_string(),
        },
    ];
    if let Some(cookie) = find_cookie_header(extra_headers) {
        headers.push(HttpHeader {
            name: "Cookie".to_string(),
            value: cookie.to_string(),
        });
    }
    let base_name = sanitize_filename(format!("ig_{}", title.chars().take(40).collect::<String>()));

    let mut assets = Vec::new();
    let mut seen_urls = HashSet::new();
    let mut seen_photo_keys = HashSet::new();
    let mut thumb: Option<String> = None;
    let mut video_count = 0usize;
    let mut audio_count = 0usize;

    let carousel_slides: Vec<&serde_json::Value> = if let Some(arr) =
        post.get("carousel_media").and_then(|v| v.as_array())
    {
        arr.iter().collect()
    } else if let Some(edges) = post
        .pointer("/edge_sidecar_to_children/edges")
        .and_then(|v| v.as_array())
    {
        edges.iter().filter_map(|e| e.get("node")).collect()
    } else {
        Vec::new()
    };

    let media_type = post.get("media_type").and_then(|v| v.as_u64());
    if media_type == Some(8) || !carousel_slides.is_empty() {
        for (idx, slide) in carousel_slides.iter().enumerate() {
            let slide_num = idx + 1;
            let slide_poster = extract_best_ig_photo_from_node(slide).map(|(u, _, _)| u);
            if is_ig_video_node(slide) {
                if let Some((w, h, vurl)) = extract_ig_videos_from_node(slide).into_iter().next() {
                    if seen_urls.insert(vurl.clone()) {
                        let label = if w > 0 && h > 0 {
                            format!("Slide {} · {}p Video (MP4)", slide_num, w.min(h))
                        } else {
                            format!("Slide {} · Video (MP4)", slide_num)
                        };
                        let mut item_headers = headers.clone();
                        if let Some(ref poster) = slide_poster {
                            item_headers.push(HttpHeader {
                                name: "X-Thumb-Url".to_string(),
                                value: poster.clone(),
                            });
                        }
                        assets.push(MediaAsset {
                            id: format!("ig_slide_{}_vid", slide_num),
                            url: vurl,
                            filename: format!("{}_slide_{}.mp4", base_name, slide_num),
                            mime_type: Some("video/mp4".to_string()),
                            category: MediaCategory::Video,
                            quality_label: label,
                            width: (w > 0).then_some(w),
                            height: (h > 0).then_some(h),
                            size_bytes: None,
                            is_audio_only: false,
                            headers: item_headers,
                        });
                    }
                }
                if thumb.is_none() {
                    thumb = slide_poster;
                }
            } else if let Some((purl, w, h)) = extract_best_ig_photo_from_node(slide) {
                let key = canonical_fb_photo_key(&purl);
                if seen_photo_keys.insert(key) && seen_urls.insert(purl.clone()) {
                    if thumb.is_none() {
                        thumb = Some(purl.clone());
                    }
                    let (ext, mime) = infer_image_ext_mime(&purl);
                    let label = match (w, h) {
                        (Some(ww), Some(hh)) if ww > 0 && hh > 0 => {
                            format!("Slide {} · Photo ({}x{})", slide_num, ww, hh)
                        }
                        _ => format!("Slide {} · Photo", slide_num),
                    };
                    assets.push(MediaAsset {
                        id: format!("ig_slide_{}_photo", slide_num),
                        url: purl,
                        filename: format!("{}_slide_{}.{}", base_name, slide_num, ext),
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
            }
            if let Some(slide_audio) = find_audio_url_in_json(slide) {
                if seen_urls.insert(slide_audio.clone()) {
                    audio_count += 1;
                    assets.push(MediaAsset {
                        id: format!("ig_audio_{}", audio_count),
                        url: slide_audio,
                        filename: format!("{}_slide_{}_audio.m4a", base_name, slide_num),
                        mime_type: Some("audio/mp4".to_string()),
                        category: MediaCategory::Audio,
                        quality_label: format!("Slide {} · Audio (M4A)", slide_num),
                        width: None,
                        height: None,
                        size_bytes: None,
                        is_audio_only: true,
                        headers: headers.clone(),
                    });
                }
            }
        }
    } else if media_type == Some(2) || is_ig_video_node(post) {
        let poster = extract_best_ig_photo_from_node(post).map(|(u, _, _)| u);
        for (w, h, vurl) in extract_ig_videos_from_node(post) {
            if !seen_urls.insert(vurl.clone()) {
                continue;
            }
            video_count += 1;
            let label = if w > 0 && h > 0 {
                format!("{}p ({}x{}) MP4", w.min(h), w, h)
            } else {
                format!("Video {} (MP4)", video_count)
            };
            let mut item_headers = headers.clone();
            if let Some(ref p) = poster {
                item_headers.push(HttpHeader {
                    name: "X-Thumb-Url".to_string(),
                    value: p.clone(),
                });
            }
            assets.push(MediaAsset {
                id: format!("ig_vid_{}", video_count),
                url: vurl,
                filename: format!("{}_{}.mp4", base_name, video_count),
                mime_type: Some("video/mp4".to_string()),
                category: MediaCategory::Video,
                quality_label: label,
                width: (w > 0).then_some(w),
                height: (h > 0).then_some(h),
                size_bytes: None,
                is_audio_only: false,
                headers: item_headers,
            });
        }
        thumb = poster;
    } else if let Some((purl, w, h)) = extract_best_ig_photo_from_node(post) {
        if seen_urls.insert(purl.clone()) {
            thumb = Some(purl.clone());
            let (ext, mime) = infer_image_ext_mime(&purl);
            let label = match (w, h) {
                (Some(ww), Some(hh)) if ww > 0 && hh > 0 => format!("Photo 1 ({}x{})", ww, hh),
                _ => "Photo 1".to_string(),
            };
            assets.push(MediaAsset {
                id: "ig_photo_1".to_string(),
                url: purl,
                filename: format!("{}_photo_1.{}", base_name, ext),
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
    }

    let audio_url = post
        .pointer("/music_metadata/music_info/music_asset_info/progressive_download_url")
        .or_else(|| post.pointer("/clips_metadata/music_info/music_asset_info/progressive_download_url"))
        .or_else(|| post.pointer("/clips_metadata/original_sound_info/progressive_download_url"))
        .and_then(|v| v.as_str())
        .map(unescape_json_url)
        .filter(|u| u.starts_with("http"))
        .or_else(|| find_audio_url_in_json(post));

    if let Some(aurl) = audio_url {
        if seen_urls.insert(aurl.clone()) {
            audio_count += 1;
            assets.push(MediaAsset {
                id: format!("ig_audio_{}", audio_count),
                url: aurl,
                filename: format!("{}_audio.m4a", base_name),
                mime_type: Some("audio/mp4".to_string()),
                category: MediaCategory::Audio,
                quality_label: "Post Audio (M4A)".to_string(),
                width: None,
                height: None,
                size_bytes: None,
                is_audio_only: true,
                headers,
            });
        }
    }

    if assets.is_empty() {
        return None;
    }
    Some(ExtractedMedia {
        platform: Platform::Instagram,
        source_url: source_url.to_string(),
        title,
        author,
        thumbnail_url: thumb,
        items: assets,
        requires_ytdlp_fallback: false,
    })
}

async fn try_instagram_api_v1(
    client: &Client,
    raw_url: &str,
    shortcode: Option<&str>,
    media_id: Option<u128>,
    extra_headers: &[HttpHeader],
) -> Option<ExtractedMedia> {
    let cookie = find_cookie_header(extra_headers);
    let csrf = cookie.and_then(|c| extract_cookie_value(c, "csrftoken"));
    let referer = shortcode
        .map(|sc| format!("https://www.instagram.com/p/{}/", sc))
        .unwrap_or_else(|| "https://www.instagram.com/".to_string());

    let mut endpoints = Vec::new();
    if let Some(mid) = media_id {
        endpoints.push(format!("https://www.instagram.com/api/v1/media/{}/info/", mid));
        endpoints.push(format!("https://i.instagram.com/api/v1/media/{}/info/", mid));
    }
    if let Some(sc) = shortcode {
        endpoints.push(format!("https://www.instagram.com/p/{}/?__a=1&__d=dis", sc));
    }

    for url in endpoints {
        let mut req = client
            .get(&url)
            .timeout(Duration::from_secs(6))
            .header("User-Agent", DESKTOP_CHROME_UA)
            .header("Accept", "*/*")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("X-IG-App-ID", "936619743392459")
            .header("X-ASBD-ID", "129477")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Referer", &referer);
        if let Some(c) = cookie {
            req = req.header("Cookie", c);
        }
        if let Some(ref token) = csrf {
            req = req.header("X-CSRFToken", token.as_str());
        }
        if let Ok(resp) = req.send().await {
            if resp.status().is_success() {
                if let Ok(body) = resp.text().await {
                    if let Some(media) = parse_instagram_api_v1_json(raw_url, &body, extra_headers) {
                        return Some(media);
                    }
                }
            }
        }
    }
    None
}

pub async fn extract_instagram(
    client: &Client,
    raw_url: &str,
    extra_headers: &[HttpHeader],
) -> Result<ExtractedMedia, EngineError> {
    let cookie = find_cookie_header(extra_headers);
    let (shortcode, media_id) = extract_ig_shortcode_or_media_id(raw_url);

    // 1. Authenticated API v1 first when cookies exist (handles private accounts & carousels with music!)
    if cookie.is_some() {
        if let Some(media) =
            try_instagram_api_v1(client, raw_url, shortcode.as_deref(), media_id, extra_headers).await
        {
            return Ok(media);
        }
    }

    // 2. Fast public embed endpoint (~300ms, avoids full SPA shell)
    let mut embed_targets = Vec::new();
    if let Some(primary) = build_ig_embed_url(raw_url) {
        embed_targets.push(primary);
    }
    if let Some(ref sc) = shortcode {
        let alt = format!("https://www.instagram.com/p/{}/embed/captioned/", sc);
        if !embed_targets.contains(&alt) {
            embed_targets.push(alt);
        }
    }
    if embed_targets.is_empty() {
        embed_targets.push(raw_url.to_string());
    }

    for target in embed_targets {
        let mut req = client
            .get(&target)
            .timeout(Duration::from_secs(5))
            .header("User-Agent", DESKTOP_CHROME_UA)
            .header("Accept-Language", "en-US,en;q=0.9");
        if let Some(c) = cookie {
            req = req.header("Cookie", c);
        }
        if let Ok(resp) = req.send().await {
            if let Ok(html) = resp.text().await {
                let mut parsed = parse_meta_html(
                    Platform::Instagram,
                    raw_url,
                    &html,
                    "https://www.instagram.com/",
                );
                if !parsed.items.is_empty() && !parsed.requires_ytdlp_fallback {
                    if let Some(c) = cookie {
                        for item in &mut parsed.items {
                            if item.headers.iter().all(|h| !h.name.eq_ignore_ascii_case("cookie")) {
                                item.headers.push(HttpHeader {
                                    name: "Cookie".to_string(),
                                    value: c.to_string(),
                                });
                            }
                        }
                    }
                    return Ok(parsed);
                }
            }
        }
    }

    // 3. Unauthenticated API v1 fallback if embed returned empty
    if cookie.is_none() {
        if let Some(media) =
            try_instagram_api_v1(client, raw_url, shortcode.as_deref(), media_id, extra_headers).await
        {
            return Ok(media);
        }
    }

    Ok(ExtractedMedia {
        platform: Platform::Instagram,
        source_url: raw_url.to_string(),
        title: "IG Media".to_string(),
        author: None,
        thumbnail_url: None,
        items: Vec::new(),
        requires_ytdlp_fallback: true,
    })
}

pub async fn extract_threads(
    client: &Client,
    raw_url: &str,
    extra_headers: &[HttpHeader],
) -> Result<ExtractedMedia, EngineError> {
    let target = normalize_threads_url(raw_url);
    let cookie = find_cookie_header(extra_headers);
    let csrf = cookie.and_then(|c| extract_cookie_value(c, "csrftoken"));

    // 1. Primary: Desktop Chrome navigation headers -> Threads serves SSR JSON (video_versions, image_versions2, carousel_media)
    let mut desktop_req = client
        .get(&target)
        .timeout(Duration::from_secs(6))
        .header("User-Agent", DESKTOP_CHROME_UA)
        .header(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        )
        .header("Accept-Language", "en-US,en;q=0.9")
        .header("Sec-Fetch-Dest", "document")
        .header("Sec-Fetch-Mode", "navigate")
        .header("Sec-Fetch-Site", "none")
        .header("Sec-Fetch-User", "?1")
        .header("Upgrade-Insecure-Requests", "1");
    if let Some(c) = cookie {
        desktop_req = desktop_req
            .header("Cookie", c)
            .header("X-IG-App-ID", "238260118697367");
        if let Some(ref token) = csrf {
            desktop_req = desktop_req.header("X-CSRFToken", token.as_str());
        }
    }
    let mut og_fallback: Option<ExtractedMedia> = None;

    if let Ok(resp) = desktop_req.send().await {
        let final_url = resp.url().to_string();
        if let Ok(html) = resp.text().await {
            let mut parsed = parse_threads_html(&final_url, &html);
            if let Some(c) = cookie {
                for item in &mut parsed.items {
                    if item.headers.iter().all(|h| !h.name.eq_ignore_ascii_case("cookie")) {
                        item.headers.push(HttpHeader {
                            name: "Cookie".to_string(),
                            value: c.to_string(),
                        });
                    }
                }
            }
            let is_only_og = parsed.items.len() == 1 && parsed.items[0].id == "threads_og_img";
            if !parsed.items.is_empty() && !is_only_og {
                return Ok(parsed);
            }
            if is_only_og {
                og_fallback = Some(parsed);
            }
        }
    }

    // 2. Fallback: public /embed endpoint (works on threads.com & threads.net without login)
    if let Some(embed_url) = build_threads_embed_url(&target) {
        let mut embed_req = client
            .get(&embed_url)
            .timeout(Duration::from_secs(5))
            .header("User-Agent", DESKTOP_CHROME_UA)
            .header("Accept-Language", "en-US,en;q=0.9");
        if let Some(c) = cookie {
            embed_req = embed_req
                .header("Cookie", c)
                .header("X-IG-App-ID", "238260118697367");
            if let Some(ref token) = csrf {
                embed_req = embed_req.header("X-CSRFToken", token.as_str());
            }
        }
        if let Ok(resp) = embed_req.send().await {
            if let Ok(html) = resp.text().await {
                let parsed = parse_threads_html(&target, &html);
                let is_only_og = parsed.items.len() == 1 && parsed.items[0].id == "threads_og_img";
                if !parsed.items.is_empty() && !is_only_og {
                    return Ok(parsed);
                }
                if og_fallback.is_none() && is_only_og {
                    og_fallback = Some(parsed);
                }
            }
        }
    }

    if let Some(fb) = og_fallback {
        return Ok(fb);
    }

    // 3. Fallback: Meta crawler UA for OpenGraph media
    let resp = client
        .get(&target)
        .timeout(Duration::from_secs(5))
        .header("User-Agent", FB_CRAWLER_UA)
        .header("Accept-Language", "en-US,en;q=0.9")
        .send()
        .await
        .map_err(|e| EngineError::Network {
            detail: e.to_string(),
        })?;
    let final_url = resp.url().to_string();
    let html = resp.text().await.map_err(|e| EngineError::Network {
        detail: e.to_string(),
    })?;
    Ok(parse_threads_html(&final_url, &html))
}

pub fn normalize_threads_url(raw_url: &str) -> String {
    let Ok(mut parsed) = Url::parse(raw_url.trim()) else {
        return raw_url.to_string();
    };
    let host = parsed.host_str().unwrap_or("").to_ascii_lowercase();
    if host == "threads.net" || host == "www.threads.net" || host == "threads.com" {
        let _ = parsed.set_host(Some("www.threads.com"));
    }
    parsed.set_fragment(None);
    parsed.to_string()
}

pub fn build_threads_embed_url(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    let segs: Vec<&str> = parsed.path_segments()?.filter(|s| !s.is_empty()).collect();
    // /@user/post/CODE or /t/CODE
    let base = if segs.len() >= 3 && segs[1] == "post" {
        format!("https://www.threads.com/{}/post/{}/embed", segs[0], segs[2])
    } else if segs.len() >= 2 && segs[0] == "t" {
        format!("https://www.threads.com/t/{}/embed", segs[1])
    } else {
        return None;
    };
    Some(base)
}

fn extract_threads_post_code(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    let segs: Vec<&str> = parsed.path_segments()?.filter(|s| !s.is_empty()).collect();
    if segs.len() >= 3 && segs[1] == "post" {
        return Some(segs[2].to_string());
    }
    if segs.len() >= 2 && segs[0] == "t" {
        return Some(segs[1].to_string());
    }
    None
}

fn extract_threads_author(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    parsed
        .path_segments()?
        .find(|s| s.starts_with('@') && s.len() > 1)
        .map(ToString::to_string)
}

pub fn parse_threads_html(source_url: &str, html: &str) -> ExtractedMedia {
    let author = extract_threads_author(source_url);
    let title = extract_meta_content(html, "og:title")
        .or_else(|| extract_meta_content(html, "og:description"))
        .filter(|t| !t.trim().eq_ignore_ascii_case("threads") && !t.trim().is_empty())
        .unwrap_or_else(|| {
            author
                .as_ref()
                .map(|a| format!("Threads Post ({})", a))
                .unwrap_or_else(|| "Threads Post".to_string())
        });
    let og_thumb = extract_meta_content(html, "og:image").filter(|u| is_valid_threads_media_url(u));
    let headers = vec![
        HttpHeader {
            name: "Referer".to_string(),
            value: "https://www.threads.com/".to_string(),
        },
        HttpHeader {
            name: "User-Agent".to_string(),
            value: DESKTOP_CHROME_UA.to_string(),
        },
    ];
    let base_name = sanitize_filename(format!(
        "threads_{}",
        title.chars().take(40).collect::<String>()
    ));

    // Narrow JSON scan around the requested post code's actual media payload (avoids header stubs & replies)
    let scoped_slice: &str = extract_threads_post_code(source_url)
        .and_then(|code| find_threads_post_scope(html, &code))
        .unwrap_or(html);

    let mut assets = Vec::new();
    let mut seen_urls = HashSet::new();

    // 1. Videos with multiple quality variants from "video_versions":[...]
    // Tuple: (width, height, type_code, url)
    let mut video_variants: Vec<(u32, u32, u64, String)> = Vec::new();
    let mut seen_res = HashSet::new();
    for arr in extract_json_arrays_after(scoped_slice, "\"video_versions\":") {
        if let Some(items) = arr.as_array() {
            for item in items {
                let Some(raw_u) = item.get("url").and_then(|v| v.as_str()) else {
                    continue;
                };
                let clean = unescape_json_url(raw_u);
                if !clean.starts_with("http") || !seen_urls.insert(clean.clone()) {
                    continue;
                }
                let w = item.get("width").and_then(|v| v.as_u64()).unwrap_or(0) as u32;
                let h = item.get("height").and_then(|v| v.as_u64()).unwrap_or(0) as u32;
                let vtype = item.get("type").and_then(|v| v.as_u64()).unwrap_or(0);
                if w > 0 && h > 0 && !seen_res.insert((w, h, vtype)) {
                    continue;
                }
                video_variants.push((w, h, vtype, clean));
            }
        }
    }
    video_variants.sort_by(|a, b| {
        let area_a = a.0 as u64 * a.1 as u64;
        let area_b = b.0 as u64 * b.1 as u64;
        let rank = |t: u64| match t {
            101 => 3u8,
            102 => 2u8,
            103 => 1u8,
            _ => 0u8,
        };
        area_b.cmp(&area_a).then_with(|| rank(b.2).cmp(&rank(a.2)))
    });
    for (idx, (w, h, vtype, url)) in video_variants.into_iter().enumerate() {
        let label = if w > 0 && h > 0 {
            let short_side = w.min(h);
            format!("{}p ({}x{}) MP4", short_side, w, h)
        } else {
            match vtype {
                101 => "HD Video (MP4)".to_string(),
                102 => "Standard Video (MP4)".to_string(),
                103 => "SD Video (MP4)".to_string(),
                _ => format!("Video {} (MP4)", idx + 1),
            }
        };
        assets.push(MediaAsset {
            id: format!("threads_vid_{}", idx + 1),
            url,
            filename: format!("{}_{}.mp4", base_name, idx + 1),
            mime_type: Some("video/mp4".to_string()),
            category: MediaCategory::Video,
            quality_label: label,
            width: (w > 0).then_some(w),
            height: (h > 0).then_some(h),
            size_bytes: None,
            is_audio_only: false,
            headers: headers.clone(),
        });
    }

    // OpenGraph / direct video fallback if video_versions absent
    if assets.is_empty() {
        for og_key in ["og:video:secure_url", "og:video"] {
            if let Some(vurl) = extract_meta_content(html, og_key) {
                if vurl.starts_with("http") && seen_urls.insert(vurl.clone()) {
                    assets.push(MediaAsset {
                        id: "threads_og_vid".to_string(),
                        url: vurl,
                        filename: format!("{}.mp4", base_name),
                        mime_type: Some("video/mp4".to_string()),
                        category: MediaCategory::Video,
                        quality_label: "Video (MP4)".to_string(),
                        width: None,
                        height: None,
                        size_bytes: None,
                        is_audio_only: false,
                        headers: headers.clone(),
                    });
                }
            }
        }
    }

    // 2. Photos / Carousel from "image_versions2":{"candidates":[...]}
    let mut photo_order: Vec<String> = Vec::new();
    let mut photo_map: HashMap<String, (FbPhotoCandidate, u64)> = HashMap::new();
    for arr in extract_json_arrays_after(scoped_slice, "\"candidates\":") {
        let Some(cands) = arr.as_array() else {
            continue;
        };
        let mut best: Option<(FbPhotoCandidate, u64)> = None;
        for c in cands {
            let Some(raw_u) = c.get("url").and_then(|v| v.as_str()) else {
                continue;
            };
            let clean = unescape_json_url(raw_u);
            if !is_valid_threads_media_url(&clean) {
                continue;
            }
            let w = c.get("width").and_then(|v| v.as_u64()).and_then(|v| u32::try_from(v).ok());
            let h = c.get("height").and_then(|v| v.as_u64()).and_then(|v| u32::try_from(v).ok());
            if let (Some(ww), Some(hh)) = (w, h) {
                if ww < 200 && hh < 200 {
                    continue;
                }
            }
            let score = threads_photo_score(&clean, w, h);
            let prev_score = best.as_ref().map(|(_, s)| *s).unwrap_or(0);
            if best.is_none() || score > prev_score {
                best = Some((
                    FbPhotoCandidate {
                        url: clean,
                        width: w,
                        height: h,
                        priority: 2,
                    },
                    score,
                ));
            }
        }
        if let Some((cand, score)) = best {
            let key = canonical_fb_photo_key(&cand.url);
            if let Some(existing) = photo_map.get_mut(&key) {
                if score > existing.1 {
                    *existing = (cand, score);
                }
            } else {
                photo_order.push(key.clone());
                photo_map.insert(key, (cand, score));
            }
        }
    }

    // Only emit photos if there are no videos, OR if this is an actual mixed carousel (> 1 photo)
    let has_video = assets.iter().any(|a| a.category == MediaCategory::Video);
    let is_carousel = scoped_slice.contains("\"carousel_media\"");
    let first_photo_thumb = photo_order
        .first()
        .and_then(|k| photo_map.get(k))
        .map(|(c, _)| c.url.clone());
    if !has_video || (is_carousel && photo_order.len() > 1) {
        let total_photos = photo_order.len();
        for (i, key) in photo_order.into_iter().enumerate() {
            if let Some((cand, _)) = photo_map.remove(&key) {
                if !seen_urls.insert(cand.url.clone()) {
                    continue;
                }
                let idx = i + 1;
                let (ext, mime) = infer_image_ext_mime(&cand.url);
                let filename = if total_photos == 1 {
                    format!("{}.{}", base_name, ext)
                } else {
                    format!("{}_photo_{}.{}", base_name, idx, ext)
                };
                let label = match (cand.width, cand.height) {
                    (Some(w), Some(h)) if w > 0 && h > 0 => format!("Photo {} ({}x{})", idx, w, h),
                    _ => format!("Photo {} (Original HD)", idx),
                };
                assets.push(MediaAsset {
                    id: format!("threads_photo_{}", idx),
                    url: cand.url,
                    filename,
                    mime_type: Some(mime.to_string()),
                    category: MediaCategory::Photo,
                    quality_label: label,
                    width: cand.width,
                    height: cand.height,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: headers.clone(),
                });
            }
        }
    }

    // 2b. Optional background/attached audio on Threads photo posts
    if !has_video {
        if let Some(audio_url) = extract_json_audio_url(None, scoped_slice) {
            if seen_urls.insert(audio_url.clone()) {
                assets.push(MediaAsset {
                    id: "threads_audio_1".to_string(),
                    url: audio_url,
                    filename: format!("{}_audio.m4a", base_name),
                    mime_type: Some("audio/mp4".to_string()),
                    category: MediaCategory::Audio,
                    quality_label: "Post Audio (M4A)".to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: true,
                    headers: headers.clone(),
                });
            }
        }
    }

    // 3. Fallback to og:image if no video or JSON photos found
    if assets.is_empty() {
        if let Some(img) = og_thumb.clone() {
            let (ext, mime) = infer_image_ext_mime(&img);
            assets.push(MediaAsset {
                id: "threads_og_img".to_string(),
                url: img,
                filename: format!("{}.{}", base_name, ext),
                mime_type: Some(mime.to_string()),
                category: MediaCategory::Photo,
                quality_label: "Photo".to_string(),
                width: None,
                height: None,
                size_bytes: None,
                is_audio_only: false,
                headers,
            });
        }
    }

    let thumb = og_thumb.or(first_photo_thumb);
    let needs_fallback = assets.is_empty();
    ExtractedMedia {
        platform: Platform::Threads,
        source_url: source_url.to_string(),
        title,
        author,
        thumbnail_url: thumb,
        items: assets,
        requires_ytdlp_fallback: needs_fallback,
    }
}

fn find_threads_post_scope<'a>(html: &'a str, code: &str) -> Option<&'a str> {
    let needle = format!("\"code\":\"{}\"", code);
    let mut cursor = 0;
    while let Some(pos) = html[cursor..].find(&needle) {
        let abs = cursor + pos;
        let start = abs.saturating_sub(8_000);
        let end = (abs + 120_000).min(html.len());
        let slice = &html[start..end];
        if slice.contains("\"video_versions\"")
            || slice.contains("\"image_versions2\"")
            || slice.contains("\"carousel_media\"")
        {
            return Some(slice);
        }
        cursor = abs + needle.len();
    }
    None
}

fn parse_cdn_resize_area(url: &str) -> Option<u64> {
    // Matches Meta CDN resize tokens like _s640x640, _p1080x1080, /s720x720/, /p480x480/
    let bytes = url.as_bytes();
    let mut i = 0;
    while i + 4 < bytes.len() {
        let sep = bytes[i];
        let tag = bytes[i + 1];
        if (sep == b'_' || sep == b'/') && (tag == b's' || tag == b'p') && bytes[i + 2].is_ascii_digit() {
            let mut j = i + 2;
            while j < bytes.len() && bytes[j].is_ascii_digit() {
                j += 1;
            }
            if j < bytes.len() && bytes[j] == b'x' && j + 1 < bytes.len() && bytes[j + 1].is_ascii_digit() {
                let mut k = j + 1;
                while k < bytes.len() && bytes[k].is_ascii_digit() {
                    k += 1;
                }
                if let (Ok(w), Ok(h)) = (url[i + 2..j].parse::<u64>(), url[j + 1..k].parse::<u64>()) {
                    return Some(w * h);
                }
            }
        }
        i += 1;
    }
    None
}

fn threads_photo_score(url: &str, width: Option<u32>, height: Option<u32>) -> u64 {
    let explicit_area = width.unwrap_or(0) as u64 * height.unwrap_or(0) as u64;
    let resize_area = parse_cdn_resize_area(url);
    match resize_area {
        // Original unresized CDN URL always outranks resized _sWxH / _pWxH variants
        None => (u64::MAX / 2).saturating_add(explicit_area),
        Some(r_area) => explicit_area.max(r_area),
    }
}

fn is_valid_threads_media_url(url: &str) -> bool {
    if !url.starts_with("http://") && !url.starts_with("https://") {
        return false;
    }
    let lower = url.to_ascii_lowercase();
    let is_media_host = lower.contains("cdninstagram.com")
        || lower.contains("fbcdn.net")
        || lower.contains("scontent");
    if !is_media_host {
        return false;
    }
    let bad = [
        "static.cdninstagram.com",
        "static.xx.fbcdn.net",
        "/rsrc.php",
        "t51.2885-19",
        "profile_pic",
        "_s150x150",
        "_p150x150",
        "threads_logo",
    ];
    !bad.iter().any(|b| lower.contains(b))
}

fn extract_json_arrays_after(haystack: &str, needle: &str) -> Vec<serde_json::Value> {
    let mut results = Vec::new();
    let mut cursor = 0;
    let all_bytes = haystack.as_bytes();
    while let Some(pos) = haystack[cursor..].find(needle) {
        let mut arr_start = cursor + pos + needle.len();
        while arr_start < all_bytes.len() && all_bytes[arr_start].is_ascii_whitespace() {
            arr_start += 1;
        }
        if arr_start >= all_bytes.len() || all_bytes[arr_start] != b'[' {
            cursor = arr_start.min(haystack.len());
            continue;
        }
        let rest = &haystack[arr_start..];
        let bytes = rest.as_bytes();
        let max_scan = bytes.len().min(16_384);
        let mut depth = 0i32;
        let mut in_str = false;
        let mut escaped = false;
        let mut arr_end = None;

        for (i, &b) in bytes[..max_scan].iter().enumerate() {
            if in_str {
                if escaped {
                    escaped = false;
                } else if b == b'\\' {
                    escaped = true;
                } else if b == b'"' {
                    in_str = false;
                }
            } else {
                match b {
                    b'"' => in_str = true,
                    b'[' => depth += 1,
                    b']' => {
                        depth -= 1;
                        if depth == 0 {
                            arr_end = Some(i + 1);
                            break;
                        }
                    }
                    _ => {}
                }
            }
        }

        if let Some(end) = arr_end {
            if let Ok(val) = serde_json::from_str::<serde_json::Value>(&rest[..end]) {
                results.push(val);
            }
            cursor = arr_start + end;
        } else {
            cursor = arr_start + 1;
        }
        if results.len() >= 30 {
            break;
        }
    }
    results
}

pub async fn extract_facebook(
    client: &Client,
    raw_url: &str,
    extra_headers: &[HttpHeader],
) -> Result<ExtractedMedia, EngineError> {
    let target = normalize_facebook_url(raw_url);
    let cookie = find_cookie_header(extra_headers);

    // 1. Primary: Desktop Chrome navigation headers -> Facebook serves full Comet SSR JSON
    //    containing multi-photo all_subattachments (viewer_image / photo_image) and HD/SD videos.
    let mut desktop_req = client
        .get(&target)
        .timeout(Duration::from_secs(6))
        .header("User-Agent", DESKTOP_CHROME_UA)
        .header(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        )
        .header("Accept-Language", "en-US,en;q=0.9")
        .header("Sec-Fetch-Dest", "document")
        .header("Sec-Fetch-Mode", "navigate")
        .header("Sec-Fetch-Site", "none")
        .header("Sec-Fetch-User", "?1")
        .header("Upgrade-Insecure-Requests", "1");
    if let Some(c) = cookie {
        desktop_req = desktop_req.header("Cookie", c);
    }

    if let Ok(resp) = desktop_req.send().await {
        let final_url = resp.url().to_string();
        if let Ok(html) = resp.text().await {
            let parsed = parse_facebook_html_with_cookie(&final_url, &html, false, cookie);
            if !parsed.items.is_empty() {
                return Ok(parsed);
            }
        }
    }

    // 1b. Authenticated mobile/mbasic fallbacks for private profiles & private groups
    if let Some(c) = cookie {
        for alt_host in ["m.facebook.com", "mbasic.facebook.com"] {
            if let Ok(mut alt_url) = Url::parse(&target) {
                if alt_url.set_host(Some(alt_host)).is_ok() {
                    if let Ok(resp) = client
                        .get(alt_url.as_str())
                        .timeout(Duration::from_secs(6))
                        .header("User-Agent", DESKTOP_CHROME_UA)
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .header("Cookie", c)
                        .send()
                        .await
                    {
                        let final_url = resp.url().to_string();
                        if let Ok(html) = resp.text().await {
                            let parsed = parse_facebook_html_with_cookie(&final_url, &html, false, Some(c));
                            if !parsed.items.is_empty() {
                                return Ok(parsed);
                            }
                        }
                    }
                }
            }
        }
    }

    // 2. Fallback: Crawler UA for OpenGraph media (attaches crawler UA to lookaside.fbsbx.com URLs
    //    so downloads do not receive a few-byte error/stub response).
    let mut crawler_req = client
        .get(&target)
        .timeout(Duration::from_secs(5))
        .header("User-Agent", FB_CRAWLER_UA)
        .header("Accept-Language", "en-US,en;q=0.9");
    if let Some(c) = cookie {
        crawler_req = crawler_req.header("Cookie", c);
    }
    let resp = crawler_req
        .send()
        .await
        .map_err(|e| EngineError::Network {
            detail: e.to_string(),
        })?;
    let final_url = resp.url().to_string();
    let html = resp.text().await.map_err(|e| EngineError::Network {
        detail: e.to_string(),
    })?;
    Ok(parse_facebook_html_with_cookie(&final_url, &html, true, cookie))
}

pub fn normalize_facebook_url(raw_url: &str) -> String {
    let Ok(mut parsed) = Url::parse(raw_url.trim()) else {
        return raw_url.to_string();
    };
    let host = parsed.host_str().unwrap_or("").to_ascii_lowercase();
    if matches!(
        host.as_str(),
        "m.facebook.com"
            | "mbasic.facebook.com"
            | "mobile.facebook.com"
            | "touch.facebook.com"
            | "web.facebook.com"
            | "facebook.com"
    ) {
        let _ = parsed.set_host(Some("www.facebook.com"));
    }
    parsed.to_string()
}

struct FbPhotoCandidate {
    url: String,
    width: Option<u32>,
    height: Option<u32>,
    priority: u8,
}

pub fn parse_facebook_html(source_url: &str, html: &str, is_crawler: bool) -> ExtractedMedia {
    parse_facebook_html_with_cookie(source_url, html, is_crawler, None)
}

fn parse_facebook_html_with_cookie(
    source_url: &str,
    html: &str,
    is_crawler: bool,
    cookie: Option<&str>,
) -> ExtractedMedia {
    let raw_title = extract_meta_content(html, "og:title")
        .filter(|t| !is_generic_fb_title(t))
        .or_else(|| {
            extract_tag_inner(html, "<title>", "</title>")
                .map(|t| t.trim_end_matches(" | Facebook").trim().to_string())
                .filter(|t| !is_generic_fb_title(t))
        })
        .unwrap_or_else(|| "Facebook Post".to_string());
    let thumb = extract_meta_content(html, "og:image").filter(|u| is_valid_fb_photo_url(u));

    let mut base_headers = vec![
        HttpHeader {
            name: "Referer".to_string(),
            value: "https://www.facebook.com/".to_string(),
        },
        HttpHeader {
            name: "User-Agent".to_string(),
            value: DESKTOP_CHROME_UA.to_string(),
        },
    ];
    if let Some(c) = cookie {
        base_headers.push(HttpHeader {
            name: "Cookie".to_string(),
            value: c.to_string(),
        });
    }
    let crawler_headers = vec![
        HttpHeader {
            name: "Referer".to_string(),
            value: "https://www.facebook.com/".to_string(),
        },
        HttpHeader {
            name: "User-Agent".to_string(),
            value: FB_CRAWLER_UA.to_string(),
        },
    ];

    let mut assets = Vec::new();
    let mut seen_urls = HashSet::new();
    let base_name = sanitize_filename(format!(
        "fb_{}",
        raw_title.chars().take(40).collect::<String>()
    ));

    // 1. Videos (HD first, then SD)
    let video_keys = [
        ("\"browser_native_hd_url\":\"", "HD Video (MP4)"),
        ("\"playable_url_quality_hd\":\"", "HD Video (MP4)"),
        ("\"hd_src_no_ratelimit\":\"", "HD Video (MP4)"),
        ("\"hd_src\":\"", "HD Video (MP4)"),
        ("\"browser_native_sd_url\":\"", "SD Video (MP4)"),
        ("\"playable_url\":\"", "SD Video (MP4)"),
        ("\"sd_src_no_ratelimit\":\"", "SD Video (MP4)"),
        ("\"sd_src\":\"", "SD Video (MP4)"),
    ];
    for (needle, label) in video_keys {
        for raw_match in find_all_json_string_values(html, needle) {
            let clean = unescape_json_url(&raw_match);
            if clean.starts_with("http") && seen_urls.insert(clean.clone()) {
                let idx = assets.len() + 1;
                assets.push(MediaAsset {
                    id: format!("fb_vid_{}", idx),
                    url: clean,
                    filename: format!("{}_{}.mp4", base_name, idx),
                    mime_type: Some("video/mp4".to_string()),
                    category: MediaCategory::Video,
                    quality_label: label.to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: base_headers.clone(),
                });
            }
        }
    }

    for og_key in ["og:video:secure_url", "og:video"] {
        if let Some(vurl) = extract_meta_content(html, og_key) {
            if vurl.starts_with("http") && seen_urls.insert(vurl.clone()) {
                let idx = assets.len() + 1;
                assets.push(MediaAsset {
                    id: format!("fb_og_vid_{}", idx),
                    url: vurl,
                    filename: format!("{}.mp4", base_name),
                    mime_type: Some("video/mp4".to_string()),
                    category: MediaCategory::Video,
                    quality_label: "Video (MP4)".to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: base_headers.clone(),
                });
            }
        }
    }

    // 2. Multi-photo & single-photo extraction from Comet SSR JSON
    let mut photo_order: Vec<String> = Vec::new();
    let mut photo_map: HashMap<String, FbPhotoCandidate> = HashMap::new();

    let photo_object_keys = [
        ("\"viewer_image\":", 3u8),
        ("\"photo_image\":", 2u8),
        ("\"full_image\":", 2u8),
        ("\"image\":", 1u8),
    ];

    for (needle, priority) in photo_object_keys {
        for cand in extract_fb_image_objects(html, needle, priority) {
            if !is_valid_fb_photo_url(&cand.url) {
                continue;
            }
            if let (Some(w), Some(h)) = (cand.width, cand.height) {
                if w < 200 && h < 200 {
                    continue;
                }
            }
            let key = canonical_fb_photo_key(&cand.url);
            if let Some(existing) = photo_map.get_mut(&key) {
                let new_area = cand.width.unwrap_or(0) as u64 * cand.height.unwrap_or(0) as u64;
                let old_area =
                    existing.width.unwrap_or(0) as u64 * existing.height.unwrap_or(0) as u64;
                if new_area > old_area || (new_area == old_area && cand.priority > existing.priority)
                {
                    *existing = cand;
                }
            } else {
                photo_order.push(key.clone());
                photo_map.insert(key, cand);
            }
        }
    }

    // Only emit photos if there are no videos, OR if this is a multi-photo album (prevents video cover thumbnail leaking as Photo).
    // Never emit photos when the URL is explicitly a Reel/Watch/Video link and no video was found — fall back to yt-dlp instead.
    let video_only_url = is_video_only_fb_url(source_url);
    let has_video = assets.iter().any(|a| a.category == MediaCategory::Video);
    let first_photo_thumb = photo_order
        .first()
        .and_then(|k| photo_map.get(k))
        .map(|c| c.url.clone());
    if !video_only_url && (!has_video || photo_order.len() > 1) {
        let total_photos = photo_order.len();
        for (i, key) in photo_order.into_iter().enumerate() {
            if let Some(cand) = photo_map.remove(&key) {
                if !seen_urls.insert(cand.url.clone()) {
                    continue;
                }
                let idx = i + 1;
                let (ext, mime) = infer_image_ext_mime(&cand.url);
                let filename = if total_photos == 1 {
                    format!("{}.{}", base_name, ext)
                } else {
                    format!("{}_photo_{}.{}", base_name, idx, ext)
                };
                let label = match (cand.width, cand.height) {
                    (Some(w), Some(h)) if w > 0 && h > 0 => format!("Photo {} ({}x{})", idx, w, h),
                    _ => format!("Photo {}", idx),
                };
                let hdrs = if cand.url.contains("lookaside.fbsbx.com") || is_crawler {
                    crawler_headers.clone()
                } else {
                    base_headers.clone()
                };
                assets.push(MediaAsset {
                    id: format!("fb_photo_{}", idx),
                    url: cand.url,
                    filename,
                    mime_type: Some(mime.to_string()),
                    category: MediaCategory::Photo,
                    quality_label: label,
                    width: cand.width,
                    height: cand.height,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: hdrs,
                });
            }
        }
    }

    // 3. Fallback to og:image only if no video or JSON photos found AND URL is not explicitly a Reel/Video link
    if assets.is_empty() && !video_only_url {
        if let Some(img) = thumb.clone() {
            let (ext, mime) = infer_image_ext_mime(&img);
            let hdrs = if img.contains("lookaside.fbsbx.com") || is_crawler {
                crawler_headers
            } else {
                base_headers
            };
            assets.push(MediaAsset {
                id: "fb_og_img".to_string(),
                url: img,
                filename: format!("{}.{}", base_name, ext),
                mime_type: Some(mime.to_string()),
                category: MediaCategory::Photo,
                quality_label: "Photo".to_string(),
                width: None,
                height: None,
                size_bytes: None,
                is_audio_only: false,
                headers: hdrs,
            });
        }
    }

    let final_thumb = thumb.or(first_photo_thumb).or_else(|| {
        assets
            .iter()
            .find(|a| a.category == MediaCategory::Photo)
            .map(|a| a.url.clone())
    });
    if let Some(ref poster) = final_thumb {
        for item in &mut assets {
            if item.category == MediaCategory::Video
                && item.headers.iter().all(|h| !h.name.eq_ignore_ascii_case("X-Thumb-Url"))
            {
                item.headers.push(HttpHeader {
                    name: "X-Thumb-Url".to_string(),
                    value: poster.clone(),
                });
            }
        }
    }
    let needs_fallback = assets.is_empty();
    ExtractedMedia {
        platform: Platform::Facebook,
        source_url: source_url.to_string(),
        title: raw_title,
        author: None,
        thumbnail_url: final_thumb,
        items: assets,
        requires_ytdlp_fallback: needs_fallback,
    }
}

fn is_video_only_fb_url(raw_url: &str) -> bool {
    let lower = raw_url.to_ascii_lowercase();
    lower.contains("fb.watch/")
        || lower.contains("/reel/")
        || lower.contains("/reels/")
        || lower.contains("/watch")
        || lower.contains("/videos/")
        || lower.contains("/share/r/")
        || lower.contains("/share/v/")
}

fn is_video_only_ig_url(raw_url: &str) -> bool {
    let lower = raw_url.to_ascii_lowercase();
    lower.contains("/reel/") || lower.contains("/reels/") || lower.contains("/tv/")
}

fn is_generic_fb_title(title: &str) -> bool {
    let t = title.trim().to_ascii_lowercase();
    t.is_empty()
        || t == "facebook"
        || t == "error"
        || t.starts_with("log in")
        || t.starts_with("log into facebook")
        || t.starts_with("masuk ke facebook")
}

fn is_valid_fb_photo_url(url: &str) -> bool {
    if !url.starts_with("http://") && !url.starts_with("https://") {
        return false;
    }
    let lower = url.to_ascii_lowercase();
    let is_fb_media_host = lower.contains("scontent")
        || lower.contains("fbcdn.net")
        || lower.contains("lookaside.fbsbx.com/lookaside/crawler/media");
    if !is_fb_media_host {
        return false;
    }
    // Reject static icons, emojis, default avatars, profile pictures, and tiny thumbnail crops
    let rejected_substrings = [
        "static.xx.fbcdn.net",
        "/rsrc.php",
        "emoji.php",
        "fb_icon",
        "safe_image.php",
        "/t1.30497-1/",
        "/t39.30808-1/",
        "/p32x32/",
        "/p40x40/",
        "/p48x48/",
        "/p50x50/",
        "/p60x60/",
        "/p64x64/",
        "/p80x80/",
        "/p100x100/",
        "/p160x160/",
        "/s32x32/",
        "/s40x40/",
        "/s50x50/",
        "/s60x60/",
        "/s100x100/",
        "/s160x160/",
        "_p32x32",
        "_p40x40",
        "_p48x48",
        "_p50x50",
        "_p60x60",
        "_p64x64",
        "_p80x80",
        "_p100x100",
        "_p160x160",
        "_s32x32",
        "_s40x40",
        "_s50x50",
        "_s60x60",
        "_s100x100",
        "_s160x160",
    ];
    !rejected_substrings.iter().any(|bad| lower.contains(bad))
}

fn canonical_fb_photo_key(url: &str) -> String {
    if let Ok(parsed) = Url::parse(url) {
        if parsed
            .host_str()
            .map(|h| h.contains("lookaside.fbsbx.com"))
            .unwrap_or(false)
        {
            if let Some((_, id)) = parsed.query_pairs().find(|(k, _)| k == "media_id") {
                return format!("media_id:{}", id);
            }
        }
        if let Some(seg) = parsed.path_segments().and_then(|mut s| s.rfind(|p| !p.is_empty())) {
            return seg.to_string();
        }
    }
    url.to_string()
}

fn infer_image_ext_mime(url: &str) -> (&'static str, &'static str) {
    let path = Url::parse(url)
        .map(|u| u.path().to_ascii_lowercase())
        .unwrap_or_else(|_| url.to_ascii_lowercase());
    if path.ends_with(".png") {
        ("png", "image/png")
    } else if path.ends_with(".webp") {
        ("webp", "image/webp")
    } else {
        ("jpg", "image/jpeg")
    }
}

fn extract_fb_image_objects(html: &str, needle: &str, priority: u8) -> Vec<FbPhotoCandidate> {
    let mut results = Vec::new();
    let mut cursor = 0;
    while let Some(pos) = html[cursor..].find(needle) {
        let mut obj_start = cursor + pos + needle.len();
        let all_bytes = html.as_bytes();
        while obj_start < all_bytes.len() && all_bytes[obj_start].is_ascii_whitespace() {
            obj_start += 1;
        }
        if obj_start >= all_bytes.len() || all_bytes[obj_start] != b'{' {
            cursor = obj_start.min(html.len());
            continue;
        }
        let rest = &html[obj_start..];
        let bytes = rest.as_bytes();
        let max_scan = bytes.len().min(1024);
        let mut depth = 0i32;
        let mut in_str = false;
        let mut escaped = false;
        let mut obj_end = None;

        for (i, &b) in bytes[..max_scan].iter().enumerate() {
            if in_str {
                if escaped {
                    escaped = false;
                } else if b == b'\\' {
                    escaped = true;
                } else if b == b'"' {
                    in_str = false;
                }
            } else {
                match b {
                    b'"' => in_str = true,
                    b'{' => depth += 1,
                    b'}' => {
                        depth -= 1;
                        if depth == 0 {
                            obj_end = Some(i + 1);
                            break;
                        }
                    }
                    _ => {}
                }
            }
        }

        if let Some(end) = obj_end {
            if let Ok(val) = serde_json::from_str::<serde_json::Value>(&rest[..end]) {
                if let Some(uri) = val.get("uri").and_then(|v| v.as_str()) {
                    let clean = unescape_json_url(uri);
                    let width = val
                        .get("width")
                        .and_then(|v| v.as_u64())
                        .and_then(|v| u32::try_from(v).ok());
                    let height = val
                        .get("height")
                        .and_then(|v| v.as_u64())
                        .and_then(|v| u32::try_from(v).ok());
                    results.push(FbPhotoCandidate {
                        url: clean,
                        width,
                        height,
                        priority,
                    });
                }
            }
            cursor = obj_start + end;
        } else {
            cursor = obj_start + 1;
        }

        if results.len() >= 60 {
            break;
        }
    }
    results
}

fn build_ig_embed_url(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url).ok()?;
    let segs: Vec<&str> = parsed.path_segments()?.filter(|s| !s.is_empty()).collect();
    if segs.len() >= 2 && matches!(segs[0], "p" | "reel" | "reels" | "tv") {
        let kind = if segs[0] == "reels" { "reel" } else { segs[0] };
        return Some(format!(
            "https://www.instagram.com/{}/{}/embed/captioned/",
            kind, segs[1]
        ));
    }
    None
}

pub fn parse_meta_html(
    platform: Platform,
    source_url: &str,
    html: &str,
    referer: &str,
) -> ExtractedMedia {
    if platform == Platform::Instagram {
        return parse_instagram_html(source_url, html, referer);
    }
    let prefix = match platform {
        Platform::Threads => "threads",
        Platform::Facebook => "fb",
        _ => "meta",
    };
    let title = extract_meta_content(html, "og:title")
        .unwrap_or_else(|| format!("{} Media", prefix.to_uppercase()));
    let thumb = extract_meta_content(html, "og:image");
    let headers = vec![HttpHeader {
        name: "Referer".to_string(),
        value: referer.to_string(),
    }];

    let mut assets = Vec::new();
    let mut seen = HashSet::new();
    let base_name = sanitize_filename(format!("{}_{}", prefix, title.chars().take(40).collect::<String>()));

    let video_keys = [
        ("\"browser_native_hd_url\":\"", "HD Video MP4"),
        ("\"playable_url_quality_hd\":\"", "HD Video MP4"),
        ("\"video_url\":\"", "Video MP4"),
        ("\"browser_native_sd_url\":\"", "SD Video MP4"),
        ("\"playable_url\":\"", "SD Video MP4"),
    ];
    for (needle, label) in video_keys {
        for raw_match in find_all_json_string_values(html, needle) {
            let clean = unescape_json_url(&raw_match);
            if clean.starts_with("http") && seen.insert(clean.clone()) {
                assets.push(MediaAsset {
                    id: format!("{}_vid_{}", prefix, assets.len()),
                    url: clean,
                    filename: format!("{}_{}.mp4", base_name, assets.len() + 1),
                    mime_type: Some("video/mp4".to_string()),
                    category: MediaCategory::Video,
                    quality_label: label.to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: headers.clone(),
                });
            }
        }
    }

    for og_key in ["og:video:secure_url", "og:video"] {
        if let Some(vurl) = extract_meta_content(html, og_key) {
            if vurl.starts_with("http") && seen.insert(vurl.clone()) {
                assets.push(MediaAsset {
                    id: format!("{}_og_vid_{}", prefix, assets.len()),
                    url: vurl,
                    filename: format!("{}.mp4", base_name),
                    mime_type: Some("video/mp4".to_string()),
                    category: MediaCategory::Video,
                    quality_label: "Video MP4".to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: headers.clone(),
                });
            }
        }
    }

    if assets.is_empty() {
        for raw_match in find_all_json_string_values(html, "\"display_url\":\"") {
            let clean = unescape_json_url(&raw_match);
            if clean.starts_with("http") && seen.insert(clean.clone()) {
                let idx = assets.len() + 1;
                assets.push(MediaAsset {
                    id: format!("{}_photo_{}", prefix, idx),
                    url: clean,
                    filename: format!("{}_photo_{}.jpg", base_name, idx),
                    mime_type: Some("image/jpeg".to_string()),
                    category: MediaCategory::Photo,
                    quality_label: format!("Photo {}", idx),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: headers.clone(),
                });
            }
        }
    }

    if assets.is_empty() {
        if let Some(img) = thumb.clone() {
            if img.starts_with("http") {
                assets.push(MediaAsset {
                    id: format!("{}_og_img", prefix),
                    url: img,
                    filename: format!("{}.jpg", base_name),
                    mime_type: Some("image/jpeg".to_string()),
                    category: MediaCategory::Photo,
                    quality_label: "Photo".to_string(),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers,
                });
            }
        }
    }

    let needs_fallback = assets.is_empty();
    ExtractedMedia {
        platform,
        source_url: source_url.to_string(),
        title,
        author: None,
        thumbnail_url: thumb,
        items: assets,
        requires_ytdlp_fallback: needs_fallback,
    }
}

fn extract_json_from_escaped_js_string(
    html: &str,
    escaped_marker: &str,
    json_needle: &str,
    open: u8,
    close: u8,
    max_scan: usize,
) -> Option<serde_json::Value> {
    let mut cursor = 0;
    let bytes = html.as_bytes();
    while let Some(rel) = html[cursor..].find(escaped_marker) {
        let marker_pos = cursor + rel;
        // Walk backwards to find the unescaped opening '"' of the enclosing JS string literal
        let mut start = marker_pos;
        let search_floor = marker_pos.saturating_sub(max_scan);
        let mut quote_start = None;
        while start > search_floor {
            start -= 1;
            if bytes[start] == b'"' {
                let mut slashes = 0usize;
                let mut k = start;
                while k > 0 && bytes[k - 1] == b'\\' {
                    slashes += 1;
                    k -= 1;
                }
                if slashes % 2 == 0 {
                    quote_start = Some(start);
                    break;
                }
            }
        }
        if let Some(qs) = quote_start {
            // Walk forwards from qs + 1 to find the matching unescaped closing '"'
            let limit = (qs + 1 + max_scan).min(bytes.len());
            let mut i = qs + 1;
            let mut escaped = false;
            let mut quote_end = None;
            while i < limit {
                if escaped {
                    escaped = false;
                } else if bytes[i] == b'\\' {
                    escaped = true;
                } else if bytes[i] == b'"' {
                    quote_end = Some(i + 1);
                    break;
                }
                i += 1;
            }
            if let Some(qe) = quote_end {
                if let Ok(decoded) = serde_json::from_str::<String>(&html[qs..qe]) {
                    if let Some(val) = extract_json_value_after(&decoded, json_needle, open, close, max_scan) {
                        return Some(val);
                    }
                }
                cursor = qe;
                continue;
            }
        }
        cursor = marker_pos + escaped_marker.len();
    }
    None
}

pub fn parse_instagram_html(source_url: &str, html: &str, referer: &str) -> ExtractedMedia {
    let headers = vec![HttpHeader {
        name: "Referer".to_string(),
        value: referer.to_string(),
    }];

    // 1. Prefer structured post JSON (shortcode_media / xdt_shortcode_media), raw or JS-escaped
    let post_obj = extract_json_value_after(html, "\"shortcode_media\":", b'{', b'}', 1_048_576)
        .or_else(|| extract_json_value_after(html, "\"xdt_shortcode_media\":", b'{', b'}', 1_048_576))
        .or_else(|| {
            extract_json_from_escaped_js_string(
                html,
                "\\\"shortcode_media\\\":",
                "\"shortcode_media\":",
                b'{',
                b'}',
                1_048_576,
            )
        })
        .or_else(|| {
            extract_json_from_escaped_js_string(
                html,
                "\\\"xdt_shortcode_media\\\":",
                "\"xdt_shortcode_media\":",
                b'{',
                b'}',
                1_048_576,
            )
        });

    let author = post_obj.as_ref().and_then(|post| {
        post.pointer("/user/username")
            .or_else(|| post.pointer("/owner/username"))
            .and_then(|v| v.as_str())
            .filter(|u| !u.trim().is_empty())
            .map(|u| format!("@{}", u.trim()))
    });
    let json_title = post_obj.as_ref().and_then(|post| {
        post.pointer("/caption/text")
            .or_else(|| post.pointer("/edge_media_to_caption/edges/0/node/text"))
            .and_then(|v| v.as_str())
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
            .map(|s| s.chars().take(100).collect::<String>())
    });
    let title = extract_meta_content(html, "og:title")
        .filter(|t| !t.eq_ignore_ascii_case("Instagram"))
        .or(json_title)
        .unwrap_or_else(|| {
            author
                .as_ref()
                .map(|a| format!("Post by {}", a.trim_start_matches('@')))
                .unwrap_or_else(|| "IG Media".to_string())
        });
    let base_name = sanitize_filename(format!("ig_{}", title.chars().take(40).collect::<String>()));

    struct IgAcc<'a> {
        base_name: &'a str,
        headers: &'a [HttpHeader],
        assets: Vec<MediaAsset>,
        seen_urls: HashSet<String>,
        seen_photo_keys: HashSet<String>,
        photo_count: usize,
        video_count: usize,
        audio_count: usize,
        thumb: Option<String>,
    }

    impl<'a> IgAcc<'a> {
        fn push_photo(&mut self, url: String, w: Option<u32>, h: Option<u32>, slide_num: Option<usize>) {
            if !url.starts_with("http") {
                return;
            }
            let key = canonical_fb_photo_key(&url);
            if !self.seen_photo_keys.insert(key) || !self.seen_urls.insert(url.clone()) {
                return;
            }
            if self.thumb.is_none() {
                self.thumb = Some(url.clone());
            }
            self.photo_count += 1;
            let (ext, mime) = infer_image_ext_mime(&url);
            let label = match (slide_num, w, h) {
                (Some(sn), Some(ww), Some(hh)) if ww > 0 && hh > 0 => {
                    format!("Slide {} · Photo ({}x{})", sn, ww, hh)
                }
                (Some(sn), _, _) => format!("Slide {} · Photo", sn),
                (None, Some(ww), Some(hh)) if ww > 0 && hh > 0 => {
                    format!("Photo {} ({}x{})", self.photo_count, ww, hh)
                }
                _ => format!("Photo {}", self.photo_count),
            };
            let (id, filename) = if let Some(sn) = slide_num {
                (
                    format!("ig_slide_{}_photo", sn),
                    format!("{}_slide_{}.{}", self.base_name, sn, ext),
                )
            } else {
                (
                    format!("ig_photo_{}", self.photo_count),
                    format!("{}_photo_{}.{}", self.base_name, self.photo_count, ext),
                )
            };
            self.assets.push(MediaAsset {
                id,
                url,
                filename,
                mime_type: Some(mime.to_string()),
                category: MediaCategory::Photo,
                quality_label: label,
                width: w,
                height: h,
                size_bytes: None,
                is_audio_only: false,
                headers: self.headers.to_vec(),
            });
        }

        fn push_video(
            &mut self,
            url: String,
            w: Option<u32>,
            h: Option<u32>,
            custom_label: Option<String>,
            slide_num: Option<usize>,
            poster: Option<&str>,
        ) {
            if !url.starts_with("http") || !self.seen_urls.insert(url.clone()) {
                return;
            }
            self.video_count += 1;
            let label = custom_label.unwrap_or_else(|| match (slide_num, w, h) {
                (Some(sn), Some(ww), Some(hh)) if ww > 0 && hh > 0 => {
                    format!("Slide {} · {}p Video (MP4)", sn, ww.min(hh))
                }
                (Some(sn), _, _) => format!("Slide {} · Video (MP4)", sn),
                (None, Some(ww), Some(hh)) if ww > 0 && hh > 0 => {
                    format!("{}p ({}x{}) MP4", ww.min(hh), ww, hh)
                }
                _ => format!("Video {} (MP4)", self.video_count),
            });
            let (id, filename) = if let Some(sn) = slide_num {
                (
                    format!("ig_slide_{}_vid", sn),
                    format!("{}_slide_{}.mp4", self.base_name, sn),
                )
            } else {
                (
                    format!("ig_vid_{}", self.video_count),
                    format!("{}_{}.mp4", self.base_name, self.video_count),
                )
            };
            let mut item_headers = self.headers.to_vec();
            if let Some(p) = poster.filter(|u| u.starts_with("http")) {
                item_headers.push(HttpHeader {
                    name: "X-Thumb-Url".to_string(),
                    value: p.to_string(),
                });
            }
            self.assets.push(MediaAsset {
                id,
                url,
                filename,
                mime_type: Some("video/mp4".to_string()),
                category: MediaCategory::Video,
                quality_label: label,
                width: w,
                height: h,
                size_bytes: None,
                is_audio_only: false,
                headers: item_headers,
            });
        }

        fn push_audio(&mut self, url: String, slide_num: Option<usize>) {
            if !url.starts_with("http") || !self.seen_urls.insert(url.clone()) {
                return;
            }
            self.audio_count += 1;
            let (filename, label) = if let Some(sn) = slide_num {
                (
                    format!("{}_slide_{}_audio.m4a", self.base_name, sn),
                    format!("Slide {} · Audio (M4A)", sn),
                )
            } else {
                (
                    format!("{}_audio.m4a", self.base_name),
                    "Post Audio (M4A)".to_string(),
                )
            };
            self.assets.push(MediaAsset {
                id: format!("ig_audio_{}", self.audio_count),
                url,
                filename,
                mime_type: Some("audio/mp4".to_string()),
                category: MediaCategory::Audio,
                quality_label: label,
                width: None,
                height: None,
                size_bytes: None,
                is_audio_only: true,
                headers: self.headers.to_vec(),
            });
        }
    }

    let mut acc = IgAcc {
        base_name: &base_name,
        headers: &headers,
        assets: Vec::new(),
        seen_urls: HashSet::new(),
        seen_photo_keys: HashSet::new(),
        photo_count: 0,
        video_count: 0,
        audio_count: 0,
        thumb: extract_meta_content(html, "og:image").filter(|u| u.starts_with("http")),
    };

    let mut handled_structured = false;
    if let Some(ref post) = post_obj {
        let carousel_slides: Vec<&serde_json::Value> = if let Some(edges) = post
            .pointer("/edge_sidecar_to_children/edges")
            .and_then(|v| v.as_array())
        {
            edges.iter().filter_map(|e| e.get("node")).collect()
        } else if let Some(arr) = post.get("carousel_media").and_then(|v| v.as_array()) {
            arr.iter().collect()
        } else {
            Vec::new()
        };

        if !carousel_slides.is_empty() {
            handled_structured = true;
            for (idx, slide) in carousel_slides.iter().enumerate() {
                let slide_num = idx + 1;
                let slide_poster = extract_best_ig_photo_from_node(slide).map(|(u, _, _)| u);
                if is_ig_video_node(slide) {
                    let vids = extract_ig_videos_from_node(slide);
                    if let Some((w, h, vurl)) = vids.into_iter().next() {
                        acc.push_video(
                            vurl,
                            (w > 0).then_some(w),
                            (h > 0).then_some(h),
                            None,
                            Some(slide_num),
                            slide_poster.as_deref(),
                        );
                    }
                    if acc.thumb.is_none() {
                        acc.thumb = slide_poster;
                    }
                } else if let Some((purl, w, h)) = extract_best_ig_photo_from_node(slide) {
                    acc.push_photo(purl, w, h, Some(slide_num));
                }
                if let Some(slide_audio) = find_audio_url_in_json(slide) {
                    acc.push_audio(slide_audio, Some(slide_num));
                }
            }
        } else if is_ig_video_node(post) {
            handled_structured = true;
            let poster = extract_best_ig_photo_from_node(post).map(|(u, _, _)| u);
            for (w, h, vurl) in extract_ig_videos_from_node(post) {
                acc.push_video(
                    vurl,
                    (w > 0).then_some(w),
                    (h > 0).then_some(h),
                    None,
                    None,
                    poster.as_deref(),
                );
            }
            if acc.thumb.is_none() {
                acc.thumb = poster;
            }
        } else if let Some((purl, w, h)) = extract_best_ig_photo_from_node(post) {
            handled_structured = true;
            acc.push_photo(purl, w, h, None);
        }
    }

    // 2. Standalone carousel_media / edge_sidecar_to_children if outer post_obj wasn't found
    if !handled_structured {
        let standalone_slides: Option<Vec<serde_json::Value>> =
            extract_json_value_after(html, "\"carousel_media\":", b'[', b']', 1_048_576)
                .or_else(|| {
                    extract_json_from_escaped_js_string(
                        html,
                        "\\\"carousel_media\\\":",
                        "\"carousel_media\":",
                        b'[',
                        b']',
                        1_048_576,
                    )
                })
                .and_then(|v| v.as_array().cloned())
                .filter(|a| !a.is_empty())
                .or_else(|| {
                    extract_json_value_after(html, "\"edge_sidecar_to_children\":", b'{', b'}', 1_048_576)
                        .or_else(|| {
                            extract_json_from_escaped_js_string(
                                html,
                                "\\\"edge_sidecar_to_children\\\":",
                                "\"edge_sidecar_to_children\":",
                                b'{',
                                b'}',
                                1_048_576,
                            )
                        })
                        .and_then(|v| v.get("edges").and_then(|e| e.as_array()).cloned())
                        .map(|edges| edges.into_iter().filter_map(|e| e.get("node").cloned()).collect::<Vec<_>>())
                        .filter(|a| !a.is_empty())
                });

        if let Some(slides) = standalone_slides {
            handled_structured = true;
            for (idx, slide) in slides.iter().enumerate() {
                let slide_num = idx + 1;
                let slide_poster = extract_best_ig_photo_from_node(slide).map(|(u, _, _)| u);
                if is_ig_video_node(slide) {
                    if let Some((w, h, vurl)) = extract_ig_videos_from_node(slide).into_iter().next() {
                        acc.push_video(
                            vurl,
                            (w > 0).then_some(w),
                            (h > 0).then_some(h),
                            None,
                            Some(slide_num),
                            slide_poster.as_deref(),
                        );
                    }
                    if acc.thumb.is_none() {
                        acc.thumb = slide_poster;
                    }
                } else if let Some((purl, w, h)) = extract_best_ig_photo_from_node(slide) {
                    acc.push_photo(purl, w, h, Some(slide_num));
                }
                if let Some(slide_audio) = find_audio_url_in_json(slide) {
                    acc.push_audio(slide_audio, Some(slide_num));
                }
            }
        }
    }

    // 3. Plain HTML fallback (only when no structured post/carousel JSON was present)
    if !handled_structured {
        let explicit_photo_only = (html.contains("\"is_video\":false") || html.contains("\"media_type\":1"))
            && !html.contains("\"is_video\":true")
            && !html.contains("\"media_type\":2");

        if !explicit_photo_only {
            let video_keys = [
                ("\"browser_native_hd_url\":\"", "HD Video MP4"),
                ("\"playable_url_quality_hd\":\"", "HD Video MP4"),
                ("\"video_url\":\"", "Video MP4"),
                ("\"browser_native_sd_url\":\"", "SD Video MP4"),
                ("\"playable_url\":\"", "SD Video MP4"),
            ];
            for (needle, label) in video_keys {
                for raw_match in find_all_json_string_values(html, needle) {
                    let clean = unescape_json_url(&raw_match);
                    acc.push_video(clean, None, None, Some(label.to_string()), None, None);
                }
            }
            for og_key in ["og:video:secure_url", "og:video"] {
                if let Some(vurl) = extract_meta_content(html, og_key) {
                    acc.push_video(vurl, None, None, Some("Video MP4".to_string()), None, None);
                }
            }
        }

        let video_only_url = is_video_only_ig_url(source_url);
        if acc.video_count == 0 && !video_only_url {
            for raw_match in find_all_json_string_values(html, "\"display_url\":\"") {
                let clean = unescape_json_url(&raw_match);
                acc.push_photo(clean, None, None, None);
            }
            if acc.assets.is_empty() {
                if let Some(img) = acc.thumb.clone() {
                    acc.push_photo(img, None, None, None);
                }
            }
        } else if acc.thumb.is_none() {
            acc.thumb = find_all_json_string_values(html, "\"display_url\":\"")
                .into_iter()
                .map(|m| unescape_json_url(&m))
                .find(|u| u.starts_with("http"));
        }
    }

    // 4. Optional background audio track (photo carousels with music, or reels with separate audio URL)
    if let Some(audio_url) = extract_json_audio_url(post_obj.as_ref(), html) {
        acc.push_audio(audio_url, None);
    }

    let needs_fallback = acc.assets.is_empty()
        || (is_video_only_ig_url(source_url) && acc.video_count == 0);
    if needs_fallback && is_video_only_ig_url(source_url) && acc.video_count == 0 {
        acc.assets.clear();
    }
    ExtractedMedia {
        platform: Platform::Instagram,
        source_url: source_url.to_string(),
        title,
        author,
        thumbnail_url: acc.thumb,
        items: acc.assets,
        requires_ytdlp_fallback: needs_fallback,
    }
}

fn is_ig_video_node(node: &serde_json::Value) -> bool {
    if node.get("is_video").and_then(|v| v.as_bool()) == Some(true) {
        return true;
    }
    if node.get("media_type").and_then(|v| v.as_u64()) == Some(2) {
        return true;
    }
    if node.get("__typename").and_then(|v| v.as_str()) == Some("GraphVideo") {
        return true;
    }
    if node
        .get("video_versions")
        .and_then(|v| v.as_array())
        .map(|a| !a.is_empty())
        .unwrap_or(false)
    {
        return true;
    }
    node.get("video_url")
        .and_then(|v| v.as_str())
        .map(|s| s.starts_with("http"))
        .unwrap_or(false)
}

fn extract_ig_videos_from_node(node: &serde_json::Value) -> Vec<(u32, u32, String)> {
    let mut out: Vec<(u32, u32, String)> = Vec::new();
    let mut seen = HashSet::new();
    if let Some(arr) = node.get("video_versions").and_then(|v| v.as_array()) {
        for item in arr {
            let Some(raw_u) = item.get("url").and_then(|v| v.as_str()) else {
                continue;
            };
            let clean = unescape_json_url(raw_u);
            if !clean.starts_with("http") || !seen.insert(clean.clone()) {
                continue;
            }
            let w = item.get("width").and_then(|v| v.as_u64()).unwrap_or(0) as u32;
            let h = item.get("height").and_then(|v| v.as_u64()).unwrap_or(0) as u32;
            out.push((w, h, clean));
        }
        out.sort_by(|a, b| (b.0 as u64 * b.1 as u64).cmp(&(a.0 as u64 * a.1 as u64)));
    }
    if out.is_empty() {
        if let Some(raw_u) = node.get("video_url").and_then(|v| v.as_str()) {
            let clean = unescape_json_url(raw_u);
            if clean.starts_with("http") {
                let w = node
                    .pointer("/dimensions/width")
                    .and_then(|v| v.as_u64())
                    .unwrap_or(0) as u32;
                let h = node
                    .pointer("/dimensions/height")
                    .and_then(|v| v.as_u64())
                    .unwrap_or(0) as u32;
                out.push((w, h, clean));
            }
        }
    }
    out
}

fn extract_best_ig_photo_from_node(
    node: &serde_json::Value,
) -> Option<(String, Option<u32>, Option<u32>)> {
    if let Some(cands) = node
        .pointer("/image_versions2/candidates")
        .and_then(|v| v.as_array())
    {
        let mut best: Option<(String, Option<u32>, Option<u32>, u64)> = None;
        for c in cands {
            let Some(raw_u) = c.get("url").and_then(|v| v.as_str()) else {
                continue;
            };
            let clean = unescape_json_url(raw_u);
            if !clean.starts_with("http") {
                continue;
            }
            let w = c.get("width").and_then(|v| v.as_u64()).and_then(|v| u32::try_from(v).ok());
            let h = c.get("height").and_then(|v| v.as_u64()).and_then(|v| u32::try_from(v).ok());
            let score = threads_photo_score(&clean, w, h);
            if best.as_ref().map(|b| score > b.3).unwrap_or(true) {
                best = Some((clean, w, h, score));
            }
        }
        if let Some((u, w, h, _)) = best {
            return Some((u, w, h));
        }
    }
    if let Some(raw_u) = node.get("display_url").and_then(|v| v.as_str()) {
        let clean = unescape_json_url(raw_u);
        if clean.starts_with("http") {
            let w = node
                .pointer("/dimensions/width")
                .and_then(|v| v.as_u64())
                .and_then(|v| u32::try_from(v).ok());
            let h = node
                .pointer("/dimensions/height")
                .and_then(|v| v.as_u64())
                .and_then(|v| u32::try_from(v).ok());
            return Some((clean, w, h));
        }
    }
    None
}

fn find_audio_url_in_json(val: &serde_json::Value) -> Option<String> {
    match val {
        serde_json::Value::Object(map) => {
            for key in ["progressive_download_url", "audio_url", "audio_src"] {
                if let Some(raw) = map.get(key).and_then(|v| v.as_str()) {
                    let clean = unescape_json_url(raw);
                    if clean.starts_with("http") {
                        return Some(clean);
                    }
                }
            }
            for v in map.values() {
                if let Some(found) = find_audio_url_in_json(v) {
                    return Some(found);
                }
            }
            None
        }
        serde_json::Value::Array(arr) => {
            for v in arr {
                if let Some(found) = find_audio_url_in_json(v) {
                    return Some(found);
                }
            }
            None
        }
        _ => None,
    }
}

fn extract_json_audio_url(post: Option<&serde_json::Value>, html: &str) -> Option<String> {
    if let Some(p) = post {
        if let Some(u) = find_audio_url_in_json(p) {
            return Some(u);
        }
    }
    for needle in ["\"progressive_download_url\":\"", "\"audio_url\":\"", "\"audio_src\":\""] {
        for raw in find_all_json_string_values(html, needle) {
            let clean = unescape_json_url(&raw);
            if clean.starts_with("http") {
                return Some(clean);
            }
        }
    }
    None
}

fn extract_json_value_after(
    haystack: &str,
    needle: &str,
    open: u8,
    close: u8,
    max_scan: usize,
) -> Option<serde_json::Value> {
    let mut cursor = 0;
    let all_bytes = haystack.as_bytes();
    while let Some(pos) = haystack[cursor..].find(needle) {
        let mut start = cursor + pos + needle.len();
        while start < all_bytes.len() && all_bytes[start].is_ascii_whitespace() {
            start += 1;
        }
        if start >= all_bytes.len() || all_bytes[start] != open {
            cursor = start.min(haystack.len());
            continue;
        }
        let rest = &haystack[start..];
        let bytes = rest.as_bytes();
        let limit = bytes.len().min(max_scan);
        let mut depth = 0i32;
        let mut in_str = false;
        let mut escaped = false;
        let mut end = None;
        for (i, &b) in bytes[..limit].iter().enumerate() {
            if in_str {
                if escaped {
                    escaped = false;
                } else if b == b'\\' {
                    escaped = true;
                } else if b == b'"' {
                    in_str = false;
                }
            } else if b == b'"' {
                in_str = true;
            } else if b == open {
                depth += 1;
            } else if b == close {
                depth -= 1;
                if depth == 0 {
                    end = Some(i + 1);
                    break;
                }
            }
        }
        if let Some(e) = end {
            if let Ok(val) = serde_json::from_str::<serde_json::Value>(&rest[..e]) {
                return Some(val);
            }
            cursor = start + e;
        } else {
            cursor = start + 1;
        }
    }
    None
}

fn find_all_json_string_values(haystack: &str, needle: &str) -> Vec<String> {
    let mut results = Vec::new();
    let mut cursor = 0;
    while let Some(pos) = haystack[cursor..].find(needle) {
        let start = cursor + pos + needle.len();
        let rest = &haystack[start..];
        let mut end = 0;
        let bytes = rest.as_bytes();
        let mut escaped = false;
        while end < bytes.len() {
            if escaped {
                escaped = false;
            } else if bytes[end] == b'\\' {
                escaped = true;
            } else if bytes[end] == b'"' {
                break;
            }
            end += 1;
        }
        if end > 0 && end < bytes.len() {
            results.push(rest[..end].to_string());
        }
        cursor = start + end + 1;
        if results.len() >= 20 {
            break;
        }
    }
    results
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_mobile_facebook_hosts() {
        assert_eq!(
            normalize_facebook_url("https://m.facebook.com/story.php?story_fbid=123&id=456"),
            "https://www.facebook.com/story.php?story_fbid=123&id=456"
        );
        assert_eq!(
            normalize_facebook_url("https://mbasic.facebook.com/user/posts/123"),
            "https://www.facebook.com/user/posts/123"
        );
        assert_eq!(
            normalize_facebook_url("https://fb.watch/abc123/"),
            "https://fb.watch/abc123/"
        );
    }

    #[test]
    fn parses_facebook_multi_photo_post_and_dedupes_resolutions() {
        let html = r#"
            <html>
            <head>
                <meta property="og:title" content="Weekend Trip Album" />
                <meta property="og:image" content="https://static.xx.fbcdn.net/rsrc.php/v3/y/r/fb_icon.png" />
            </head>
            <body>
                <script type="application/json" data-sjs>
                {
                  "profile": {"image":{"uri":"https:\/\/scontent-cgk1-1.xx.fbcdn.net\/v\/t39.30808-1\/avatar_n.jpg","width":40,"height":40}},
                  "all_subattachments": {
                    "nodes": [
                      {
                        "media": {
                          "photo_image": {"uri":"https:\/\/scontent-cgk1-1.xx.fbcdn.net\/v\/t39.30808-6\/111_n.jpg?stp=dst-jpg_p720x720","width":720,"height":480},
                          "viewer_image": {"uri":"https:\/\/scontent-cgk1-1.xx.fbcdn.net\/v\/t39.30808-6\/111_n.jpg?oh=full","width":2048,"height":1365}
                        }
                      },
                      {
                        "media": {
                          "photo_image": {"uri":"https:\/\/scontent-cgk1-1.xx.fbcdn.net\/v\/t39.30808-6\/222_n.jpg?oh=ok","width":1440,"height":1080}
                        }
                      },
                      {
                        "media": {
                          "image": {"uri":"https:\/\/scontent-cgk1-1.xx.fbcdn.net\/v\/t39.30808-6\/333_n.png?oh=ok","width":1200,"height":900}
                        }
                      }
                    ]
                  }
                }
                </script>
            </body>
            </html>
        "#;

        let res = parse_facebook_html("https://www.facebook.com/user/posts/123", html, false);
        assert_eq!(res.title, "Weekend Trip Album");
        assert!(!res.requires_ytdlp_fallback);
        assert_eq!(res.items.len(), 3);
        assert_eq!(res.items[0].width, Some(2048));
        assert_eq!(res.items[0].height, Some(1365));
        assert!(res.items[0].url.contains("oh=full"));
        assert_eq!(res.items[1].width, Some(1440));
        assert!(res.items[2].filename.ends_with(".png"));
    }

    #[test]
    fn crawler_lookaside_attaches_crawler_user_agent_and_rejects_static_icon() {
        let crawler_html = r#"
            <html><head>
                <meta property="og:title" content="Photo Post" />
                <meta property="og:image" content="https://lookaside.fbsbx.com/lookaside/crawler/media/?media_id=987654" />
            </head></html>
        "#;
        let res = parse_facebook_html("https://www.facebook.com/share/p/xyz/", crawler_html, true);
        assert_eq!(res.items.len(), 1);
        assert!(res.items[0]
            .headers
            .iter()
            .any(|h| h.name == "User-Agent" && h.value.contains("facebookexternalhit")));

        let login_html = r#"
            <html><head>
                <meta property="og:title" content="Log into Facebook" />
                <meta property="og:image" content="https://static.xx.fbcdn.net/rsrc.php/v3/y/r/fb_icon_325x325.png" />
            </head></html>
        "#;
        let login_res = parse_facebook_html("https://www.facebook.com/login/", login_html, true);
        assert!(login_res.items.is_empty());
        assert!(login_res.requires_ytdlp_fallback);
    }

    #[test]
    fn parses_threads_video_qualities_and_carousel_photos() {
        assert_eq!(
            build_threads_embed_url("https://www.threads.com/@demo/post/C9AbCdEf/?xmt=1").as_deref(),
            Some("https://www.threads.com/@demo/post/C9AbCdEf/embed")
        );

        let video_html = r#"
            <html><head><meta property="og:title" content="Threads Clip" /></head>
            <body><script type="application/json">
            {"code":"C9AbCdEf","video_versions":[
                {"type":101,"width":720,"height":1280,"url":"https:\/\/scontent.cdninstagram.com\/v\/720.mp4"},
                {"type":102,"width":1080,"height":1920,"url":"https:\/\/scontent.cdninstagram.com\/v\/1080.mp4"}
            ],"image_versions2":{"candidates":[
                {"width":1080,"height":1920,"url":"https:\/\/scontent.cdninstagram.com\/v\/poster.jpg"}
            ]}}
            </script></body></html>
        "#;
        let v = parse_threads_html("https://www.threads.com/@demo/post/C9AbCdEf", video_html);
        assert!(!v.requires_ytdlp_fallback);
        assert_eq!(v.items.len(), 2);
        assert!(v.items[0].quality_label.contains("1080p"));
        assert!(v.items[1].quality_label.contains("720p"));
        assert!(v.thumbnail_url.as_deref().unwrap_or("").contains("poster.jpg"));

        // Ensure original unresized photo beats resized _s640x640 even when width/height are null
        let photo_html = r#"
            <html><head><meta property="og:title" content="HD Photo" /></head>
            <body>
            <script>{"code":"P999"}</script>
            <script type="application/json">
            {"code":"P999","image_versions2":{"candidates":[
                {"url":"https:\/\/scontent.cdninstagram.com\/v\/pic_n.jpg?stp=dst-jpg_e35_s640x640_tt6"},
                {"url":"https:\/\/scontent.cdninstagram.com\/v\/pic_n.jpg?stp=dst-jpg_e35_tt6"}
            ]}}
            </script></body></html>
        "#;
        let p = parse_threads_html("https://www.threads.com/@demo/post/P999", photo_html);
        assert_eq!(p.items.len(), 1);
        assert!(!p.items[0].url.contains("s640x640"));
        assert!(p.items[0].url.contains("dst-jpg_e35_tt6"));
    }

    #[test]
    fn instagram_photo_carousel_with_music_emits_photos_and_audio_zero_video() {
        let html = r#"
            <html><head>
                <meta property="og:title" content="Autumn Vibes" />
                <meta property="og:video" content="https://scontent.cdninstagram.com/unrelated_page_reel.mp4" />
            </head>
            <body><script>
            {"shortcode_media":{
                "__typename":"GraphSidecar",
                "is_video":false,
                "edge_sidecar_to_children":{"edges":[
                    {"node":{"__typename":"GraphImage","is_video":false,"display_url":"https:\/\/scontent.cdninstagram.com\/v\/slide1.jpg","dimensions":{"width":1080,"height":1350}}},
                    {"node":{"__typename":"GraphImage","is_video":false,"display_url":"https:\/\/scontent.cdninstagram.com\/v\/slide2.jpg","dimensions":{"width":1080,"height":1350}}}
                ]},
                "music_metadata":{
                    "music_info":{"music_asset_info":{"progressive_download_url":"https:\/\/scontent.cdninstagram.com\/v\/bgm.m4a"}}
                }
            }}
            </script></body></html>
        "#;
        let res = parse_meta_html(
            Platform::Instagram,
            "https://www.instagram.com/p/ABC123/",
            html,
            "https://www.instagram.com/",
        );
        let photos: Vec<_> = res.items.iter().filter(|i| i.category == MediaCategory::Photo).collect();
        let videos: Vec<_> = res.items.iter().filter(|i| i.category == MediaCategory::Video).collect();
        let audios: Vec<_> = res.items.iter().filter(|i| i.category == MediaCategory::Audio).collect();
        assert_eq!(photos.len(), 2);
        assert_eq!(videos.len(), 0);
        assert_eq!(audios.len(), 1);
        assert!(audios[0].url.contains("bgm.m4a"));
    }

    #[test]
    fn instagram_video_reel_emits_video_only_zero_photo() {
        let html = r#"
            <html><head><meta property="og:title" content="Skate Reel" /></head>
            <body><script>
            {"shortcode_media":{
                "__typename":"GraphVideo",
                "is_video":true,
                "display_url":"https:\/\/scontent.cdninstagram.com\/v\/cover.jpg",
                "video_versions":[
                    {"width":720,"height":1280,"url":"https:\/\/scontent.cdninstagram.com\/v\/reel_720.mp4"},
                    {"width":1080,"height":1920,"url":"https:\/\/scontent.cdninstagram.com\/v\/reel_1080.mp4"}
                ]
            }}
            </script></body></html>
        "#;
        let res = parse_meta_html(
            Platform::Instagram,
            "https://www.instagram.com/reel/XYZ789/",
            html,
            "https://www.instagram.com/",
        );
        let photos: Vec<_> = res.items.iter().filter(|i| i.category == MediaCategory::Photo).collect();
        let videos: Vec<_> = res.items.iter().filter(|i| i.category == MediaCategory::Video).collect();
        assert_eq!(videos.len(), 2);
        assert_eq!(photos.len(), 0);
        assert!(videos[0].url.contains("reel_1080.mp4"));
        assert!(res.thumbnail_url.as_deref().unwrap_or("").contains("cover.jpg"));
    }

    #[test]
    fn facebook_video_post_does_not_leak_cover_thumbnail_as_photo() {
        let html = r#"
            <html><head><meta property="og:title" content="FB Clip" /></head>
            <body><script>
            {
              "browser_native_hd_url":"https:\/\/video.fbcdn.net\/hd.mp4",
              "image":{"uri":"https:\/\/scontent.fbcdn.net\/v\/cover_poster.jpg","width":1080,"height":1920}
            }
            </script></body></html>
        "#;
        let res = parse_facebook_html("https://www.facebook.com/reel/12345", html, false);
        assert_eq!(res.items.iter().filter(|i| i.category == MediaCategory::Video).count(), 1);
        assert_eq!(res.items.iter().filter(|i| i.category == MediaCategory::Photo).count(), 0);
        assert!(res.thumbnail_url.as_deref().unwrap_or("").contains("cover_poster.jpg"));
    }

    #[test]
    fn converts_ig_shortcode_to_exact_media_id() {
        assert_eq!(
            ig_shortcode_to_media_id("CyzdRsaS22u"),
            Some(3221046917765754286u128)
        );
        assert_eq!(
            extract_ig_shortcode_or_media_id("https://www.instagram.com/p/CyzdRsaS22u/?img_index=1"),
            (Some("CyzdRsaS22u".to_string()), Some(3221046917765754286u128))
        );
        assert_eq!(
            extract_ig_shortcode_or_media_id("https://www.instagram.com/stories/x1zziiy/3221046917765754286/"),
            (None, Some(3221046917765754286u128))
        );
    }

    #[test]
    fn instagram_api_v1_private_photo_carousel_with_music_emits_photos_and_audio_zero_video() {
        let json = r#"{
            "items": [{
                "media_type": 8,
                "user": {"username": "x1zziiy"},
                "caption": {"text": "Private carousel memories"},
                "carousel_media": [
                    {
                        "media_type": 1,
                        "image_versions2": {"candidates": [
                            {"width": 640, "height": 800, "url": "https://scontent.cdninstagram.com/v/p1_small.jpg?stp=dst-jpg_s640x640"},
                            {"width": 1080, "height": 1350, "url": "https://scontent.cdninstagram.com/v/p1_orig.jpg"}
                        ]}
                    },
                    {
                        "media_type": 1,
                        "image_versions2": {"candidates": [
                            {"width": 1080, "height": 1350, "url": "https://scontent.cdninstagram.com/v/p2_orig.jpg"}
                        ]}
                    }
                ],
                "music_metadata": {
                    "music_info": {
                        "music_asset_info": {
                            "progressive_download_url": "https://scontent.cdninstagram.com/v/track.m4a"
                        }
                    }
                }
            }]
        }"#;
        let hdrs = vec![HttpHeader {
            name: "Cookie".to_string(),
            value: "sessionid=abc; csrftoken=xyz".to_string(),
        }];
        let res = parse_instagram_api_v1_json(
            "https://www.instagram.com/p/CyzdRsaS22u/",
            json,
            &hdrs,
        )
        .expect("should parse IG API v1 carousel");
        assert_eq!(res.author.as_deref(), Some("@x1zziiy"));
        assert!(!res.requires_ytdlp_fallback);
        let photos: Vec<_> = res.items.iter().filter(|i| i.category == MediaCategory::Photo).collect();
        let videos: Vec<_> = res.items.iter().filter(|i| i.category == MediaCategory::Video).collect();
        let audios: Vec<_> = res.items.iter().filter(|i| i.category == MediaCategory::Audio).collect();
        assert_eq!(photos.len(), 2);
        assert_eq!(videos.len(), 0);
        assert_eq!(audios.len(), 1);
        assert!(photos[0].url.contains("p1_orig.jpg"));
        assert!(audios[0].url.contains("track.m4a"));
    }

    #[test]
    fn instagram_api_v1_mixed_carousel_deduplicates_video_versions_per_slide() {
        let json = r#"{
            "items": [{
                "media_type": 8,
                "user": {"username": "google"},
                "caption": {"text": "Mixed carousel demo"},
                "carousel_media": [
                    {
                        "media_type": 1,
                        "image_versions2": {"candidates": [
                            {"width": 1080, "height": 1350, "url": "https://scontent.cdninstagram.com/v/slide1.jpg"}
                        ]}
                    },
                    {
                        "media_type": 2,
                        "image_versions2": {"candidates": [
                            {"width": 1080, "height": 1920, "url": "https://scontent.cdninstagram.com/v/slide2_poster.jpg"}
                        ]},
                        "video_versions": [
                            {"width": 540, "height": 960, "url": "https://scontent.cdninstagram.com/v/slide2_sd.mp4"},
                            {"width": 1080, "height": 1920, "url": "https://scontent.cdninstagram.com/v/slide2_hd.mp4"}
                        ]
                    }
                ],
                "music_metadata": {
                    "music_info": {
                        "music_asset_info": {
                            "progressive_download_url": "https://scontent.cdninstagram.com/v/music.m4a"
                        }
                    }
                }
            }]
        }"#;
        let res = parse_instagram_api_v1_json(
            "https://www.instagram.com/p/DgdL5zPmjFX/",
            json,
            &[],
        )
        .expect("should parse mixed IG carousel");
        assert_eq!(res.items.len(), 3);
        assert_eq!(res.items[0].category, MediaCategory::Photo);
        assert!(res.items[0].quality_label.starts_with("Slide 1"));
        assert_eq!(res.items[1].category, MediaCategory::Video);
        assert!(res.items[1].quality_label.starts_with("Slide 2"));
        assert!(res.items[1].url.contains("slide2_hd.mp4"));
        assert!(res.items[1].headers.iter().any(|h| h.name == "X-Thumb-Url" && h.value.contains("slide2_poster.jpg")));
        assert_eq!(res.items[2].category, MediaCategory::Audio);
    }

    #[test]
    fn instagram_embed_escaped_js_string_carousel_parses_mixed_slides() {
        let inner = r#"{"gql_data":{"shortcode_media":{"__typename":"GraphSidecar","owner":{"username":"google"},"edge_media_to_caption":{"edges":[{"node":{"text":"Escaped embed carousel"}}]},"edge_sidecar_to_children":{"edges":[{"node":{"__typename":"GraphImage","is_video":false,"display_url":"https://scontent.cdninstagram.com/v/s1.jpg","dimensions":{"width":1080,"height":1350}}},{"node":{"__typename":"GraphVideo","is_video":true,"display_url":"https://scontent.cdninstagram.com/v/s2_poster.jpg","video_url":"https://scontent.cdninstagram.com/v/s2.mp4","dimensions":{"width":1080,"height":1920}}}]}}}}"#;
        let escaped = serde_json::to_string(inner).unwrap();
        let html = format!(
            r#"<html><head><title>Instagram</title></head><body><script>new ServerJS().handle({{"require":[["PolarisEmbed",null,[{}]]]}});</script></body></html>"#,
            escaped
        );
        let res = parse_instagram_html(
            "https://www.instagram.com/p/DgdL5zPmjFX/",
            &html,
            "https://www.instagram.com/",
        );
        assert!(!res.requires_ytdlp_fallback);
        assert_eq!(res.author.as_deref(), Some("@google"));
        assert_eq!(res.title, "Escaped embed carousel");
        assert_eq!(res.items.len(), 2);
        assert_eq!(res.items[0].category, MediaCategory::Photo);
        assert!(res.items[0].quality_label.starts_with("Slide 1"));
        assert_eq!(res.items[1].category, MediaCategory::Video);
        assert!(res.items[1].quality_label.starts_with("Slide 2"));
        assert!(res.items[1].url.contains("s2.mp4"));
    }

    #[test]
    fn instagram_and_facebook_reel_urls_never_fall_back_to_cover_photo() {
        let ig_html = r#"<html><head><meta property="og:image" content="https://scontent.cdninstagram.com/v/reel_cover.jpg" /></head><body></body></html>"#;
        let ig = parse_instagram_html(
            "https://www.instagram.com/reel/DhjXvaFhXfE/",
            ig_html,
            "https://www.instagram.com/",
        );
        assert!(ig.items.is_empty());
        assert!(ig.requires_ytdlp_fallback);

        let fb_html = r#"<html><head><meta property="og:image" content="https://scontent.fbcdn.net/v/reel_cover.jpg" /></head><body></body></html>"#;
        let fb = parse_facebook_html(
            "https://www.facebook.com/reel/1234567890/",
            fb_html,
            false,
        );
        assert!(fb.items.is_empty());
        assert!(fb.requires_ytdlp_fallback);
    }
}
