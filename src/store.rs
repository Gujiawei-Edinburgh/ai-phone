//! Single-process leases, with SQLite enforcing the revision check atomically.
use canary_agent_kernel::{RevisionToken, Thread};
use canary_agent_runtime::{AgentError, DriverFuture, LeaseFence, ThreadContextCache, ThreadStore};
use sqlx::{
    sqlite::{SqliteConnectOptions, SqlitePoolOptions},
    SqlitePool,
};
use std::path::Path;

pub struct SqliteStore(SqlitePool);

fn io(error: sqlx::Error) -> AgentError {
    std::io::Error::other(error).into()
}

impl SqliteStore {
    pub async fn open(path: impl AsRef<Path>) -> Result<Self, sqlx::Error> {
        let opts = SqliteConnectOptions::new()
            .filename(path)
            .create_if_missing(true);
        let pool = SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await?;
        sqlx::query("CREATE TABLE IF NOT EXISTS threads(id TEXT PRIMARY KEY, revision BLOB NOT NULL, journal BLOB NOT NULL, cache BLOB)").execute(&pool).await?;
        Ok(Self(pool))
    }
}

impl ThreadStore for SqliteStore {
    fn load<'a>(&'a self, id: &'a str) -> DriverFuture<'a, Thread> {
        Box::pin(async move {
            let row: Vec<u8> = sqlx::query_scalar("SELECT journal FROM threads WHERE id=?")
                .bind(id)
                .fetch_optional(&self.0)
                .await
                .map_err(io)?
                .ok_or_else(|| AgentError::ThreadNotFound(id.into()))?;
            Ok(serde_json::from_slice(&row)?)
        })
    }
    fn delete<'a>(&'a self, id: &'a str) -> DriverFuture<'a, ()> {
        Box::pin(async move {
            sqlx::query("DELETE FROM threads WHERE id=?")
                .bind(id)
                .execute(&self.0)
                .await
                .map_err(io)?;
            Ok(())
        })
    }
    fn compare_and_commit<'a>(
        &'a self,
        mut thread: Thread,
        _: &'a LeaseFence,
    ) -> DriverFuture<'a, Thread> {
        Box::pin(async move {
            let expected = thread.revision.clone();
            thread.revision =
                RevisionToken::from_bytes(canary_agent_kernel::new_id("revision").into_bytes());
            thread.touch();
            let insert = expected == RevisionToken::initial();
            let sql = if insert {
                "INSERT INTO threads(revision,journal,id) VALUES(?,?,?) ON CONFLICT(id) DO NOTHING"
            } else {
                "UPDATE threads SET revision=?,journal=? WHERE id=? AND revision=?"
            };
            let mut query = sqlx::query(sql)
                .bind(thread.revision.as_bytes())
                .bind(serde_json::to_vec(&thread)?)
                .bind(&thread.id);
            if !insert {
                query = query.bind(expected.as_bytes());
            }
            if query.execute(&self.0).await.map_err(io)?.rows_affected() == 0 {
                let actual: Option<Vec<u8>> =
                    sqlx::query_scalar("SELECT revision FROM threads WHERE id=?")
                        .bind(&thread.id)
                        .fetch_optional(&self.0)
                        .await
                        .map_err(io)?;
                return Err(AgentError::RevisionConflict {
                    thread_id: thread.id,
                    expected,
                    actual: RevisionToken::from_bytes(actual.unwrap_or_default()),
                });
            }
            Ok(thread)
        })
    }
    fn load_context_cache<'a>(
        &'a self,
        id: &'a str,
    ) -> DriverFuture<'a, Option<ThreadContextCache>> {
        Box::pin(async move {
            let raw: Option<Vec<u8>> =
                sqlx::query_scalar("SELECT cache FROM threads WHERE id=? AND cache IS NOT NULL")
                    .bind(id)
                    .fetch_optional(&self.0)
                    .await
                    .map_err(io)?;
            Ok(raw.map(|v| serde_json::from_slice(&v)).transpose()?)
        })
    }
    fn save_context_cache<'a>(
        &'a self,
        cache: ThreadContextCache,
    ) -> DriverFuture<'a, ThreadContextCache> {
        Box::pin(async move {
            sqlx::query("UPDATE threads SET cache=? WHERE id=? AND revision=?")
                .bind(serde_json::to_vec(&cache)?)
                .bind(&cache.thread_id)
                .bind(cache.source_revision.as_bytes())
                .execute(&self.0)
                .await
                .map_err(io)?;
            Ok(cache)
        })
    }
}
