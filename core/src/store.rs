use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use rusqlite::{params, Connection, OptionalExtension};

use crate::model::{DownloadItem, DownloadStatus, EngineError, HttpHeader, MediaCategory, SegmentSnapshot};

pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub struct Store {
    conn: Mutex<Connection>,
}

impl Store {
    pub fn open(db_path: &str) -> Result<Self, EngineError> {
        if let Some(parent) = std::path::Path::new(db_path).parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent).map_err(|e| EngineError::Io {
                    detail: e.to_string(),
                })?;
            }
        }
        let conn = Connection::open(db_path).map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             PRAGMA synchronous = NORMAL;
             CREATE TABLE IF NOT EXISTS downloads (
                 id TEXT PRIMARY KEY,
                 url TEXT NOT NULL,
                 filename TEXT NOT NULL,
                 mime_type TEXT,
                 category TEXT NOT NULL,
                 save_path TEXT NOT NULL,
                 status TEXT NOT NULL,
                 downloaded_bytes INTEGER NOT NULL DEFAULT 0,
                 total_bytes INTEGER,
                 error_message TEXT,
                 segments_json TEXT,
                 headers_json TEXT,
                 created_at_ms INTEGER NOT NULL,
                 updated_at_ms INTEGER NOT NULL
             );",
        )
        .map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        // Safe migration for existing Phase 1 DBs
        let _ = conn.execute("ALTER TABLE downloads ADD COLUMN headers_json TEXT", []);

        let store = Self {
            conn: Mutex::new(conn),
        };
        store.recover_interrupted()?;
        Ok(store)
    }

    fn recover_interrupted(&self) -> Result<(), EngineError> {
        let conn = self.conn.lock().map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        conn.execute(
            "UPDATE downloads SET status = 'paused', updated_at_ms = ?1
             WHERE status IN ('downloading', 'probing', 'queued')",
            params![now_ms()],
        )
        .map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        Ok(())
    }

    pub fn insert(&self, item: &DownloadItem, headers: &[HttpHeader]) -> Result<(), EngineError> {
        let conn = self.conn.lock().map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        let headers_json = if headers.is_empty() {
            None
        } else {
            serde_json::to_string(headers).ok()
        };
        conn.execute(
            "INSERT INTO downloads (
                id, url, filename, mime_type, category, save_path, status,
                downloaded_bytes, total_bytes, error_message, segments_json, headers_json,
                created_at_ms, updated_at_ms
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, NULL, ?11, ?12, ?13)",
            params![
                item.id,
                item.url,
                item.filename,
                item.mime_type,
                item.category.as_str(),
                item.save_path,
                item.status.as_str(),
                item.downloaded_bytes as i64,
                item.total_bytes.map(|v| v as i64),
                item.error_message,
                headers_json,
                item.created_at_ms,
                item.updated_at_ms,
            ],
        )
        .map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        Ok(())
    }

    pub fn load_headers(&self, id: &str) -> Result<Vec<HttpHeader>, EngineError> {
        let conn = self.conn.lock().map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        let json: Option<Option<String>> = conn
            .query_row(
                "SELECT headers_json FROM downloads WHERE id = ?1",
                params![id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| EngineError::Database {
                detail: e.to_string(),
            })?;
        Ok(json
            .flatten()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default())
    }

    pub fn update_metadata(
        &self,
        id: &str,
        filename: &str,
        mime_type: Option<&str>,
        category: MediaCategory,
        save_path: &str,
        total_bytes: Option<u64>,
    ) -> Result<(), EngineError> {
        let conn = self.conn.lock().map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        conn.execute(
            "UPDATE downloads
             SET filename = ?2, mime_type = ?3, category = ?4, save_path = ?5,
                 total_bytes = ?6, updated_at_ms = ?7
             WHERE id = ?1",
            params![
                id,
                filename,
                mime_type,
                category.as_str(),
                save_path,
                total_bytes.map(|v| v as i64),
                now_ms(),
            ],
        )
        .map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        Ok(())
    }

    pub fn update_progress(
        &self,
        id: &str,
        status: DownloadStatus,
        downloaded_bytes: u64,
        total_bytes: Option<u64>,
        error_message: Option<&str>,
        segments: Option<&[SegmentSnapshot]>,
    ) -> Result<(), EngineError> {
        let conn = self.conn.lock().map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        let seg_json = segments.and_then(|s| serde_json::to_string(s).ok());
        conn.execute(
            "UPDATE downloads
             SET status = ?2, downloaded_bytes = ?3, total_bytes = COALESCE(?4, total_bytes),
                 error_message = ?5, segments_json = COALESCE(?6, segments_json), updated_at_ms = ?7
             WHERE id = ?1",
            params![
                id,
                status.as_str(),
                downloaded_bytes as i64,
                total_bytes.map(|v| v as i64),
                error_message,
                seg_json,
                now_ms(),
            ],
        )
        .map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        Ok(())
    }

    pub fn load_segments(&self, id: &str) -> Result<Option<Vec<SegmentSnapshot>>, EngineError> {
        let conn = self.conn.lock().map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        let json: Option<Option<String>> = conn
            .query_row(
                "SELECT segments_json FROM downloads WHERE id = ?1",
                params![id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| EngineError::Database {
                detail: e.to_string(),
            })?;
        Ok(json.flatten().and_then(|s| serde_json::from_str(&s).ok()))
    }

    pub fn get(&self, id: &str) -> Result<Option<DownloadItem>, EngineError> {
        let conn = self.conn.lock().map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        conn.query_row(
            "SELECT id, url, filename, mime_type, category, save_path, status,
                    downloaded_bytes, total_bytes, error_message, created_at_ms, updated_at_ms
             FROM downloads WHERE id = ?1",
            params![id],
            Self::map_row,
        )
        .optional()
        .map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })
    }

    pub fn list(&self) -> Result<Vec<DownloadItem>, EngineError> {
        let conn = self.conn.lock().map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        let mut stmt = conn
            .prepare(
                "SELECT id, url, filename, mime_type, category, save_path, status,
                        downloaded_bytes, total_bytes, error_message, created_at_ms, updated_at_ms
                 FROM downloads ORDER BY created_at_ms DESC",
            )
            .map_err(|e| EngineError::Database {
                detail: e.to_string(),
            })?;
        let rows = stmt
            .query_map([], Self::map_row)
            .map_err(|e| EngineError::Database {
                detail: e.to_string(),
            })?;
        let mut items = Vec::new();
        for row in rows {
            items.push(row.map_err(|e| EngineError::Database {
                detail: e.to_string(),
            })?);
        }
        Ok(items)
    }

    pub fn delete(&self, id: &str) -> Result<(), EngineError> {
        let conn = self.conn.lock().map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        conn.execute("DELETE FROM downloads WHERE id = ?1", params![id])
            .map_err(|e| EngineError::Database {
                detail: e.to_string(),
            })?;
        Ok(())
    }

    fn map_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<DownloadItem> {
        let cat: String = row.get(4)?;
        let status: String = row.get(6)?;
        let downloaded: i64 = row.get(7)?;
        let total: Option<i64> = row.get(8)?;
        Ok(DownloadItem {
            id: row.get(0)?,
            url: row.get(1)?,
            filename: row.get(2)?,
            mime_type: row.get(3)?,
            category: MediaCategory::from_str(&cat),
            save_path: row.get(5)?,
            status: DownloadStatus::from_str(&status),
            downloaded_bytes: downloaded.max(0) as u64,
            total_bytes: total.map(|v| v.max(0) as u64),
            speed_bps: 0,
            active_segments: 0,
            error_message: row.get(9)?,
            created_at_ms: row.get(10)?,
            updated_at_ms: row.get(11)?,
        })
    }
}
