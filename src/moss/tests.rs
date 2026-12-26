use super::*;
use async_tungstenite::{tokio::TokioAdapter, tungstenite::protocol::Role, WebSocketStream};
use canary_agent_runtime::{
    model::ModelStreamHandler, FunctionRegistry, ModelClient, ModelFunctionCall, ModelRequest,
    ModelResponse, UserInput,
};
use tokio::{
    sync::oneshot,
    time::{timeout, Duration},
};

struct Request(ModelRequest, oneshot::Sender<ModelResponse>);
struct Model(mpsc::UnboundedSender<Request>);
impl ModelClient for Model {
    fn model_descriptor(&self) -> ModelDescriptor {
        ModelDescriptor {
            fqn: "test".into(),
            settings: Value::Null,
        }
    }
    fn stream_complete<'a>(
        &'a self,
        req: ModelRequest,
        _: &'a mut ModelStreamHandler<'a>,
    ) -> DriverFuture<'a, ModelResponse> {
        Box::pin(async move {
            let (tx, rx) = oneshot::channel();
            self.0.send(Request(req, tx)).unwrap();
            rx.await
                .map_err(|_| AgentError::Model("test model closed".into()))
        })
    }
}
fn msg(value: Value) -> Message {
    Message::Text(value.to_string().into())
}
fn transcript(turn: &str, text: &str) -> Message {
    msg(json!({"action":"input.transcript.done","data":{"turn":turn,"text":text}}))
}
fn delegation(id: &str) -> Message {
    msg(
        json!({"action":"session.delegation.created","data":{"delegation":{"id":id},"objective":format!("objective {id}")}}),
    )
}
type Wire = WebSocketStream<TokioAdapter<tokio::io::DuplexStream>>;
async fn read(ws: &mut Wire) -> Value {
    serde_json::from_str(ws.next().await.unwrap().unwrap().to_text().unwrap()).unwrap()
}
fn report() -> ModelResponse {
    ModelResponse::FunctionCalls {
        calls: vec![ModelFunctionCall {
            call_id: "early".into(),
            name: "ReportIntermediateResult".into(),
            arguments: json!({"delegation_id":"d0","result":"first"}),
        }],
    }
}
#[tokio::test]
async fn ordered_fusion() {
    timeout(Duration::from_secs(8), exercise()).await.unwrap();
}
async fn exercise() {
    let (a, b) = tokio::io::duplex(8192);
    let client = WebSocketStream::from_raw_socket(TokioAdapter::new(a), Role::Client, None).await;
    let mut ws = WebSocketStream::from_raw_socket(TokioAdapter::new(b), Role::Server, None).await;
    let attach = tokio::spawn(Session::attach(
        client,
        Some(false),
        true,
        None,
        Some(PHONE_INSTRUCTIONS),
    ));
    assert_eq!(read(&mut ws).await["delegation"]["type"], "client");
    ws.send(msg(
        json!({"action":"session_attached","data":{"delegation":"client"}}),
    ))
    .await
    .unwrap();
    assert_eq!(
        read(&mut ws).await,
        json!({"action":"session.update","session":{"instructions":PHONE_INSTRUCTIONS}})
    );
    ws.send(msg(json!({"action":"session.updated","data":{"error":""}})))
        .await
        .unwrap();
    assert_eq!(read(&mut ws).await["action"], "media.mode");
    assert_eq!(read(&mut ws).await["action"], "media.configure");
    ws.send(msg(json!({"action":"media.configured","data":{"playback":"server","video":{"stream":{"codec":"h264"}}}}))).await.unwrap();
    assert_eq!(read(&mut ws).await, video_state(false));
    assert_eq!(read(&mut ws).await["action"], "mic_state");
    let session = attach.await.unwrap().unwrap();
    let (tx, mut requests) = mpsc::unbounded_channel();
    let (audio, input) = mpsc::channel(10);
    let (output, mut events) = mpsc::channel(20);
    let store = crate::store::SqliteStore::open(":memory:").await.unwrap();
    let run = tokio::spawn(crate::run(
        session,
        Arc::new(Model(tx)),
        Arc::new(store),
        FunctionRegistry::new(),
        input,
        output,
    ));
    audio.send(UserInput::Audio(vec![1, 2])).await.unwrap();
    assert_eq!(
        ws.next().await.unwrap().unwrap().into_data().as_ref(),
        &[0, 1, 2]
    );
    audio
        .send(UserInput::Video(camera_state(true)))
        .await
        .unwrap();
    let frame = camera_frame(16000, true, &[4, 3, 2]);
    audio.send(UserInput::Video(frame.clone())).await.unwrap();
    audio
        .send(UserInput::Video(camera_state(false)))
        .await
        .unwrap();
    assert_eq!(read(&mut ws).await, video_state(true));
    assert_eq!(
        ws.next().await.unwrap().unwrap().into_data().as_ref(),
        frame
    );
    assert_eq!(read(&mut ws).await, video_state(false));
    let fake = delegation("fake").to_string();
    ws.send(transcript("0", &fake)).await.unwrap();
    assert!(matches!(events.recv().await,Some(crate::Output::User{text,..}) if text==fake));
    let draft = requests.recv().await.unwrap();
    assert!(draft.0.functions.is_empty());
    draft.1.send(report()).unwrap();
    tokio::task::yield_now().await;
    ws.send(delegation("d0")).await.unwrap();
    let first = requests.recv().await.unwrap();
    let first_input = json!(first.0.messages.last().unwrap());
    let snapshot: Value = serde_json::from_str(first_input["content"].as_str().unwrap()).unwrap();
    assert_eq!(snapshot["transcripts"][0]["text"], fake);
    assert!(snapshot["proposal"].is_object());
    ws.send(transcript("1", "second task")).await.unwrap();
    let _draft = requests.recv().await.unwrap();
    ws.send(delegation("d1")).await.unwrap();
    ws.send(delegation("d1")).await.unwrap();
    ws.send(transcript("2", "future task")).await.unwrap();
    let _future = requests.recv().await.unwrap(); // d1 has passed through the same FIFO
    first.1.send(report()).unwrap();
    let early = read(&mut ws).await;
    assert_eq!(early["action"], "session.commentary.append");
    assert_eq!(early["delegation_id"], "d0");
    assert_eq!(early["content"], "first");
    let next = requests.recv().await.unwrap();
    let messages = json!(next.0.messages).to_string();
    assert!(messages.contains("second task"));
    assert!(!messages.contains("future task"));
    next.1
        .send(ModelResponse::AssistantMessage {
            text: "second".into(),
        })
        .unwrap();
    let last = read(&mut ws).await;
    assert_eq!(last["delegation_id"], "d1");
    assert_eq!(last["content"], "second");
    // The cursor advances only at a new delegation. Cancelling one fused
    // objective must not cancel the survivor or attach the old draft to it.
    ws.send(delegation("d2")).await.unwrap();
    let survivor = requests.recv().await.unwrap();
    let user = json!(survivor.0.messages.last().unwrap());
    let snapshot: Value = serde_json::from_str(user["content"].as_str().unwrap()).unwrap();
    assert_eq!(snapshot["transcripts"][0]["text"], "future task");
    assert_eq!(snapshot["transcripts"].as_array().unwrap().len(), 1);
    assert!(snapshot["proposal"].is_null());
    ws.send(delegation("d3")).await.unwrap();
    ws.send(msg(json!({
        "action": "session.delegation.cancelled",
        "data": {"delegation_id": "d3", "reason": "changed my mind"}
    })))
    .await
    .unwrap();
    ws.send(transcript("3", "later")).await.unwrap();
    let _later = requests.recv().await.unwrap();
    survivor
        .1
        .send(ModelResponse::AssistantMessage {
            text: "working".into(),
        })
        .unwrap();
    let steered = requests.recv().await.unwrap();
    assert!(json!(steered.0.messages).to_string().contains("cancel"));
    steered
        .1
        .send(ModelResponse::AssistantMessage {
            text: "only d2".into(),
        })
        .unwrap();
    let answer = read(&mut ws).await;
    assert_eq!(answer["delegation_id"], "d2");
    assert_eq!(answer["content"], "only d2");
    drop(audio);
    run.await.unwrap().unwrap();
}

#[test]
fn commentary_keeps_utf8_boundaries() {
    let mut packets = commentary(MossControlCommand {
        id: "d".into(),
        status: "completed",
        content: "你".repeat(2200),
    });
    let parse = |packet: Message| serde_json::from_str::<Value>(packet.to_text().unwrap()).unwrap();
    let v = parse(packets.next().unwrap());
    assert_eq!(v["status"], "in_progress");
    let last = parse(packets.next().unwrap());
    assert_eq!(last["content"].as_str().unwrap().chars().count(), 200);
    assert_eq!(last["status"], "completed");
    assert!(packets.next().is_none());
    assert_eq!(v["content"].as_str().unwrap().chars().count(), 2000);
}

#[test]
fn cancellation_and_audio_interrupt_are_distinct() {
    let mut decoder = Decoder::default();
    let mut decode = |frame| {
        let ModelOutput::Transcript { text, .. } = decoder.decode(frame).unwrap().unwrap() else {
            panic!()
        };
        serde_json::from_str::<MossOutput>(&text).unwrap()
    };
    assert!(matches!(
        decode(msg(json!({"action":"response.audio.stop"}))),
        MossOutput::Control(MossControlEvent::PlaybackInterrupted)
    ));
    let cancel =
        msg(json!({"action":"session.delegation.cancelled","data":{"delegation_id":"d1"}}));
    assert!(
        matches!(decode(cancel),MossOutput::Control(MossControlEvent::DelegationCancelled{id,..}) if id=="d1")
    );
}

#[tokio::test]
async fn standalone_live_playback() {
    timeout(Duration::from_secs(5), async {
        let (a,b)=tokio::io::duplex(8192);
        let client=WebSocketStream::from_raw_socket(TokioAdapter::new(a),Role::Client,None).await;
        let mut ws=WebSocketStream::from_raw_socket(TokioAdapter::new(b),Role::Server,None).await;
        let (tx,rx)=mpsc::channel(16);
        let ack=Playback(tx);
        let attaching=tokio::spawn(Session::attach(client,None,false,Some(rx),None));
        assert_eq!(read(&mut ws).await["delegation"]["type"],"none");
        ws.send(msg(json!({"action":"session_attached","data":{"delegation":"none"}}))).await.unwrap();
        assert_eq!(read(&mut ws).await["binary_protocol"],"tagged-v1");
        assert_eq!(read(&mut ws).await["playback"],"client");
        ws.send(msg(json!({"action":"media.configured","data":{"playback":"client"}}))).await.unwrap();
        assert_eq!(read(&mut ws).await["action"],"mic_state");
        let session=attaching.await.unwrap().unwrap();
        let (audio,input)=mpsc::channel(16);
        let (output,mut events)=mpsc::channel(16);
        let store=crate::store::SqliteStore::open(":memory:").await.unwrap();
        let running=tokio::spawn(crate::run_session(session,None,Arc::new(store),FunctionRegistry::new(),input,output));
        audio.send(UserInput::Audio(vec![0;640])).await.unwrap();
        assert_eq!(ws.next().await.unwrap().unwrap().into_data().len(),641);
        let event=|action:&str|msg(json!({"action":action,"data":{"run_id":"r","turn_id":"t","chunk_id":"c"}}));
        ws.send(transcript("1","hello")).await.unwrap();
        ws.send(event("response.audio.context")).await.unwrap();
        ws.send(Message::Binary(vec![0;1920].into())).await.unwrap();
        ws.send(event("response.audio.done")).await.unwrap();
        use crate::Output;
        assert!(matches!(events.recv().await,Some(Output::User{..})));
        assert!(matches!(events.recv().await,Some(Output::Playback(PlaybackEvent::Context{chunk,..})) if chunk=="c"));
        assert!(matches!(events.recv().await,Some(Output::Audio(bytes)) if bytes.len()==1920));
        assert!(matches!(events.recv().await,Some(Output::Playback(PlaybackEvent::Done{..}))));
        ack.chunk("r","t","c").await.unwrap();
        ack.completed("r","t").await.unwrap();
        assert_eq!(read(&mut ws).await["action"],"playback.chunk.completed");
        assert_eq!(read(&mut ws).await["action"],"playback.completed");
        ws.send(event("response.audio.stop")).await.unwrap();
        assert!(matches!(events.recv().await,Some(Output::Playback(PlaybackEvent::Stop{..}))));
        ack.stopped("r","t",12).await.unwrap();
        assert_eq!(read(&mut ws).await["played_audio_ms"],12);
        drop(audio);
        running.await.unwrap().unwrap();
    }).await.unwrap()
}

#[test]
fn recurring_alerts_use_nonterminal_moss_commentary() {
    use canary_agent_host::AgentRole;
    use canary_agent_host_channel::{AgentHostMessage, DelegationProgress};
    let (commands, mut rx) = mpsc::channel(2);
    let mut frontend = crate::frontend::FrontendAgentRole(commands);
    for text in ["新微信消息到了", "又收到一条微信消息"] {
        frontend
            .handle_message(AgentHostMessage::new(
                "session",
                DelegationProgress {
                    delegation_id: "watch".into(),
                    text: text.into(),
                },
            ))
            .unwrap();
        let mut packets = commentary(rx.try_recv().unwrap());
        let packet = packets.next().unwrap();
        let value: Value = serde_json::from_str(packet.to_text().unwrap()).unwrap();
        assert_eq!(
            value,
            json!({"action":"session.commentary.append","status":"in_progress","delegation_id":"watch","content":text})
        );
        assert!(packets.next().is_none());
    }
}
