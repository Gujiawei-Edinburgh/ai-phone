//! Debug-only peers. Device capture still flows through the normal MOSS driver,
//! event observer, AgentChannel, request-response agent and playback clock.
use super::*;
use async_tungstenite::{
    tokio::TokioAdapter,
    tungstenite::{protocol::Role, Message},
    WebSocketStream,
};
use canary_agent_runtime::{
    model::ModelStreamHandler, DriverFuture, ModelDescriptor, ModelFunctionCall, ModelRequest,
    ModelResponse,
};
use futures_util::StreamExt;
use serde_json::{json, Value};

struct Offline;
impl ModelClient for Offline {
    fn model_descriptor(&self) -> ModelDescriptor {
        ModelDescriptor {
            fqn: "offline".into(),
            settings: Value::Null,
        }
    }
    fn stream_complete<'a>(
        &'a self,
        request: ModelRequest,
        _: &'a mut ModelStreamHandler<'a>,
    ) -> DriverFuture<'a, ModelResponse> {
        Box::pin(async move {
            if request.functions.is_empty() {
                return Ok(ModelResponse::AssistantMessage {
                    text: "draft".into(),
                });
            }
            // Exercise the real permission boundary and round trip over JNI and
            // Binder. The debug peer must never receive actual coordinates.
            let last = json!(request.messages.last());
            if last["role"] == "user" {
                return Ok(ModelResponse::FunctionCalls {
                    calls: vec![ModelFunctionCall {
                        call_id: format!("diagnostic-{}", request.messages.len()),
                        name: "GetCurrentLocation".into(),
                        arguments: json!({"delegation_id":"check"}),
                    }],
                });
            }
            let verified = last["role"] == "tool" && last["content"]["error"] == "offline";
            Ok(ModelResponse::AssistantMessage {
                text: if verified {
                    "verified"
                } else {
                    "unexpected result"
                }
                .into(),
            })
        })
    }
}

pub async fn connect(video: bool) -> Result<Connection> {
    let (a, b) = tokio::io::duplex(128 * 1024);
    let client = WebSocketStream::from_raw_socket(TokioAdapter::new(a), Role::Client, None).await;
    let (tx, rx) = oneshot::channel();
    tokio::spawn(async move {
        let _ = peer(b, video, tx).await;
    });
    let (session, playback) = Session::live_on(client, video).await?;
    Ok(Connection {
        session,
        playback,
        backend: Arc::new(Offline),
        checkpoint: Some(rx),
    })
}

fn event(action: &str, data: Value) -> Message {
    Message::Text(json!({"action":action,"data":data}).to_string().into())
}

async fn peer(io: tokio::io::DuplexStream, video: bool, ready: oneshot::Sender<()>) -> Result<()> {
    let mut ws = WebSocketStream::from_raw_socket(TokioAdapter::new(io), Role::Server, None).await;
    let mut ready = Some(ready);
    let (mut audio, mut keyframe, mut delegated, mut result, mut played) =
        (false, !video, false, false, false);
    while let Some(frame) = ws.next().await {
        match frame? {
            Message::Text(text) => {
                let v: Value = serde_json::from_str(&text)?;
                match v["action"].as_str().unwrap_or_default() {
                    "attach_session" => {
                        ensure!(v["delegation"]["type"] == "client", "no delegation");
                        ws.send(event("session_attached", json!({"delegation":"client"})))
                            .await?;
                    }
                    "session.update" => {
                        ensure!(
                            v["session"]["instructions"]
                                .as_str()
                                .is_some_and(|s| s.contains("委派")),
                            "missing phone instructions"
                        );
                        ws.send(event("session.updated", json!({"error":""})))
                            .await?;
                    }
                    "media.configure" => {
                        ws.send(event(
                            "media.configured",
                            json!({
                                "playback":"client", "video":{"stream":{"codec":"h264","fps":10,
                                "bitrate_kbps":700,"max_long_side":640,"keyframe_interval_ms":2000}}
                            }),
                        ))
                        .await?;
                    }
                    "session.commentary.append" => {
                        result = v["delegation_id"] == "check"
                            && v["status"] == "completed"
                            && v["content"] == "verified";
                    }
                    "playback.completed" if v["run_id"] == "sound" => {
                        // Queue a second reply and interrupt it before it can finish.
                        let context = json!({"run_id":"barge","turn_id":"two","chunk_id":"second"});
                        ws.send(event("response.audio.context", context.clone()))
                            .await?;
                        ws.send(Message::Binary(vec![0; 96_000].into())).await?;
                        ws.send(event("response.audio.stop", context)).await?;
                    }
                    "playback.stopped" => {
                        played = v["run_id"] == "barge"
                            && v["played_audio_ms"].as_u64().is_some_and(|ms| ms < 1000);
                    }
                    _ => {}
                }
            }
            Message::Binary(b) if b.len() == 641 && b[0] == 0 => audio = true,
            Message::Binary(b) if b.len() > 14 && b[0] == 5 && b[9] == 1 => {
                keyframe = b[10..].starts_with(&[0, 0, 0, 1]) || b[10..].starts_with(&[0, 0, 1]);
            }
            _ => {}
        }
        if audio && keyframe && !delegated {
            delegated = true;
            ws.send(event(
                "input.transcript.done",
                json!({"turn":"one","text":"check"}),
            ))
            .await?;
            ws.send(event(
                "session.delegation.created",
                json!({"delegation":{"id":"check"},"objective":"check"}),
            ))
            .await?;
            let context = json!({"run_id":"sound","turn_id":"one","chunk_id":"first"});
            ws.send(event("response.audio.context", context.clone()))
                .await?;
            ws.send(Message::Binary(vec![0; 9600].into())).await?;
            ws.send(event("response.audio.done", context)).await?;
        }
        if result && played {
            if let Some(tx) = ready.take() {
                let _ = tx.send(());
            }
        }
    }
    Ok(())
}
