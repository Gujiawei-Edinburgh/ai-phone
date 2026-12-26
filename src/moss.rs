//! MOSS-Live 1.1 WebSocket protocol. Each session belongs to one frontend host.
use crate::{
    frontend::{MossControlCommand, MossControlEvent, MossOutput, PHONE_INSTRUCTIONS},
    Failures, TranscriptUpdate,
};
use anyhow::{ensure, Context};
use async_tungstenite::tungstenite::{client::IntoClientRequest, Error, Message};
use canary_agent_runtime::{
    model::ModelInput, AgentError, DriverFuture, ModelCapabilities, ModelCommand, ModelDescriptor,
    ModelDriver, ModelEvent, ModelIo, ModelOutput,
};
use futures_util::{Sink, SinkExt, Stream, StreamExt};
use serde_json::{json, Value};
use std::sync::{Arc, Mutex};
use tokio::sync::mpsc;

/// Events that must stay ordered with the following downlink PCM frames.
#[derive(Debug, serde::Serialize, serde::Deserialize)]
pub enum PlaybackEvent {
    Context {
        run: String,
        turn: String,
        chunk: String,
    },
    Done {
        run: String,
        turn: String,
    },
    Stop {
        run: String,
        turn: String,
    },
}

#[derive(Clone)]
pub struct Playback(mpsc::Sender<Value>);
impl Playback {
    pub async fn chunk(&self, run: &str, turn: &str, chunk: &str) -> anyhow::Result<()> {
        self.0.send(json!({"action":"playback.chunk.completed","run_id":run,"turn_id":turn,"chunk_id":chunk})).await?;
        Ok(())
    }
    pub async fn completed(&self, run: &str, turn: &str) -> anyhow::Result<()> {
        self.0
            .send(json!({"action":"playback.completed","run_id":run,"turn_id":turn}))
            .await?;
        Ok(())
    }
    pub async fn stopped(&self, run: &str, turn: &str, played_ms: u64) -> anyhow::Result<()> {
        self.0.send(json!({"action":"playback.stopped","run_id":run,"turn_id":turn,"played_audio_ms":played_ms})).await?;
        Ok(())
    }
}

pub struct Session {
    receipts: Option<mpsc::Receiver<Value>>,
    pub(crate) delegation: bool,
    input: Box<dyn Stream<Item = Result<Message, Error>> + Unpin + Send>,
    output: Box<dyn Sink<Message, Error = Error> + Unpin + Send>,
    pub video: Option<Value>,
}

impl Session {
    pub async fn connect(key: &str, camera: bool) -> anyhow::Result<Self> {
        Self::open(key, camera.then_some(true), true, None, None).await
    }

    /// Use a real player clock. Keep the handle until the session ends.
    pub async fn live(
        key: &str,
        camera: bool,
        delegation: bool,
    ) -> anyhow::Result<(Self, Playback)> {
        let (tx, rx) = mpsc::channel(128);
        Ok((
            Self::open(key, camera.then_some(true), delegation, Some(rx), None).await?,
            Playback(tx),
        ))
    }
    /// Negotiate video up front for clients with an in-call camera button.
    pub async fn interactive(key: &str, camera: bool) -> anyhow::Result<(Self, Playback)> {
        let (tx, rx) = mpsc::channel(128);
        Ok((
            Self::open(key, Some(camera), true, Some(rx), Some(PHONE_INSTRUCTIONS)).await?,
            Playback(tx),
        ))
    }

    async fn open(
        key: &str,
        camera: Option<bool>,
        delegation: bool,
        receipts: Option<mpsc::Receiver<Value>>,
        instructions: Option<&str>,
    ) -> anyhow::Result<Self> {
        let mut request =
            "wss://api.mosi.cn/v1/realtime?model=moss-live-1.1".into_client_request()?;
        let mut auth =
            async_tungstenite::tungstenite::http::HeaderValue::from_str(&format!("Bearer {key}"))?;
        auth.set_sensitive(true);
        request.headers_mut().insert("Authorization", auth);
        #[cfg(not(target_os = "android"))]
        let (ws, _) = async_tungstenite::tokio::connect_async(request).await?;
        // Android exposes its trust manager through the JVM, not a Unix CA bundle.
        #[cfg(target_os = "android")]
        let (ws, _) = {
            use rustls_platform_verifier::ConfigVerifierExt;
            use tokio_rustls::{rustls::ClientConfig, TlsConnector};
            let tls = TlsConnector::from(Arc::new(ClientConfig::with_platform_verifier()?));
            async_tungstenite::tokio::connect_async_with_tls_connector(request, Some(tls)).await?
        };
        Self::attach(ws, camera, delegation, receipts, instructions).await
    }
    /// Run the live protocol over a caller-provided, already connected transport.
    /// Used for offline Android integration tests with an in-memory WebSocket.
    pub async fn live_on<S>(ws: S, camera: bool) -> anyhow::Result<(Self, Playback)>
    where
        S: Stream<Item = Result<Message, Error>>
            + Sink<Message, Error = Error>
            + Unpin
            + Send
            + 'static,
    {
        let (tx, rx) = mpsc::channel(128);
        Ok((
            Self::attach(ws, Some(camera), true, Some(rx), Some(PHONE_INSTRUCTIONS)).await?,
            Playback(tx),
        ))
    }
    async fn attach<S>(
        ws: S,
        camera: Option<bool>,
        delegation: bool,
        receipts: Option<mpsc::Receiver<Value>>,
        instructions: Option<&str>,
    ) -> anyhow::Result<Self>
    where
        S: Stream<Item = Result<Message, Error>>
            + Sink<Message, Error = Error>
            + Unpin
            + Send
            + 'static,
    {
        let (output, input) = StreamExt::split(ws);
        let playback = if receipts.is_some() {
            "client"
        } else {
            "server"
        };
        let mut session = Self {
            receipts,
            delegation,
            input: Box::new(input),
            output: Box::new(output),
            video: None,
        };
        let mode = if delegation { "client" } else { "none" };
        session
            .send(json!({"action":"attach_session","delegation":{"type":mode}}))
            .await?;
        let ack = session.expect("session_attached").await?;
        ensure!(ack["delegation"] == mode, "Unexpected MOSS delegation mode");
        if let Some(instructions) = instructions {
            session
                .send(json!({"action":"session.update","session":{"instructions":instructions}}))
                .await?;
            session.expect("session.updated").await?;
            crate::diagnostic(c"phone instructions accepted");
        }
        session
            .send(json!({"action":"media.mode","binary_protocol":"tagged-v1"}))
            .await?;
        let mut config = json!({"action":"media.configure","playback":playback});
        if camera.is_some() {
            config["video"] = json!({"stream":{"codecs":["h264"],"fps":10,"max_long_side":640,"bitrate_kbps":700,"keyframe_interval_ms":2000}});
        }
        session.send(config).await?;
        let media = session.expect("media.configured").await?;
        ensure!(
            media["playback"] == playback,
            "requested playback clock unavailable"
        );
        if let Some(enabled) = camera {
            let stream = &media["video"]["stream"];
            ensure!(stream["codec"] == "h264", "H.264 unavailable");
            session.video = Some(stream.clone());
            session.send(video_state(enabled)).await?;
        }
        session
            .send(json!({"action":"mic_state","enabled":true}))
            .await?;
        Ok(session)
    }
    async fn send(&mut self, v: Value) -> anyhow::Result<()> {
        self.output
            .send(Message::Text(v.to_string().into()))
            .await?;
        Ok(())
    }
    async fn expect(&mut self, expected: &str) -> anyhow::Result<Value> {
        while let Some(frame) = self.input.next().await {
            if let Message::Text(s) = frame? {
                let v: Value = serde_json::from_str(&s)?;
                check(&v)?;
                if v["action"] == expected {
                    return Ok(v["data"].clone());
                }
            }
        }
        anyhow::bail!("MOSS closed during handshake")
    }
    pub(crate) fn driver(
        self,
        rx: mpsc::Receiver<MossControlCommand>,
        errors: Failures,
    ) -> Arc<dyn ModelDriver> {
        Arc::new(MossDriver {
            camera: self.video.is_some(),
            delegation: self.delegation,
            session: Mutex::new(Some((self, rx))),
            errors,
        })
    }
}

fn check(v: &Value) -> anyhow::Result<()> {
    ensure!(
        v["action"] != "error"
            && v["action"] != "session.closed"
            && v["data"]["error"].as_str().unwrap_or("").is_empty()
            && !v["data"]["error"].is_object(),
        "MOSS {}: {}",
        v["action"],
        v["data"]
    );
    Ok(())
}

#[derive(Default)]
struct Decoder {
    client_clock: bool,
    turn: Option<String>,
}
impl Decoder {
    fn decode(&mut self, frame: Message) -> anyhow::Result<Option<ModelOutput>> {
        let s = match frame {
            Message::Binary(b) => return Ok(Some(ModelOutput::Audio(b.to_vec()))),
            Message::Text(s) => s,
            Message::Close(_) => anyhow::bail!("MOSS connection closed"),
            _ => return Ok(None),
        };
        let v: Value = serde_json::from_str(&s)?;
        check(&v)?;
        let d = &v["data"];
        let field = |k: &str| {
            d[k].as_str()
                .context("missing MOSS event field")
                .map(str::to_owned)
        };
        let action = v["action"].as_str().context("missing MOSS action")?;
        match action {
            "input.transcript.done" => crate::diagnostic(c"speech finalized"),
            "session.delegation.created" => crate::diagnostic(c"delegation received"),
            "session.delegation.cancelled" => crate::diagnostic(c"delegation cancelled"),
            "session.commentary.appended" => crate::diagnostic(c"commentary acknowledged"),
            "output.transcript.done" => crate::diagnostic(c"assistant replied"),
            _ => {}
        }
        let finalized = action != "input.transcript.updated";
        let event = match action {
            "input.transcript.updated" | "input.transcript.done" | "input.transcript.revised" => {
                let revised = action == "input.transcript.revised";
                let turn = d["turn"]
                    .as_str()
                    .map(str::to_owned)
                    .or_else(|| self.turn.clone())
                    .unwrap_or_else(|| canary_agent_kernel::new_id("utterance"));
                if !revised {
                    self.turn = (!finalized).then(|| turn.clone());
                }
                MossOutput::Transcript(TranscriptUpdate {
                    turn,
                    text: field("text")?,
                    revised,
                })
            }
            "output.transcript.done" => MossOutput::Assistant(field("text")?),
            "session.delegation.created" => {
                MossOutput::Control(MossControlEvent::DelegationCreated {
                    id: d["delegation"]["id"]
                        .as_str()
                        .context("missing delegation id")?
                        .into(),
                    objective: field("objective")?,
                    context: d["context"].clone(),
                })
            }
            "session.delegation.cancelled" => {
                MossOutput::Control(MossControlEvent::DelegationCancelled {
                    id: field("delegation_id")?,
                    reason: d["reason"].as_str().unwrap_or_default().into(),
                })
            }
            "response.audio.context" if self.client_clock => {
                MossOutput::Playback(PlaybackEvent::Context {
                    run: field("run_id")?,
                    turn: field("turn_id")?,
                    chunk: field("chunk_id")?,
                })
            }
            "response.audio.done" if self.client_clock => {
                MossOutput::Playback(PlaybackEvent::Done {
                    run: field("run_id")?,
                    turn: field("turn_id")?,
                })
            }
            "response.audio.stop" if self.client_clock => {
                MossOutput::Playback(PlaybackEvent::Stop {
                    run: field("run_id")?,
                    turn: field("turn_id")?,
                })
            }
            "response.audio.stop" => MossOutput::Control(MossControlEvent::PlaybackInterrupted),
            _ => return Ok(None),
        };
        Ok(Some(ModelOutput::Transcript {
            text: serde_json::to_string(&event)?,
            finalized,
        }))
    }
}

// These short internal packets cannot be H.264 frames. Queue them alongside
// frames so a camera-off message cannot overtake the last frame.
pub fn camera_state(enabled: bool) -> Vec<u8> {
    vec![5, u8::from(enabled)]
}

fn video_state(enabled: bool) -> Value {
    json!({"action":"video.state","source":"camera","enabled":enabled})
}

/// One complete Annex B camera frame. Time is measured in microphone samples.
pub fn camera_frame(samples: u64, keyframe: bool, annex_b: &[u8]) -> Vec<u8> {
    let mut bytes = vec![5];
    bytes.extend(samples.to_le_bytes());
    bytes.push(u8::from(keyframe));
    bytes.extend(annex_b);
    bytes
}

struct MossDriver {
    delegation: bool,
    camera: bool,
    session: Mutex<Option<(Session, mpsc::Receiver<MossControlCommand>)>>,
    errors: Failures,
}

impl ModelDriver for MossDriver {
    fn model_descriptor(&self) -> ModelDescriptor {
        ModelDescriptor {
            fqn: "moss-live-1.1".into(),
            settings: json!({"delegation": if self.delegation {"client"}else{"none"}}),
        }
    }
    fn accepts_input(&self) -> bool {
        true
    }
    fn capabilities(&self) -> ModelCapabilities {
        ModelCapabilities {
            text: false,
            audio: true,
            video: self.camera,
            autonomous: true,
        }
    }
    fn run(&self, io: ModelIo) -> DriverFuture<'_, ()> {
        Box::pin(async move {
            let (session, rx) = self
                .session
                .lock()
                .unwrap()
                .take()
                .ok_or_else(|| AgentError::Model("session already consumed".into()))?;
            pump(session, rx, io).await.map_err(|e| {
                let msg = e.to_string();
                let _ = self.errors.try_send(e);
                AgentError::Model(msg)
            })
        })
    }
}

async fn pump(
    session: Session,
    mut rx: mpsc::Receiver<MossControlCommand>,
    mut io: ModelIo,
) -> anyhow::Result<()> {
    let Session {
        mut receipts,
        mut input,
        mut output,
        ..
    } = session;
    let mut decoder = Decoder {
        client_clock: receipts.is_some(),
        ..Default::default()
    };
    let read = async {
        while let Some(frame) = input.next().await {
            if let Some(output) = decoder.decode(frame?)? {
                io.events.send(ModelEvent::Output(output)).await?;
            }
        }
        anyhow::bail!("MOSS stream ended")
    };
    let write = async {
        loop {
            let msg = tokio::select! {
                receipt = async {
                    match receipts.as_mut() {
                        Some(queue)=>queue.recv().await,
                        None=>std::future::pending().await,
                    }
                } => {
                    let Some(receipt)=receipt else{
                        receipts=None;
                        continue;
                    };
                    Message::Text(receipt.to_string().into())
                },
                Some(command) = rx.recv() => {
                    let completed = command.status == "completed";
                    for packet in commentary(command) {
                        output.send(packet).await?;
                    }
                    if completed {crate::diagnostic(c"backend result sent");} else {crate::diagnostic(c"backend status sent");}
                    continue;
                },
                cmd = io.commands.recv() => match cmd {
                    Some(command) => media(command)?,
                    None => return Ok(()),
                }
            };
            output.send(msg).await?;
        }
    };
    tokio::select! {
        r = read => r,
        r = write => r,
    }
}

// Each MOSS update can contain 2,000 Unicode characters. Only the last
// fragment may finish the delegation.
fn commentary(command: MossControlCommand) -> impl Iterator<Item = Message> {
    let mut offset = 0;
    std::iter::from_fn(move || {
        let rest = &command.content[offset..];
        if rest.is_empty() {
            return None;
        }
        let end = rest.char_indices().nth(2000).map_or(rest.len(), |(n, _)| n);
        offset += end;
        let status = if end == rest.len() {
            command.status
        } else {
            "in_progress"
        };
        let payload = json!({
            "action": "session.commentary.append",
            "delegation_id": command.id,
            "content": &rest[..end],
            "status": status
        });
        Some(Message::Text(payload.to_string().into()))
    })
}

fn media(command: ModelCommand) -> anyhow::Result<Message> {
    let packet = match command {
        ModelCommand::Input(ModelInput::Audio(bytes)) => {
            ensure!(bytes.len() % 2 == 0, "unaligned PCM");
            let mut tagged = Vec::with_capacity(bytes.len() + 1);
            tagged.push(0);
            tagged.extend(bytes);
            tagged
        }
        ModelCommand::Input(ModelInput::Video(bytes)) => {
            if let [5, enabled @ 0..=1] = bytes.as_slice() {
                return Ok(Message::Text(video_state(*enabled == 1).to_string().into()));
            }
            ensure!(
                bytes.len() > 10 && bytes[0] == 5,
                "use camera_frame() for video"
            );
            bytes
        }
        _ => anyhow::bail!("MOSS frontend requires live media"),
    };
    Ok(Message::Binary(packet.into()))
}

#[cfg(test)]
mod tests;
