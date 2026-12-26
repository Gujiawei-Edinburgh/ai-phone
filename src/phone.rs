//! Backend-only phone capabilities. No agent host messages encode tool calls.
use crate::backend::Reports;
use canary_agent_kernel::{new_id, RevisionToken, Thread, TurnStatus};
use canary_agent_runtime::{
    AgentError, DriverFuture, FunctionExecution, FunctionLimits, FunctionRecoveryPolicy,
    FunctionRegistry, FunctionSpec, LeaseFence, SimpleFunction, ThreadContextCache, ThreadStore,
};
use serde_json::{json, Value};
use std::{
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::{mpsc, oneshot};

pub const THREAD: &str = "phone-backend";

/// The Android worker forwards a request to the app process. A dropped receiver
/// means the owning delegation was cancelled, completed or timed out.
pub struct Request {
    pub method: &'static str,
    pub args: Value,
    pub reply: oneshot::Sender<Value>,
    /// Dropped by the owner on explicit unregistration, cancellation, failure or disconnect.
    pub lifetime: Option<oneshot::Receiver<()>>,
}

pub struct Wake {
    pub journal: Arc<Journal>,
    pub requests: mpsc::Sender<Request>,
    pub events: mpsc::Receiver<Value>,
}

pub(crate) fn register(
    registry: &mut FunctionRegistry,
    reports: Reports,
    requests: mpsc::Sender<Request>,
) {
    let package = json!({"type":"string","description":"Android package name, e.g. com.tencent.mm for WeChat"});
    let specs = [
        ("GetCurrentLocation", "Get one location fix only for an explicitly location-dependent request. Coordinates do not identify places.", json!({}), vec![]),
        ("GetUiTree", "Read the visible structure of the specified foreground app (美团: com.sankuai.meituan) only when the user explicitly asks to inspect it. Never guess the target or rely on this for remembered facts.", json!({"expected_package":package}), vec!["expected_package"]),
        ("RegisterInterest", "Subscribe to explicitly requested notifications for this wake. Each delivery keeps the subscription active. Use notification.posted:com.tencent.mm for WeChat (includes updates), or notification.removed:<package>. Registration only starts waiting. One interest per delegation.", json!({"interest":{"type":"string","pattern":"^notification[.](posted|removed):[a-zA-Z0-9_.]+$"}}), vec!["interest"]),
        ("ReportProgress", "Speak one short alert about the current matching event while keeping the subscription active. For an ongoing WeChat watch use 你等的微信消息到了。 Omit private details by default.", json!({"text":{"type":"string","minLength":1,"maxLength":256}}), vec!["text"]),
        ("UnregisterInterest", "Use the owning delegation_id to stop monitoring before reporting its result. Only use a different delegation_id for an explicit user request to cancel that wait.", json!({"registration_id":{"type":"string","minLength":1}}), vec!["registration_id"]),
    ];
    for (name, description, mut properties, mut required) in specs {
        properties["delegation_id"] = json!({"type":"string","minLength":1});
        required.push("delegation_id");
        let reports = reports.clone();
        let requests = requests.clone();
        registry.register(SimpleFunction::new(
            FunctionSpec {
                name: name.into(),
                description: description.into(),
                parameters: json!({"type":"object","properties":properties,"required":required,"additionalProperties":false}),
            },
            json!({"type":"object"}),
            FunctionLimits { time_budget: Duration::from_secs(18), max_output_bytes: 65536 },
            FunctionRecoveryPolicy::NonIdempotent,
            move |args: Value, _| {
                let reports = reports.clone();
                let requests = requests.clone();
                async move {
                    crate::diagnostic(match name {
                        "GetCurrentLocation" => c"location requested",
                        "GetUiTree" => c"UI tree requested",
                        "RegisterInterest" => c"interest requested",
                        "ReportProgress" => c"alert requested",
                        "UnregisterInterest" => c"unregister requested",
                        _ => c"phone tool requested",
                    });
                    let output = invoke(&reports, &requests, name, args).await;
                    crate::diagnostic(match output["error"].as_str() {
                        Some("sharing_disabled") => c"sharing disabled",
                        Some("permission_denied") => c"permission denied",
                        Some("wrong_app") => c"foreground app mismatch",
                        Some("no_source") => c"assistant unavailable",
                        Some("no_data") => c"no structure returned",
                        Some("disabled") => c"capability disabled",
                        Some("timeout") => c"request timeout",
                        Some("locked") => c"device locked",
                        Some(_) => c"phone tool failed",
                        None if output["reported"] == false => c"alert rejected",
                        None if output["stopped"] == false => c"registration not found",
                        None => c"phone tool succeeded",
                    });
                    Ok(FunctionExecution::Completed { output })
                }
            },
        ));
    }
}

async fn invoke(
    reports: &Reports,
    requests: &mpsc::Sender<Request>,
    method: &'static str,
    mut args: Value,
) -> Value {
    let id = args["delegation_id"]
        .as_str()
        .unwrap_or_default()
        .to_owned();
    let cancelled = || json!({"error":"cancelled"});
    let Some(mut permit) = reports.permit(&id) else {
        return cancelled();
    };
    if method == "ReportProgress" {
        let text = args["text"].as_str().unwrap_or_default();
        return json!({"reported": reports.progress(&id, text)});
    }
    if method == "UnregisterInterest" {
        let key = args["registration_id"].as_str().unwrap_or_default();
        return json!({"stopped":reports.unregister(&id, key)});
    }
    let mut registration = None;
    let mut lifetime = None;
    if method == "RegisterInterest" {
        let key = new_id("interest");
        args["registration_id"] = json!(key);
        let (owner, ended) = oneshot::channel();
        registration = Some((key, owner));
        lifetime = Some(ended);
    }
    let (reply, result) = oneshot::channel();
    if requests
        .try_send(Request {
            method,
            args,
            reply,
            lifetime,
        })
        .is_err()
    {
        return json!({"error":"unavailable"});
    }
    let output = tokio::select! {
        biased;
        _ = permit.changed() => return cancelled(),
        value = result => value.unwrap_or_else(|_| cancelled()),
    };
    if let Some((key, owner)) = registration {
        if output["registration_id"] == key && !reports.wait_for(&id, key, owner) {
            return json!({"error":"cancelled_or_already_waiting"});
        }
    }
    output
}

/// One in-process backend thread. Canary journals admitted events in order.
#[derive(Default)]
pub struct Journal(Mutex<State>);

#[derive(Default)]
struct State {
    thread: Option<Thread>,
    cache: Option<ThreadContextCache>,
}

impl Journal {
    /// The Android runtime admits one wake at a time. Never replay unfinished
    /// model/tool operations left by a disconnected session.
    pub fn begin_wake(&self) {
        let mut state = self.0.lock().unwrap();
        if let Some(thread) = &mut state.thread {
            thread
                .turns
                .retain(|turn| turn.status == TurnStatus::Completed);
            thread.revision = revision();
        }
        state.cache = None;
    }
}

fn revision() -> RevisionToken {
    RevisionToken::from_bytes(new_id("revision").into_bytes())
}

impl ThreadStore for Journal {
    fn load<'a>(&'a self, id: &'a str) -> DriverFuture<'a, Thread> {
        Box::pin(async move {
            let state = self.0.lock().unwrap();
            if id != THREAD {
                return Err(AgentError::ThreadNotFound(id.into()));
            }
            state
                .thread
                .clone()
                .ok_or_else(|| AgentError::ThreadNotFound(id.into()))
        })
    }

    fn delete<'a>(&'a self, id: &'a str) -> DriverFuture<'a, ()> {
        Box::pin(async move {
            if id == THREAD {
                *self.0.lock().unwrap() = State::default();
            }
            Ok(())
        })
    }

    fn compare_and_commit<'a>(
        &'a self,
        mut thread: Thread,
        _: &'a LeaseFence,
    ) -> DriverFuture<'a, Thread> {
        Box::pin(async move {
            let mut state = self.0.lock().unwrap();
            let actual = state
                .thread
                .as_ref()
                .map(|t| t.revision.clone())
                .unwrap_or_default();
            if thread.id != THREAD || thread.revision != actual {
                return Err(AgentError::RevisionConflict {
                    thread_id: thread.id,
                    expected: thread.revision,
                    actual,
                });
            }
            thread.revision = revision();
            thread.touch();
            state.thread = Some(thread.clone());
            Ok(thread)
        })
    }

    fn load_context_cache<'a>(
        &'a self,
        _: &'a str,
    ) -> DriverFuture<'a, Option<ThreadContextCache>> {
        Box::pin(async move { Ok(self.0.lock().unwrap().cache.clone()) })
    }

    fn save_context_cache<'a>(
        &'a self,
        cache: ThreadContextCache,
    ) -> DriverFuture<'a, ThreadContextCache> {
        Box::pin(async move {
            self.0.lock().unwrap().cache = Some(cache.clone());
            Ok(cache)
        })
    }
}
