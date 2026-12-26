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
    store::SqliteStore,
    Output,
};
use anyhow::{bail, ensure, Context, Result};
use canary_agent_openai::{ChatCompletionsClient, ModelConfig};
use canary_agent_runtime::{FunctionRegistry, ModelClient, UserInput};
use serde::Deserialize;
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
}

impl Registry {
    fn open(&self, id: i64) -> Result<Registration<'_>> {
        let mut slot = self.0.lock().unwrap();
        ensure!(slot.is_none(), "session already running");
        let (tx, input) = mpsc::channel(32);
        let (cancel, cancelled) = oneshot::channel();
        *slot = Some(Port {
            id,
            input: tx,
            samples: 0,
            _cancel: cancel,
        });
        Ok(Registration {
            _lease: Lease { registry: self, id },
            input,
            cancelled,
        })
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
    // Session-local thread history. Do not retain conversations on the phone.
    let store = Arc::new(SqliteStore::open(":memory:").await?);
    let (output, mut events) = mpsc::channel(256);
    let input = registration.input;
    let agent = ai_phone::run(
        session,
        backend,
        store,
        FunctionRegistry::new(),
        input,
        output,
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
