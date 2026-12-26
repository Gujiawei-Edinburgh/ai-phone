//! JNI runs on a dedicated Android worker. Only bounded media queues cross threads.
//! No audio, video, transcripts or credentials pass over Binder.
#![cfg(any(target_os = "android", test))]

#[cfg(target_os = "android")]
mod bridge;
#[cfg(any(test, feature = "offline-test"))]
mod fixture;
mod playback;

use ai_phone::{
    moss::{camera_frame, camera_state, Playback, Session},
    phone::{Journal, Wake},
    store::SqliteStore,
    Output,
};
use anyhow::{bail, ensure, Context, Result};
use canary_agent_openai::{ChatCompletionsClient, ModelConfig};
use canary_agent_runtime::{FunctionRegistry, ModelClient, UserInput};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use tokio::{
    sync::{mpsc, oneshot},
    time::{self, Duration},
};

#[derive(Deserialize)]
struct Credentials {
    moss_key: String,
    backend_key: String,
    backend_model: String,
    backend_url: String,
    reasoning_effort: String,
}

struct Port {
    id: i64,
    input: mpsc::Sender<UserInput>,
    samples: u64,
    events: mpsc::Sender<Value>,
    replies: mpsc::Sender<(i64, Value)>,
    // Removing the port cancels even an incomplete WebSocket handshake.
    _cancel: oneshot::Sender<()>,
}

#[derive(Default)]
struct Registry(Mutex<Option<Port>>);

struct Lease<'a> {
    registry: &'a Registry,
    id: i64,
}

struct Registration<'a> {
    _lease: Lease<'a>,
    input: mpsc::Receiver<UserInput>,
    cancelled: oneshot::Receiver<()>,
    journal: Arc<Journal>,
    events: mpsc::Receiver<Value>,
    replies: mpsc::Receiver<(i64, Value)>,
}

impl Registry {
    #[cfg(test)]
    fn open(&self, id: i64) -> Result<Registration<'_>> {
        self.open_with(id, Arc::default())
    }

    fn open_with(&self, id: i64, journal: Arc<Journal>) -> Result<Registration<'_>> {
        let mut slot = self.0.lock().unwrap();
        ensure!(slot.is_none(), "session already running");
        let (tx, input) = mpsc::channel(32);
        let (cancel, cancelled) = oneshot::channel();
        let (responses, replies) = mpsc::channel(32);
        let (push, events) = mpsc::channel(64);
        *slot = Some(Port {
            id,
            input: tx,
            samples: 0,
            events: push,
            replies: responses,
            _cancel: cancel,
        });
        Ok(Registration {
            _lease: Lease { registry: self, id },
            input,
            cancelled,
            journal,
            events,
            replies,
        })
    }

    fn receive(&self, id: i64, request: i64, payload: &str) -> Result<()> {
        ensure!(payload.len() <= 65536, "oversized perception response");
        let value: Value = serde_json::from_str(payload)?;
        ensure!(value.is_object(), "invalid response");
        let slot = self.0.lock().unwrap();
        let port = slot.as_ref().filter(|p| p.id == id).context("closed")?;
        if request == 0 {
            port.events.try_send(value)?;
        } else {
            port.replies.try_send((request, value))?;
        }
        Ok(())
    }

    fn close(&self, id: i64) {
        let mut slot = self.0.lock().unwrap();
        if slot.as_ref().is_some_and(|port| port.id == id) {
            *slot = None;
        }
    }

    // Serialize the sample clock and enqueue in the same critical section.
    fn submit(&self, id: i64, kind: i32, data: Vec<u8>) -> Result<()> {
        let mut slot = self.0.lock().unwrap();
        let port = slot.as_mut().filter(|p| p.id == id).context("closed")?;
        match kind {
            0 => {
                ensure!(data.len() == 640, "expected 20ms of 16kHz mono PCM16");
                port.input.try_send(UserInput::Audio(data))?;
                port.samples += 320;
            }
            1 | 2 => {
                ensure!(!data.is_empty(), "empty video frame");
                port.input.try_send(UserInput::Video(camera_frame(
                    port.samples,
                    kind == 2,
                    &data,
                )))?;
            }
            3 | 4 if data.is_empty() => port
                .input
                .try_send(UserInput::Video(camera_state(kind == 3)))?,
            _ => bail!("invalid media kind"),
        }
        Ok(())
    }
}

impl Drop for Lease<'_> {
    fn drop(&mut self) {
        self.registry.close(self.id);
    }
}

trait Device {
    fn start(&mut self, fps: i32, kbps: i32, interval_ms: i32) -> Result<()>;
    fn ready(&mut self) -> Result<()>;
    fn perceive(&mut self, request: i64, command: &str) -> Result<()>;
    fn play(&mut self, pcm: &[u8]) -> Result<usize>;
    fn position(&mut self) -> Result<u64>;
    fn flush(&mut self) -> Result<()>;
}

struct Connection {
    session: Session,
    playback: Playback,
    backend: Arc<dyn ModelClient>,
    // For the debug fixture, readiness also requires a complete delegation.
    checkpoint: Option<oneshot::Receiver<()>>,
}

async fn connect(config: &str, video: bool, offline: bool) -> Result<Connection> {
    if offline {
        #[cfg(any(test, feature = "offline-test"))]
        return fixture::connect(video).await;
        #[cfg(not(any(test, feature = "offline-test")))]
        bail!("diagnostics are only available in debug builds");
    }
    let creds: Credentials = serde_json::from_str(config)?;
    ensure!(
        !creds.moss_key.is_empty()
            && !creds.backend_key.is_empty()
            && !creds.backend_model.is_empty()
            && creds.backend_url.starts_with("https://"),
        "invalid settings"
    );
    let backend = Arc::new(ChatCompletionsClient::new(ModelConfig {
        api_key: creds.backend_key,
        base_url: creds.backend_url,
        model: creds.backend_model,
        reasoning_effort: creds.reasoning_effort,
    }));
    let (session, playback) = Session::interactive(&creds.moss_key, video).await?;
    Ok(Connection {
        session,
        playback,
        backend,
        checkpoint: None,
    })
}

async fn drive(
    mut registration: Registration<'_>,
    config: &str,
    video: bool,
    offline: bool,
    device: &mut impl Device,
) -> Result<()> {
    let Connection {
        session,
        playback,
        backend,
        mut checkpoint,
    } = tokio::select! {
        biased;
        _ = &mut registration.cancelled => return Ok(()),
        result = time::timeout(Duration::from_secs(20), connect(config, video, offline)) => result??,
    };
    let (fps, kbps, interval) = if let Some(stream) = &session.video {
        let field = |key: &str| -> Result<i32> {
            let value = i32::try_from(stream[key].as_u64().context("missing negotiated value")?)?;
            ensure!(value > 0, "invalid video configuration");
            Ok(value)
        };
        ensure!(field("max_long_side")? >= 640, "incompatible frame size");
        (
            field("fps")?,
            field("bitrate_kbps")?,
            field("keyframe_interval_ms")?,
        )
    } else {
        (0, 0, 0)
    };
    // The frontend store is disposable. Only the backend journal spans wakes.
    let store = Arc::new(SqliteStore::open(":memory:").await?);
    let (output, mut events) = mpsc::channel(256);
    let input = registration.input;
    let (requests, mut calls) = mpsc::channel(16);
    let mut pending = HashMap::<i64, oneshot::Sender<Value>>::new();
    let mut interests = tokio::task::JoinSet::new();
    let mut sequence = 0i64;
    let mut cleanup = time::interval(Duration::from_millis(100));
    cleanup.set_missed_tick_behavior(time::MissedTickBehavior::Skip);
    let agent = ai_phone::run_with_phone(
        session,
        Some(backend),
        store,
        FunctionRegistry::new(),
        input,
        output,
        Some(Wake {
            journal: registration.journal,
            requests,
            events: registration.events,
        }),
    );
    tokio::pin!(agent);
    let mut player = playback::Player::default();
    device.start(fps, kbps, interval)?;
    if checkpoint.is_none() {
        device.ready()?;
    }
    let mut tick = time::interval(Duration::from_millis(10));
    tick.set_missed_tick_behavior(time::MissedTickBehavior::Skip);
    loop {
        tokio::select! {
            _ = &mut registration.cancelled => {
                // Dropping the last input sender lets both hosts shut down cleanly.
                let _ = time::timeout(Duration::from_secs(2), &mut agent).await;
                return Ok(());
            }
            result = &mut agent => return result,
            Some(call) = calls.recv() => {
                if call.reply.is_closed() { continue; }
                let command = json!({"method":call.method, "args":call.args}).to_string();
                if command.len() > 4096 || pending.len() >= 16 {
                    let _ = call.reply.send(json!({"error":"request_limit"}));
                    continue;
                }
                sequence += 1;
                device.perceive(sequence, &command)?;
                if let Some(end) = call.lifetime {
                    interests.spawn(async move {
                        let _ = end.await;
                        sequence
                    });
                }
                pending.insert(sequence, call.reply);
            }
            Some((id, value)) = registration.replies.recv() => {
                if let Some(reply) = pending.remove(&id) {
                    if reply.send(value).is_err() { device.perceive(id, "")?; }
                }
            }
            Some(ended) = interests.join_next() => {
                let id = ended?;
                pending.remove(&id);
                device.perceive(id, "")?;
            }
            _ = cleanup.tick(), if !pending.is_empty() => {
                let cancelled: Vec<_> = pending.iter().filter(|(_, reply)| reply.is_closed()).map(|(&id,_)| id).collect();
                for id in cancelled {
                    pending.remove(&id);
                    device.perceive(id, "")?;
                }
            }
            result = async { checkpoint.as_mut().unwrap().await }, if checkpoint.is_some() => {
                result?;
                checkpoint = None;
                device.ready()?;
            }
            output = events.recv() => match output.context("output closed")? {
                Output::Playback(event) => player.event(event, device, &playback).await?,
                Output::Audio(data) => player.enqueue(data)?,
                Output::User { .. } | Output::Assistant(_) => (),
                Output::PlaybackInterrupted => bail!("client clock required"),
            },
            _ = tick.tick(), if !player.idle() => player.tick(device, &playback).await?,
        }
    }
}

#[cfg(test)]
mod tests;
