use std::time::Duration;

use reqwest::Client;
use serde_json::Value;
use url::Url;

use crate::downloader::sanitize_filename;
use crate::model::{EngineError, ExtractedMedia, HttpHeader, MediaAsset, MediaCategory, Platform};

const X_WEB_BEARER: &str = "Bearer AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA";

fn find_cookie(extra_headers: &[HttpHeader]) -> Option<&str> {
    extra_headers
        .iter()
        .find(|h| h.name.eq_ignore_ascii_case("cookie") && !h.value.trim().is_empty())
        .map(|h| h.value.as_str())
}

fn extract_cookie_val(cookie: &str, name: &str) -> Option<String> {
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
    let Some(tweet_id) = extract_tweet_id(raw_url) else {
        return Err(EngineError::InvalidUrl {
            detail: "Could not find X/Twitter status ID".to_string(),
        });
    };

    // Try the platform before anonymous third-party helpers.
    let token = ((tweet_id.parse::<u64>().unwrap_or(1) as f64 / 1e15) * std::f64::consts::PI)
        .to_string()
        .replace(['0', '.'], "");
    let syndication_url = format!(
        "https://cdn.syndication.twimg.com/tweet-result?id={}&lang=en&token={}",
        tweet_id, token
    );
    if let Ok(resp) = client
        .get(&syndication_url)
        .timeout(Duration::from_secs(4))
        .send()
        .await
    {
        if resp.status().is_success() {
            if let Ok(body) = resp.text().await {
                if let Ok(parsed) = parse_syndication_json(raw_url, &tweet_id, &body) {
                    if !parsed.items.is_empty() {
                        return Ok(parsed);
                    }
                }
            }
        }
    }

    if allow_mirrors {
        // 1. Fast FxTwitter JSON API (~250ms, no auth, returns HD MP4 + photos)
        let fx_url = format!("https://api.fxtwitter.com/status/{}", tweet_id);
        if let Ok(resp) = client.get(&fx_url).timeout(Duration::from_secs(4)).send().await {
            if resp.status().is_success() {
                if let Ok(body) = resp.text().await {
                    if let Ok(parsed) = parse_fxtwitter_json(raw_url, &tweet_id, &body) {
                        if !parsed.items.is_empty() {
                            return Ok(parsed);
                        }
                    }
                }
            }
        }

        // 3. Fallback: VxTwitter JSON API
        let vx_url = format!("https://api.vxtwitter.com/Twitter/status/{}", tweet_id);
        if let Ok(resp) = client.get(&vx_url).timeout(Duration::from_secs(4)).send().await {
            if resp.status().is_success() {
                if let Ok(body) = resp.text().await {
                    if let Ok(parsed) = parse_vxtwitter_json(raw_url, &tweet_id, &body) {
                        if !parsed.items.is_empty() {
                            return Ok(parsed);
                        }
                    }
                }
            }
        }
    }

    // Authenticated fallback for protected/private X accounts when auth_token + ct0 cookies are present
    if let Some(cookie) = find_cookie(extra_headers) {
        let has_auth = extract_cookie_val(cookie, "auth_token").is_some();
        if let (true, Some(ct0)) = (has_auth, extract_cookie_val(cookie, "ct0")) {
            let vars = format!(
                "{{\"tweetId\":\"{}\",\"withCommunity\":false,\"includePromotedContent\":false,\"withVoice\":false}}",
                tweet_id
            );
            let features = r#"{"creator_subscriptions_tweet_preview_api_enabled":true,"tweetypie_unmention_optimization_enabled":true,"responsive_web_edit_tweet_api_enabled":true,"graphql_is_translatable_rweb_tweet_is_translatable_enabled":true,"view_counts_everywhere_api_enabled":true,"longform_notetweets_consumption_enabled":true,"responsive_web_twitter_article_tweet_consumption_enabled":false,"tweet_awards_web_tipping_enabled":false,"freedom_of_speech_not_reach_fetch_enabled":true,"standardized_nudges_misinfo":true,"tweet_with_visibility_results_prefer_gql_limited_actions_policy_enabled":true,"longform_notetweets_rich_text_read_enabled":true,"longform_notetweets_inline_media_enabled":true,"responsive_web_graphql_exclude_directive_enabled":true,"verified_phone_label_enabled":false,"responsive_web_media_download_video_enabled":true,"responsive_web_graphql_skip_user_profile_image_extensions_enabled":false,"responsive_web_graphql_timeline_navigation_enabled":true,"responsive_web_enhance_cards_enabled":false}"#;
            if let Ok(mut gql_url) = Url::parse("https://x.com/i/api/graphql/0hWvDhmW8YQ-S_ib3azIrw/TweetResultByRestId") {
                gql_url
                    .query_pairs_mut()
                    .append_pair("variables", &vars)
                    .append_pair("features", features);
                if let Ok(resp) = client
                    .get(gql_url.as_str())
                    .timeout(Duration::from_secs(6))
                    .header("Cookie", cookie)
                    .header("x-csrf-token", &ct0)
                    .header("Authorization", X_WEB_BEARER)
                    .header("x-twitter-auth-type", "OAuth2Session")
                    .header("x-twitter-active-user", "yes")
                    .header("Referer", "https://x.com/")
                    .send()
                    .await
                {
                    if resp.status().is_success() {
                        if let Ok(body) = resp.text().await {
                            if let Ok(parsed) = parse_x_authenticated_json(raw_url, &tweet_id, &body) {
                                if !parsed.items.is_empty() {
                                    return Ok(parsed);
                                }
                            }
                        }
                    }
                }
            }

            let v1_url = format!(
                "https://api.x.com/1.1/statuses/show.json?id={}&tweet_mode=extended&include_entities=true",
                tweet_id
            );
            if let Ok(resp) = client
                .get(&v1_url)
                .timeout(Duration::from_secs(6))
                .header("Cookie", cookie)
                .header("x-csrf-token", &ct0)
                .header("Authorization", X_WEB_BEARER)
                .header("x-twitter-auth-type", "OAuth2Session")
                .header("x-twitter-active-user", "yes")
                .header("Referer", "https://x.com/")
                .send()
                .await
            {
                if resp.status().is_success() {
                    if let Ok(body) = resp.text().await {
                        if let Ok(parsed) = parse_x_authenticated_json(raw_url, &tweet_id, &body) {
                            if !parsed.items.is_empty() {
                                return Ok(parsed);
                            }
                        }
                    }
                }
            }
        }
    }

    Ok(ExtractedMedia {
        platform: Platform::TwitterX,
        source_url: raw_url.to_string(),
        title: format!("X Post {}", tweet_id),
        author: None,
        thumbnail_url: None,
        items: Vec::new(),
        requires_ytdlp_fallback: true,
    })
}

fn parse_x_authenticated_json(
    source_url: &str,
    tweet_id: &str,
    body: &str,
) -> Result<ExtractedMedia, EngineError> {
    let root: Value = serde_json::from_str(body).map_err(|e| EngineError::Network {
        detail: e.to_string(),
    })?;
    let gql_result = root
        .pointer("/data/tweetResult/result/tweet")
        .or_else(|| root.pointer("/data/tweetResult/result"));
    let legacy = gql_result
        .and_then(|r| r.get("legacy"))
        .unwrap_or(&root);

    let title = legacy
        .get("full_text")
        .or_else(|| legacy.get("text"))
        .and_then(Value::as_str)
        .unwrap_or("X Post")
        .chars()
        .take(100)
        .collect::<String>();
    let author = gql_result
        .and_then(|r| r.pointer("/core/user_results/result/legacy/screen_name"))
        .or_else(|| root.pointer("/user/screen_name"))
        .and_then(Value::as_str)
        .map(|s| format!("@{}", s));

    let base_name = sanitize_filename(format!("x_{}", tweet_id));
    let mut assets = Vec::new();
    let mut thumb: Option<String> = None;

    if let Some(media) = legacy
        .pointer("/extended_entities/media")
        .and_then(Value::as_array)
    {
        for (idx, m) in media.iter().enumerate() {
            let mtype = m.get("type").and_then(Value::as_str).unwrap_or("");
            if thumb.is_none() {
                thumb = m
                    .get("media_url_https")
                    .and_then(Value::as_str)
                    .map(ToString::to_string);
            }
            if mtype == "photo" {
                if let Some(u) = m.get("media_url_https").and_then(Value::as_str) {
                    let orig = if u.contains('?') {
                        format!("{}&name=orig", u)
                    } else {
                        format!("{}?name=orig", u)
                    };
                    assets.push(MediaAsset {
                        id: format!("x_auth_photo_{}", idx),
                        url: orig,
                        filename: format!("{}_photo_{}.jpg", base_name, idx + 1),
                        mime_type: Some("image/jpeg".to_string()),
                        category: MediaCategory::Photo,
                        quality_label: format!("Photo {} (Orig)", idx + 1),
                        width: None,
                        height: None,
                        size_bytes: None,
                        is_audio_only: false,
                        headers: Vec::new(),
                    });
                }
            } else if mtype == "video" || mtype == "animated_gif" {
                if let Some(variants) = m.pointer("/video_info/variants").and_then(Value::as_array) {
                    let mut mp4s: Vec<(u64, String)> = variants
                        .iter()
                        .filter(|v| {
                            v.get("content_type")
                                .and_then(Value::as_str)
                                .map(|ct| ct.contains("mp4"))
                                .unwrap_or(false)
                        })
                        .filter_map(|v| {
                            let url = v.get("url").and_then(Value::as_str)?.to_string();
                            let br = v.get("bitrate").and_then(Value::as_u64).unwrap_or(0);
                            Some((br, url))
                        })
                        .collect();
                    mp4s.sort_by(|a, b| b.0.cmp(&a.0));
                    for (v_idx, (br, vurl)) in mp4s.into_iter().enumerate() {
                        let parsed_h = parse_resolution_from_url(&vurl);
                        let label = match (parsed_h, br > 0) {
                            (Some(h), true) => format!("{}p MP4 ({} kbps)", h, br / 1000),
                            (Some(h), false) => format!("{}p MP4", h),
                            (None, true) => format!("MP4 ({} kbps)", br / 1000),
                            (None, false) => "GIF MP4".to_string(),
                        };
                        assets.push(MediaAsset {
                            id: format!("x_auth_vid_{}_{}", idx, v_idx),
                            url: vurl,
                            filename: format!("{}_{}.mp4", base_name, v_idx + 1),
                            mime_type: Some("video/mp4".to_string()),
                            category: MediaCategory::Video,
                            quality_label: label,
                            width: None,
                            height: parsed_h,
                            size_bytes: None,
                            is_audio_only: false,
                            headers: Vec::new(),
                        });
                    }
                }
            }
        }
    }

    let needs_fallback = assets.is_empty();
    Ok(ExtractedMedia {
        platform: Platform::TwitterX,
        source_url: source_url.to_string(),
        title,
        author,
        thumbnail_url: thumb,
        items: assets,
        requires_ytdlp_fallback: needs_fallback,
    })
}

fn parse_vxtwitter_json(
    source_url: &str,
    tweet_id: &str,
    body: &str,
) -> Result<ExtractedMedia, EngineError> {
    let root: Value = serde_json::from_str(body).map_err(|e| EngineError::Network {
        detail: e.to_string(),
    })?;
    let title = root
        .get("text")
        .and_then(Value::as_str)
        .unwrap_or("X Post")
        .chars()
        .take(100)
        .collect();
    let author = root
        .get("user_screen_name")
        .and_then(Value::as_str)
        .map(|s| format!("@{}", s));
    let base_name = sanitize_filename(format!("x_{}", tweet_id));
    let mut assets = Vec::new();
    let mut thumb = None;

    if let Some(arr) = root.get("media_extended").and_then(Value::as_array) {
        for (idx, m) in arr.iter().enumerate() {
            let mtype = m.get("type").and_then(Value::as_str).unwrap_or("");
            let Some(u) = m.get("url").and_then(Value::as_str) else { continue };
            if thumb.is_none() {
                thumb = m.get("thumbnail_url").and_then(Value::as_str).map(ToString::to_string);
            }
            if mtype == "image" {
                assets.push(MediaAsset {
                    id: format!("vx_photo_{}", idx),
                    url: u.to_string(),
                    filename: format!("{}_photo_{}.jpg", base_name, idx + 1),
                    mime_type: Some("image/jpeg".to_string()),
                    category: MediaCategory::Photo,
                    quality_label: format!("Photo {}", idx + 1),
                    width: None,
                    height: None,
                    size_bytes: None,
                    is_audio_only: false,
                    headers: Vec::new(),
                });
            } else {
                assets.push(MediaAsset {
                    id: format!("vx_vid_{}", idx),
                    url: u.to_string(),
                    filename: format!("{}_{}.mp4", base_name, idx + 1),
                    mime_type: Some("video/mp4".to_string()),
                    category: MediaCategory::Video,
                    quality_label: "Video MP4".to_string(),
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
        platform: Platform::TwitterX,
        source_url: source_url.to_string(),
        title,
        author,
        thumbnail_url: thumb,
        items: assets,
        requires_ytdlp_fallback: needs_fallback,
    })
}

pub fn extract_tweet_id(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url).ok()?;
    let segs: Vec<&str> = parsed.path_segments()?.collect();
    for pair in segs.windows(2) {
        if (pair[0] == "status" || pair[0] == "statuses")
            && !pair[1].is_empty()
            && pair[1].chars().all(|c| c.is_ascii_digit())
        {
            return Some(pair[1].to_string());
        }
    }
    None
}

pub fn parse_syndication_json(
    source_url: &str,
    tweet_id: &str,
    body: &str,
) -> Result<ExtractedMedia, EngineError> {
    let root: Value = serde_json::from_str(body).map_err(|e| EngineError::Network {
        detail: format!("X JSON parse failed: {}", e),
    })?;

    let text = root
        .get("text")
        .and_then(Value::as_str)
        .unwrap_or("X Post")
        .chars()
        .take(100)
        .collect::<String>();
    let author = root
        .pointer("/user/screen_name")
        .and_then(Value::as_str)
        .map(|s| format!("@{}", s));

    let base_name = sanitize_filename(format!("x_{}", tweet_id));
    let mut assets = Vec::new();
    let mut thumb: Option<String> = None;

    if let Some(details) = root.get("mediaDetails").and_then(Value::as_array) {
        for (idx, m) in details.iter().enumerate() {
            let mtype = m.get("type").and_then(Value::as_str).unwrap_or("");
            if thumb.is_none() {
                thumb = m.get("media_url_https").and_then(Value::as_str).map(ToString::to_string);
            }
            if mtype == "photo" {
                if let Some(u) = m.get("media_url_https").and_then(Value::as_str) {
                    let orig = format!("{}?name=orig", u);
                    assets.push(MediaAsset {
                        id: format!("x_photo_{}", idx),
                        url: orig,
                        filename: format!("{}_photo_{}.jpg", base_name, idx + 1),
                        mime_type: Some("image/jpeg".to_string()),
                        category: MediaCategory::Photo,
                        quality_label: format!("Photo {} (Orig)", idx + 1),
                        width: None,
                        height: None,
                        size_bytes: None,
                        is_audio_only: false,
                        headers: Vec::new(),
                    });
                }
            } else if mtype == "video" || mtype == "animated_gif" {
                if let Some(variants) = m.pointer("/video_info/variants").and_then(Value::as_array) {
                    let mut mp4s: Vec<(u64, String)> = variants
                        .iter()
                        .filter(|v| {
                            v.get("content_type")
                                .and_then(Value::as_str)
                                .map(|ct| ct.contains("mp4"))
                                .unwrap_or(false)
                        })
                        .filter_map(|v| {
                            let url = v.get("url").and_then(Value::as_str)?.to_string();
                            let br = v.get("bitrate").and_then(Value::as_u64).unwrap_or(0);
                            Some((br, url))
                        })
                        .collect();
                    mp4s.sort_by(|a, b| b.0.cmp(&a.0));
                    for (v_idx, (br, vurl)) in mp4s.into_iter().enumerate() {
                        let parsed_h = parse_resolution_from_url(&vurl);
                        let label = match (parsed_h, br > 0) {
                            (Some(h), true) => format!("{}p MP4 ({} kbps)", h, br / 1000),
                            (Some(h), false) => format!("{}p MP4", h),
                            (None, true) => format!("MP4 ({} kbps)", br / 1000),
                            (None, false) => "GIF MP4".to_string(),
                        };
                        assets.push(MediaAsset {
                            id: format!("x_vid_{}_{}", idx, v_idx),
                            url: vurl,
                            filename: format!("{}_{}.mp4", base_name, v_idx + 1),
                            mime_type: Some("video/mp4".to_string()),
                            category: MediaCategory::Video,
                            quality_label: label,
                            width: None,
                            height: parsed_h,
                            size_bytes: None,
                            is_audio_only: false,
                            headers: Vec::new(),
                        });
                    }
                }
            }
        }
    }

    let needs_fallback = assets.is_empty();
    Ok(ExtractedMedia {
        platform: Platform::TwitterX,
        source_url: source_url.to_string(),
        title: text,
        author,
        thumbnail_url: thumb,
        items: assets,
        requires_ytdlp_fallback: needs_fallback,
    })
}

fn parse_fxtwitter_json(
    source_url: &str,
    tweet_id: &str,
    body: &str,
) -> Result<ExtractedMedia, EngineError> {
    let root: Value = serde_json::from_str(body).map_err(|e| EngineError::Network {
        detail: e.to_string(),
    })?;
    let tweet = root.get("tweet").ok_or_else(|| EngineError::Network {
        detail: "FxTwitter tweet missing".to_string(),
    })?;
    let title = tweet
        .get("text")
        .and_then(Value::as_str)
        .unwrap_or("X Post")
        .chars()
        .take(100)
        .collect();
    let author = tweet
        .pointer("/author/screen_name")
        .and_then(Value::as_str)
        .map(|s| format!("@{}", s));
    let base_name = sanitize_filename(format!("x_{}", tweet_id));
    let mut assets = Vec::new();
    let mut thumb = None;

    if let Some(videos) = tweet.pointer("/media/videos").and_then(Value::as_array) {
        for (idx, v) in videos.iter().enumerate() {
            if thumb.is_none() {
                thumb = v.get("thumbnail_url").and_then(Value::as_str).map(ToString::to_string);
            }
            let src_h = v.get("height").and_then(Value::as_u64).map(|x| x as u32);
            let src_w = v.get("width").and_then(Value::as_u64).map(|x| x as u32);
            let mut added_variant = false;
            if let Some(variants) = v.get("variants").and_then(Value::as_array) {
                let mut mp4s: Vec<(u32, u64, String)> = variants
                    .iter()
                    .filter(|vr| {
                        vr.get("content_type")
                            .and_then(Value::as_str)
                            .map(|ct| ct.contains("mp4"))
                            .unwrap_or(false)
                    })
                    .filter_map(|vr| {
                        let u = vr.get("url").and_then(Value::as_str)?.to_string();
                        let br = vr.get("bitrate").and_then(Value::as_u64).unwrap_or(0);
                        let h = parse_resolution_from_url(&u).unwrap_or(0);
                        Some((h, br, u))
                    })
                    .collect();
                mp4s.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| b.1.cmp(&a.1)));
                let mut seen_res = std::collections::HashSet::new();
                for (v_idx, (h, br, vurl)) in mp4s.into_iter().enumerate() {
                    let key = if h > 0 { h } else { (br / 1000) as u32 };
                    if !seen_res.insert(key) {
                        continue;
                    }
                    let eff_h = if h > 0 { Some(h) } else { src_h };
                    let label = match (eff_h, br > 0) {
                        (Some(hh), true) => format!("{}p MP4 ({} kbps)", hh, br / 1000),
                        (Some(hh), false) => format!("{}p MP4", hh),
                        (None, true) => format!("MP4 ({} kbps)", br / 1000),
                        (None, false) => "Video MP4".to_string(),
                    };
                    assets.push(MediaAsset {
                        id: format!("fx_vid_{}_{}", idx, v_idx),
                        url: vurl,
                        filename: format!("{}_{}p.mp4", base_name, eff_h.unwrap_or(v_idx as u32 + 1)),
                        mime_type: Some("video/mp4".to_string()),
                        category: MediaCategory::Video,
                        quality_label: label,
                        width: src_w,
                        height: eff_h,
                        size_bytes: None,
                        is_audio_only: false,
                        headers: Vec::new(),
                    });
                    added_variant = true;
                }
            }
            if !added_variant {
                if let Some(u) = v.get("url").and_then(Value::as_str) {
                    assets.push(MediaAsset {
                        id: format!("fx_vid_{}", idx),
                        url: u.to_string(),
                        filename: format!("{}_{}.mp4", base_name, idx + 1),
                        mime_type: Some("video/mp4".to_string()),
                        category: MediaCategory::Video,
                        quality_label: src_h.map(|x| format!("{}p MP4", x)).unwrap_or_else(|| "Video MP4".to_string()),
                        width: src_w,
                        height: src_h,
                        size_bytes: None,
                        is_audio_only: false,
                        headers: Vec::new(),
                    });
                }
            }
        }
    }

    if let Some(photos) = tweet.pointer("/media/photos").and_then(Value::as_array) {
        for (idx, p) in photos.iter().enumerate() {
            if let Some(u) = p.get("url").and_then(Value::as_str) {
                if thumb.is_none() {
                    thumb = Some(u.to_string());
                }
                assets.push(MediaAsset {
                    id: format!("fx_photo_{}", idx),
                    url: u.to_string(),
                    filename: format!("{}_photo_{}.jpg", base_name, idx + 1),
                    mime_type: Some("image/jpeg".to_string()),
                    category: MediaCategory::Photo,
                    quality_label: format!("Photo {}", idx + 1),
                    width: p.get("width").and_then(Value::as_u64).map(|x| x as u32),
                    height: p.get("height").and_then(Value::as_u64).map(|x| x as u32),
                    size_bytes: None,
                    is_audio_only: false,
                    headers: Vec::new(),
                });
            }
        }
    }

    let needs_fallback = assets.is_empty();
    Ok(ExtractedMedia {
        platform: Platform::TwitterX,
        source_url: source_url.to_string(),
        title,
        author,
        thumbnail_url: thumb,
        items: assets,
        requires_ytdlp_fallback: needs_fallback,
    })
}

fn parse_resolution_from_url(raw_url: &str) -> Option<u32> {
    for seg in raw_url.split('/') {
        if let Some((w_str, h_str)) = seg.split_once('x') {
            if let (Ok(w), Ok(h)) = (w_str.parse::<u32>(), h_str.parse::<u32>()) {
                if w >= 144 && h >= 144 {
                    return Some(w.min(h));
                }
            }
        }
    }
    None
}
