use ai_phone::store::SqliteStore;
use canary_agent_kernel::Thread;
use canary_agent_runtime::{AgentError, LeaseFence, ThreadContextCache, ThreadStore};

#[tokio::test]
async fn revision_fences_and_cache() {
    let store = SqliteStore::open(":memory:").await.unwrap();
    let fence = LeaseFence::from_bytes([]);
    let t = store
        .compare_and_commit(Thread::new("one"), &fence)
        .await
        .unwrap();
    let cache = ThreadContextCache {
        thread_id: t.id.clone(),
        source_revision: t.revision.clone(),
        policy_version: "v1".into(),
        covered_message_count: 0,
        summary: "hello".into(),
    };
    store.save_context_cache(cache.clone()).await.unwrap();
    assert_eq!(store.load_context_cache("one").await.unwrap(), Some(cache));
    let (a, b) = tokio::join!(
        store.compare_and_commit(t.clone(), &fence),
        store.compare_and_commit(t, &fence)
    );
    let (ok, err) = if a.is_ok() { (a, b) } else { (b, a) };
    assert!(matches!(err, Err(AgentError::RevisionConflict { .. })));
    let current = ok.unwrap();
    assert_eq!(current, store.load("one").await.unwrap());
    store.delete("one").await.unwrap();
    assert!(store.load_context_cache("one").await.unwrap().is_none());
    assert!(matches!(
        store.compare_and_commit(current, &fence).await,
        Err(AgentError::RevisionConflict { .. })
    ));
}
