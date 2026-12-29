uniffi::setup_scaffolding!();

pub mod downloader;
pub mod engine;
pub mod extractors;
pub mod model;
pub mod store;
pub mod torrent;

#[cfg(test)]
mod tests {
    use std::sync::{Arc, Mutex};
    use std::time::Duration;

    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    use crate::downloader::parse_content_disposition_filename;
    use crate::engine::ToothpickEngine;
    use crate::model::{DownloadStatus, EngineConfig, ProgressEvent, ProgressListener};

    struct TestListener {
        events: Arc<Mutex<Vec<ProgressEvent>>>,
    }

    impl ProgressListener for TestListener {
        fn on_event(&self, event: ProgressEvent) {
            if let Ok(mut g) = self.events.lock() {
                g.push(event);
            }
        }
    }

    fn spawn_range_http_server(payload: Arc<Vec<u8>>, support_ranges: bool) -> u16 {
        let std_listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = std_listener.local_addr().unwrap().port();
        std_listener.set_nonblocking(true).unwrap();

        std::thread::spawn(move || {
            let rt = tokio::runtime::Runtime::new().unwrap();
            rt.block_on(async move {
                let listener = TcpListener::from_std(std_listener).unwrap();
                loop {
                    let Ok((mut socket, _)) = listener.accept().await else {
                        break;
                    };
                    let data = Arc::clone(&payload);
                    tokio::spawn(async move {
                        let mut buf = vec![0u8; 4096];
                        let n = socket.read(&mut buf).await.unwrap_or(0);
                        if n == 0 {
                            return;
                        }
                        let req = String::from_utf8_lossy(&buf[..n]);
                        let is_head = req.starts_with("HEAD ");
                        let range_line = req
                            .lines()
                            .find(|l| l.to_ascii_lowercase().starts_with("range:"));

                        if support_ranges {
                            if let Some(rl) = range_line {
                                let spec = rl.split(':').nth(1).unwrap_or("").trim();
                                if let Some(rest) = spec.strip_prefix("bytes=") {
                                    let parts: Vec<&str> = rest.split('-').collect();
                                    let start: usize = parts[0].parse().unwrap_or(0);
                                    let end: usize = parts
                                        .get(1)
                                        .and_then(|s| s.parse().ok())
                                        .unwrap_or(data.len() - 1)
                                        .min(data.len() - 1);
                                    let slice = &data[start..=end];
                                    let header = format!(
                                        "HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\nContent-Disposition: attachment; filename=\"sample_clip.mp4\"\r\nAccept-Ranges: bytes\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                                        start,
                                        end,
                                        data.len(),
                                        slice.len()
                                    );
                                    let _ = socket.write_all(header.as_bytes()).await;
                                    if !is_head {
                                        let _ = socket.write_all(slice).await;
                                    }
                                    return;
                                }
                            }
                        }

                        let accept_hdr = if support_ranges {
                            "Accept-Ranges: bytes\r\n"
                        } else {
                            ""
                        };
                        let header = format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nContent-Disposition: attachment; filename=\"sample_clip.mp4\"\r\n{}Content-Length: {}\r\nConnection: close\r\n\r\n",
                            accept_hdr,
                            data.len()
                        );
                        let _ = socket.write_all(header.as_bytes()).await;
                        if !is_head {
                            let _ = socket.write_all(&data).await;
                        }
                    });
                }
            });
        });

        port
    }

    #[test]
    fn content_disposition_parses_standard_and_utf8() {
        assert_eq!(
            parse_content_disposition_filename("attachment; filename=\"video.mp4\""),
            Some("video.mp4".to_string())
        );
        assert_eq!(
            parse_content_disposition_filename("attachment; filename*=UTF-8''my%20clip.mp4"),
            Some("my clip.mp4".to_string())
        );
    }

    #[test]
    fn multi_segment_download_produces_byte_exact_file() {
        // 3 MiB deterministic payload (> 1 MiB threshold triggers multi-segment)
        let payload: Vec<u8> = (0..(3 * 1024 * 1024))
            .map(|i| ((i * 31 + 7) % 251) as u8)
            .collect();
        let port = spawn_range_http_server(Arc::new(payload.clone()), true);

        let tmp = std::env::temp_dir().join(format!("toothpick_test_{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("queue.db").to_string_lossy().to_string();
        let save_dir = tmp.join("downloads").to_string_lossy().to_string();

        let engine = ToothpickEngine::new(EngineConfig {
            db_path,
            max_concurrent_downloads: 2,
            segments_per_download: 8,
        })
        .unwrap();

        let events = Arc::new(Mutex::new(Vec::new()));
        engine.set_listener(Some(Box::new(TestListener {
            events: Arc::clone(&events),
        })));

        let item = engine
            .enqueue(format!("http://127.0.0.1:{}/file", port), None, save_dir)
            .unwrap();

        for _ in 0..100 {
            if let Some(cur) = engine.get_download(item.id.clone()).unwrap() {
                if cur.status == DownloadStatus::Completed {
                    assert_eq!(cur.filename, "sample_clip.mp4");
                    let written = std::fs::read(&cur.save_path).unwrap();
                    assert_eq!(written.len(), payload.len());
                    assert_eq!(written, payload);
                    let _ = std::fs::remove_dir_all(&tmp);
                    return;
                }
                assert_ne!(cur.status, DownloadStatus::Failed, "Failed: {:?}", cur.error_message);
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        panic!("Multi-segment download timed out");
    }

    #[test]
    fn single_stream_fallback_without_ranges_succeeds() {
        let payload: Vec<u8> = (0..(256 * 1024)).map(|i| (i % 256) as u8).collect();
        let port = spawn_range_http_server(Arc::new(payload.clone()), false);

        let tmp = std::env::temp_dir().join(format!("toothpick_test_{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("queue.db").to_string_lossy().to_string();
        let save_dir = tmp.join("downloads").to_string_lossy().to_string();

        let engine = ToothpickEngine::new(EngineConfig {
            db_path,
            max_concurrent_downloads: 2,
            segments_per_download: 8,
        })
        .unwrap();

        let item = engine
            .enqueue(
                format!("http://127.0.0.1:{}/fallback", port),
                Some("custom.bin".to_string()),
                save_dir,
            )
            .unwrap();

        for _ in 0..100 {
            if let Some(cur) = engine.get_download(item.id.clone()).unwrap() {
                if cur.status == DownloadStatus::Completed {
                    assert_eq!(cur.filename, "custom.bin");
                    let written = std::fs::read(&cur.save_path).unwrap();
                    assert_eq!(written, payload);
                    let _ = std::fs::remove_dir_all(&tmp);
                    return;
                }
                assert_ne!(cur.status, DownloadStatus::Failed, "Failed: {:?}", cur.error_message);
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        panic!("Single-stream fallback download timed out");
    }

    #[test]
    fn platform_detection_covers_all_targets() {
        use crate::extractors::detect_platform;
        use crate::model::Platform;

        assert_eq!(detect_platform("https://vm.tiktok.com/ZM12345/"), Platform::TikTok);
        assert_eq!(detect_platform("https://youtu.be/dQw4w9WgXcQ"), Platform::YouTube);
        assert_eq!(detect_platform("https://www.reddit.com/r/rust/comments/abc/test/"), Platform::Reddit);
        assert_eq!(detect_platform("https://x.com/user/status/1234567890"), Platform::TwitterX);
        assert_eq!(detect_platform("https://www.instagram.com/reel/Cx12345/"), Platform::Instagram);
        assert_eq!(detect_platform("https://www.threads.net/@user/post/Abc123"), Platform::Threads);
        assert_eq!(detect_platform("https://fb.watch/xyz123/"), Platform::Facebook);
        assert_eq!(detect_platform("https://example.com/archive.zip"), Platform::Direct);
        assert_eq!(detect_platform("https://example.com/article"), Platform::GenericWeb);
        assert_eq!(
            detect_platform("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Ubuntu+ISO"),
            Platform::BitTorrent
        );
        assert_eq!(
            crate::torrent::parse_magnet_display_name(
                "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Ubuntu+ISO"
            ),
            Some("Ubuntu ISO".to_string())
        );
    }

    #[test]
    fn reddit_gallery_and_video_parsers_extract_items() {
        let gallery_json = r#"[{
            "data": {"children": [{"data": {
                "id": "g1",
                "title": "Cool Gallery",
                "author": "alice",
                "gallery_data": {"items": [{"media_id": "m1"}, {"media_id": "m2"}]},
                "media_metadata": {
                    "m1": {"s": {"u": "https://preview.redd.it/a.jpg?width=1080&amp;s=1", "x": 1080, "y": 720}},
                    "m2": {"s": {"u": "https://preview.redd.it/b.png?s=2", "x": 800, "y": 600}}
                }
            }}]}
        }]"#;
        let res = crate::extractors::reddit::parse_reddit_json("https://reddit.com/r/x/comments/g1", gallery_json).unwrap();
        assert_eq!(res.items.len(), 2);
        assert!(res.items[0].url.contains("&s=1"));
        assert_eq!(res.author.as_deref(), Some("u/alice"));
    }

    #[test]
    fn twitter_syndication_parser_sorts_video_variants_and_photos() {
        let tw_json = r#"{
            "text": "Test tweet",
            "user": {"screen_name": "dev"},
            "mediaDetails": [
                {
                    "type": "video",
                    "media_url_https": "https://pbs.twimg.com/thumb.jpg",
                    "video_info": {"variants": [
                        {"content_type": "video/mp4", "bitrate": 832000, "url": "https://video.twimg.com/low.mp4"},
                        {"content_type": "video/mp4", "bitrate": 2176000, "url": "https://video.twimg.com/hd.mp4"}
                    ]}
                },
                {
                    "type": "photo",
                    "media_url_https": "https://pbs.twimg.com/media/abc.jpg"
                }
            ]
        }"#;
        let res = crate::extractors::twitter::parse_syndication_json("https://x.com/dev/status/99", "99", tw_json).unwrap();
        assert_eq!(res.items.len(), 3);
        assert_eq!(res.items[0].url, "https://video.twimg.com/hd.mp4");
        assert!(res.items[2].url.ends_with("?name=orig"));
    }

    #[test]
    fn tiktok_and_meta_parsers_extract_media() {
        let tt_json = r#"{
            "__DEFAULT_SCOPE__": {
                "webapp.video-detail": {
                    "itemInfo": {
                        "itemStruct": {
                            "id": "777",
                            "desc": "Slideshow test",
                            "author": {"uniqueId": "creator"},
                            "imagePost": {"images": [
                                {"imageWidth": 1080, "imageHeight": 1920, "imageURL": {"urlList": ["https://cdn.tiktok.com/slide1.jpg"]}}
                            ]},
                            "music": {"title": "Beat", "playUrl": "https://cdn.tiktok.com/audio.mp3"}
                        }
                    }
                }
            }
        }"#;
        let tt = crate::extractors::tiktok::parse_rehydration_json("https://tiktok.com/@c/video/777", tt_json).unwrap();
        assert_eq!(tt.items.len(), 2);
        assert_eq!(tt.items[0].category, crate::model::MediaCategory::Photo);
        assert!(tt.items[1].is_audio_only);

        let fb_html = r#"<html><head><meta property="og:title" content="FB Clip"></head><body>{"browser_native_hd_url":"https:\/\/video.fbcdn.net\/hd.mp4?a=1\u0026b=2"}</body></html>"#;
        let fb = crate::extractors::meta::parse_meta_html(crate::model::Platform::Facebook, "https://fb.watch/1", fb_html, "https://www.facebook.com/");
        assert_eq!(fb.items.len(), 1);
        assert_eq!(fb.items[0].url, "https://video.fbcdn.net/hd.mp4?a=1&b=2");
    }

    #[test]
    fn youtube_innertube_and_tikwm_parsers_extract_formats() {
        assert_eq!(
            crate::extractors::youtube::extract_video_id("https://youtu.be/m6CFrfKw60w?si=abc"),
            Some("m6CFrfKw60w".to_string())
        );
        let yt_json = r#"{
            "playabilityStatus": {"status": "OK"},
            "videoDetails": {"title": "Rust Demo", "author": "DevChannel", "lengthSeconds": "125"},
            "streamingData": {
                "adaptiveFormats": [
                    {"mimeType": "video/mp4; codecs=\"avc1\"", "width": 1920, "height": 1080},
                    {"mimeType": "video/mp4; codecs=\"avc1\"", "width": 1280, "height": 720}
                ]
            }
        }"#;
        let yt = crate::extractors::youtube::parse_innertube_player("https://youtu.be/m6CFrfKw60w", "m6CFrfKw60w", yt_json).unwrap();
        assert_eq!(yt.items.len(), 2);
        assert_eq!(yt.items[0].height, Some(1080));
        assert!(!yt.requires_ytdlp_fallback);

        let tikwm = r#"{
            "code": 0,
            "data": {
                "id": "999",
                "title": "Dance Clip",
                "author": {"unique_id": "dancer"},
                "hdplay": "https://cdn.tikwm.com/hd.mp4",
                "play": "https://cdn.tikwm.com/sd.mp4",
                "music": "https://cdn.tikwm.com/sound.mp3",
                "music_info": {"title": "Original Sound"}
            }
        }"#;
        let tt = crate::extractors::tiktok::parse_tikwm_json("https://vt.tiktok.com/abc/", tikwm).unwrap();
        assert_eq!(tt.items.len(), 3);
        assert!(tt.items[2].is_audio_only);
    }
}
