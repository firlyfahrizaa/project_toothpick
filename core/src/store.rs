use std::collections::HashMap;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use rusqlite::{params, Connection, OptionalExtension};

use crate::model::{
    DownloadItem, DownloadStatus, EngineError, HttpHeader, MediaCategory, SegmentSnapshot,
};

pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub struct Store {
    conn: Mutex<Connection>,
    session_headers: Mutex<HashMap<String, Vec<HttpHeader>>>,
}

const SESSION_ONLY: &str = r#"{"session_required":true}"#;

fn persistent_headers(headers: &[HttpHeader]) -> Result<Option<String>, EngineError> {
    if headers.is_empty() {
        return Ok(None);
    }
    // Unknown headers (including custom authorization schemes) stay in memory.
    if headers.iter().any(|h| {
        !matches!(
            h.name.to_ascii_lowercase().as_str(),
            "user-agent" | "accept" | "accept-language" | "origin" | "referer"
        )
    }) {
        return Ok(Some(SESSION_ONLY.to_owned()));
    }
    serde_json::to_string(headers).map(Some).map_err(db_error)
}

fn migrate_headers(conn: &mut Connection) -> Result<(), EngineError> {
    let version: i64 = conn
        .query_row("PRAGMA user_version", [], |r| r.get(0))
        .map_err(db_error)?;
    if version >= 1 {
        return Ok(());
    }
    conn.execute_batch("PRAGMA secure_delete = ON;")
        .map_err(db_error)?;
    let tx = conn.transaction().map_err(db_error)?;
    {
        let mut stmt = tx
            .prepare("SELECT id, headers_json FROM downloads WHERE headers_json IS NOT NULL")
            .map_err(db_error)?;
        let mut rows = stmt.query([]).map_err(db_error)?;
        while let Some(row) = rows.next().map_err(db_error)? {
            let id: String = row.get(0).map_err(db_error)?;
            let old: String = row.get(1).map_err(db_error)?;
            let safe = match serde_json::from_str::<Vec<HttpHeader>>(&old) {
                Ok(headers) => persistent_headers(&headers)?,
                Err(_) => Some(SESSION_ONLY.to_owned()),
            };
            if safe.as_deref() != Some(&old) {
                tx.execute(
                    "UPDATE downloads SET headers_json=?1 WHERE id=?2",
                    params![safe, id],
                )
                .map_err(db_error)?;
            }
        }
    }
    tx.execute_batch("PRAGMA user_version = 1;")
        .map_err(db_error)?;
    tx.commit().map_err(db_error)?;
    conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE);")
        .map_err(db_error)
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
        let mut conn = Connection::open(db_path).map_err(|e| EngineError::Database {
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
        for column in ["headers_json", "torrent_files_json"] {
            let exists: bool = conn
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM pragma_table_info('downloads') WHERE name = ?1)",
                    [column],
                    |row| row.get(0),
                )
                .map_err(db_error)?;
            if !exists {
                conn.execute(
                    &format!("ALTER TABLE downloads ADD COLUMN {column} TEXT"),
                    [],
                )
                .map_err(db_error)?;
            }
        }

        migrate_headers(&mut conn)?;
        let store = Self {
            conn: Mutex::new(conn),
            session_headers: Mutex::new(HashMap::new()),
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

    pub fn insert(
        &self,
        item: &DownloadItem,
        headers: &[HttpHeader],
        files: &[u32],
    ) -> Result<(), EngineError> {
        let conn = self.conn.lock().map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        let headers_json = persistent_headers(headers)?;
        let selection = if files.is_empty() {
            None
        } else {
            Some(serde_json::to_string(files).map_err(db_error)?)
        };
        conn.execute(
            "INSERT INTO downloads (
                id, url, filename, mime_type, category, save_path, status,
                downloaded_bytes, total_bytes, error_message, segments_json, headers_json,
                created_at_ms, updated_at_ms, torrent_files_json
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, NULL, ?11, ?12, ?13, ?14)",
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
                selection,
            ],
        )
        .map_err(|e| EngineError::Database {
            detail: e.to_string(),
        })?;
        if headers_json.as_deref() == Some(SESSION_ONLY) {
            self.session_headers
                .lock()
                .map_err(db_error)?
                .insert(item.id.clone(), headers.to_vec());
        }
        Ok(())
    }

    pub fn torrent_selection(&self, id: &str) -> Result<Option<Vec<usize>>, EngineError> {
        let conn = self.conn.lock().map_err(db_error)?;
        let json: Option<String> = conn
            .query_row(
                "SELECT torrent_files_json FROM downloads WHERE id = ?1",
                [id],
                |row| row.get(0),
            )
            .map_err(db_error)?;
        json.map(|s| serde_json::from_str(&s).map_err(db_error))
            .transpose()
    }

    pub fn queue_for_resume(&self, id: &str) -> Result<bool, EngineError> {
        let conn = self.conn.lock().map_err(db_error)?;
        conn.execute(
            "UPDATE downloads SET status='queued', error_message=NULL, updated_at_ms=?2
             WHERE id=?1 AND status IN ('paused', 'failed', 'cancelled')",
            params![id, now_ms()],
        )
        .map(|rows| rows == 1)
        .map_err(db_error)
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
        match json.flatten().as_deref() {
            None => Ok(Vec::new()),
            Some(SESSION_ONLY) => self
                .session_headers
                .lock()
                .map_err(db_error)?
                .get(id)
                .cloned()
                .ok_or_else(|| EngineError::InvalidState {
                    detail: "Session expired. Check the link again to refresh access.".into(),
                }),
            Some(value) => serde_json::from_str(value).map_err(db_error),
        }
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
                 error_message = ?5, segments_json = CASE WHEN ?2 IN ('cancelled','completed')
                    THEN NULL ELSE COALESCE(?6, segments_json) END, updated_at_ms = ?7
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
        if matches!(
            status,
            DownloadStatus::Completed | DownloadStatus::Cancelled
        ) {
            self.session_headers.lock().map_err(db_error)?.remove(id);
        }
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
        self.session_headers.lock().map_err(db_error)?.remove(id);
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

fn db_error(error: impl std::fmt::Display) -> EngineError {
    EngineError::Database {
        detail: error.to_string(),
    }
}
