//! One pair of Canary hosts per live conversation.
mod backend;
mod frontend;
pub mod moss;
pub mod phone;
pub mod store;
use canary_agent_host::{AgentHost, HostAction};
use canary_agent_host_channel::{
    AgentHostChannel, AgentHostEndpoint, AgentHostMessage, InProcAgentHostChannel,
};
use canary_agent_kernel::new_id;
use canary_agent_runtime::{
    Agent, AgentConfig, FunctionRegistry, LocalSessionCoordinator, ModelClient, ThreadStore,
    UserInput,
};
pub use frontend::Output;
use serde::{Deserialize, Serialize};
use std::sync::Arc;
use tokio::sync::mpsc;

// Only static markers enter logcat. Never log model or device payloads.
fn diagnostic(_marker: &'static std::ffi::CStr) {
    #[cfg(all(target_os = "android", debug_assertions))]
    {
        use std::ffi::c_char;
        #[link(name = "log")]
        unsafe extern "C" {
            fn __android_log_write(priority: i32, tag: *const c_char, text: *const c_char) -> i32;
        }
        // SAFETY: both strings are static and NUL-terminated.
        unsafe {
            __android_log_write(3, c"AIPhoneAgent".as_ptr(), _marker.as_ptr());
        }
    }
}

#[derive(Debug, Serialize, Deserialize)]
struct TranscriptUpdate {
    turn: String,
    text: String,
    revised: bool,
}

type Failures = mpsc::Sender<anyhow::Error>;
#[derive(Clone)]
struct Outbox {
    conversation: String,
    queue: mpsc::Sender<AgentHostMessage>,
    errors: Failures,
}
impl Outbox {
    fn send(&self, body: impl Into<AgentHostMessage>) {
        let msg = AgentHostMessage::new(&self.conversation, body);
        if self.queue.try_send(msg).is_err() {
            let _ = self
                .errors
                .try_send(anyhow::anyhow!("agent outbox unavailable"));
        }
    }
    fn new(
        conversation: &str,
        errors: Failures,
        endpoint: Arc<dyn AgentHostEndpoint>,
    ) -> (Self, impl std::future::Future<Output = anyhow::Result<()>>) {
        let (queue, mut rx) = mpsc::channel(256);
        (
            Self {
                conversation: conversation.into(),
                queue,
                errors,
            },
            async move {
                while let Some(message) = rx.recv().await {
                    endpoint.send(message).await?;
                }
                Ok(())
            },
        )
    }
}

pub async fn run(
    session: moss::Session,
    model: Arc<dyn ModelClient>,
    store: Arc<dyn ThreadStore>,
    tools: FunctionRegistry,
    input: mpsc::Receiver<UserInput>,
    output: mpsc::Sender<Output>,
) -> anyhow::Result<()> {
    run_session(session, Some(model), store, tools, input, output).await
}

pub async fn run_session(
    session: moss::Session,
    model: Option<Arc<dyn ModelClient>>,
    store: Arc<dyn ThreadStore>,
    tools: FunctionRegistry,
    input: mpsc::Receiver<UserInput>,
    output: mpsc::Sender<Output>,
) -> anyhow::Result<()> {
    run_with_phone(session, model, store, tools, input, output, None).await
}

pub async fn run_with_phone(
    session: moss::Session,
    model: Option<Arc<dyn ModelClient>>,
    store: Arc<dyn ThreadStore>,
    mut registry: FunctionRegistry,
    input: mpsc::Receiver<UserInput>,
    output: mpsc::Sender<Output>,
    phone: Option<phone::Wake>,
) -> anyhow::Result<()> {
    anyhow::ensure!(
        session.delegation == model.is_some(),
        "backend and MOSS delegation mode must match"
    );
    let conversation = new_id("phone");
    let channel = InProcAgentHostChannel::new(128);
    let front = channel.bind()?;
    let back = channel.bind()?;
    let (errors, mut fail) = mpsc::channel(1);
    let (out, dispatch) = Outbox::new(&conversation, errors.clone(), front.clone());
    let (results, report) = Outbox::new(&conversation, errors.clone(), back.clone());
    let (commands, rx) = mpsc::channel(64);
    let coordinator = Arc::new(LocalSessionCoordinator::default());
    let observer = frontend::Observer {
        out: model.is_some().then_some(out),
        decision: frontend::PassthroughDecisionMaker,
        output,
    };
    let agent = Agent::new_with_driver(
        AgentConfig {
            agent_id: "frontend".into(),
            ..Default::default()
        },
        store.clone(),
        session.driver(rx, errors.clone()),
        FunctionRegistry::new(),
        coordinator.clone(),
    );
    let frontend = AgentHost::new(agent, frontend::FrontendAgentRole(commands), front)
        .with_startup_action(HostAction::Run {
            thread_id: format!("front-{conversation}"),
            metadata: serde_json::Value::Null,
            configure: Box::new(move |handle| handle.register_input(input).map(drop)),
        });
    let close = frontend.shutdown_handle();
    let frontend = frontend.with_observer(move |_, event| {
        if matches!(event, canary_agent_host::HostObservation::Finished(_)) {
            close.shutdown();
        }
        if let Err(e) = observer.on_event(event) {
            let _ = errors.try_send(e);
        }
    });
    let Some(model) = model else {
        let stop = frontend.shutdown_handle();
        let host = frontend.run();
        tokio::pin!(host);
        return tokio::select! {
            result = &mut host => {
                result?;
                fail.try_recv().map_or(Ok(()),Err)
            },
            Some(error) = fail.recv() => {
                stop.shutdown();
                host.await?;
                Err(error)
            },
        };
    };
    let reports = backend::Reports::register(results, &mut registry);
    let mut events = None;
    let (thread, store): (String, Arc<dyn ThreadStore>) = if let Some(wake) = phone {
        events = Some(wake.events);
        phone::register(&mut registry, reports.clone(), wake.requests);
        wake.journal.begin_wake();
        (phone::THREAD.into(), wake.journal)
    } else {
        (format!("back-{conversation}"), store)
    };
    let role = backend::BackendAgentRole::new(thread, reports.clone(), model.clone(), events);
    let agent = Agent::new(
        AgentConfig {
            agent_id: "backend".into(),
            system_prompt: backend::PROMPT.into(),
            ..Default::default()
        },
        store,
        model,
        registry,
        coordinator,
    );
    let backend =
        AgentHost::new(agent, role, back).with_observer(move |_, event| reports.observe(event));
    let stop_front = frontend.shutdown_handle();
    let stop_back = backend.shutdown_handle();
    let front = frontend.run();
    let back = backend.run();
    tokio::pin!(front, back);
    let mut front_done = false;
    let mut back_done = false;
    let result = tokio::select! {
        biased;
        Some(error) = fail.recv() => Err(error),
        result = &mut front => {
            front_done = true;
            result.map_err(Into::into)
        },
        result = &mut back => {
            back_done = true;
            result.map_err(Into::into)
        },
        result = dispatch => result,
        result = report => result,
    };
    stop_front.shutdown();
    stop_back.shutdown();
    if !front_done {
        front.await?;
    }
    if !back_done {
        back.await?;
    }
    if let Ok(error) = fail.try_recv() {
        return Err(error);
    }
    result
}
