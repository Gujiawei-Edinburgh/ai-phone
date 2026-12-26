use super::*;
use crate::phone::{self, Journal, THREAD};
use canary_agent_host::AgentHost;
use canary_agent_host_channel::{AgentHostChannel, Delegation, InProcAgentHostChannel};
use canary_agent_runtime::{
    model::ModelStreamHandler, Agent, AgentConfig, DriverFuture, LocalSessionCoordinator,
    ModelDescriptor, ModelFunctionCall, ThreadStore,
};
use std::sync::atomic::{AtomicUsize, Ordering};

#[derive(Default)]
struct Model(AtomicUsize);
impl ModelClient for Model {
    fn model_descriptor(&self) -> ModelDescriptor {
        ModelDescriptor {
            fqn: "test".into(),
            settings: Value::Null,
        }
    }
    fn stream_complete<'a>(
        &'a self,
        request: ModelRequest,
        _: &'a mut ModelStreamHandler<'a>,
    ) -> DriverFuture<'a, ModelResponse> {
        Box::pin(async move {
            let text = match self.0.fetch_add(1, Ordering::SeqCst) {
                0 => {
                    return Ok(ModelResponse::FunctionCalls {
                        calls: vec![ModelFunctionCall {
                            name: "RegisterInterest".into(),
                            call_id: "register".into(),
                            arguments: json!({"delegation_id":"watch","interest":"notification.posted:com.tencent.mm"}),
                        }],
                    })
                }
                1 => "registered",
                2 => "other answer",
                3 => {
                    let context = json!(request.messages).to_string();
                    assert!(context.contains("unrelated-message"));
                    assert!(!context.contains("stale-event"));
                    "keep waiting"
                }
                4 | 6 => {
                    let count = self.0.load(Ordering::SeqCst);
                    return Ok(ModelResponse::FunctionCalls {
                        calls: vec![ModelFunctionCall {
                            name: "ReportProgress".into(),
                            call_id: format!("progress-{count}"),
                            arguments: json!({"delegation_id":"watch","text":"新微信消息到了"}),
                        }],
                    });
                }
                5 | 7 => {
                    assert_eq!(json!(request.messages.last())["content"]["reported"], true);
                    "still waiting"
                }
                8 => {
                    let context = json!(request.messages).to_string();
                    assert!(context.contains("incoming-message"));
                    assert!(!context.contains("stale-event"));
                    let messages = json!(request.messages);
                    let key = messages
                        .as_array()
                        .unwrap()
                        .iter()
                        .find_map(|message| message["content"]["registration_id"].as_str())
                        .unwrap();
                    return Ok(ModelResponse::FunctionCalls {
                        calls: vec![ModelFunctionCall {
                            name: "UnregisterInterest".into(),
                            call_id: "unregister".into(),
                            arguments: json!({"delegation_id":"watch","registration_id":key}),
                        }],
                    });
                }
                9 => {
                    assert_eq!(json!(request.messages.last())["content"]["stopped"], true);
                    "message arrived"
                }
                _ => panic!("unexpected inference"),
            };
            Ok(ModelResponse::AssistantMessage { text: text.into() })
        })
    }
}

#[tokio::test]
async fn interest_survives_steering_and_delivery_until_model_unregisters() {
    tokio::time::timeout(Duration::from_secs(3), async {
        let channel = InProcAgentHostChannel::new(16);
        let front = channel.bind().unwrap();
        let back = channel.bind().unwrap();
        let (queue, mut results) = mpsc::channel(16);
        let mut tools = FunctionRegistry::new();
        let reports = Reports::register(
            Outbox {
                conversation: "test".into(),
                queue,
                errors: mpsc::channel(1).0,
            },
            &mut tools,
        );
        let (requests, mut calls) = mpsc::channel(4);
        phone::register(&mut tools, reports.clone(), requests);
        let (push, events) = mpsc::channel(4);
        let model = Arc::new(Model::default());
        let role =
            BackendAgentRole::new(THREAD.into(), reports.clone(), model.clone(), Some(events));
        let journal = Arc::new(Journal::default());
        let agent = Agent::new(
            AgentConfig::default(),
            journal.clone(),
            model,
            tools,
            Arc::new(LocalSessionCoordinator::default()),
        );
        let (idle, mut waits) = mpsc::unbounded_channel();
        let alerts = reports.clone();
        let host = AgentHost::new(agent, role, back).with_observer(move |_, event| {
            let waiting = matches!(
                event,
                HostObservation::Agent(TurnStreamEvent::State(TurnStateEvent::WaitingForInput))
            );
            reports.observe(event);
            if waiting {
                idle.send(()).unwrap();
            }
        });
        let stop = host.shutdown_handle();
        let task = tokio::spawn(host.run());
        let delegate = |id: &str| {
            AgentHostMessage::new(
                "test",
                Delegation {
                    delegation_id: id.into(),
                    task: id.into(),
                },
            )
        };
        front.send(delegate("watch")).await.unwrap();
        let mut call = calls.recv().await.unwrap();
        assert_eq!(call.method, "RegisterInterest");
        let key = &call.args["registration_id"];
        call.reply
            .send(json!({"registration_id":key,"waiting":true}))
            .unwrap();
        waits.recv().await.unwrap();
        assert!(matches!(
            results.recv().await.unwrap().body,
            Some(Body::DelegationAccepted(_))
        ));
        assert!(results.try_recv().is_err());
        assert!(!alerts.progress("watch", "too early"));
        front.send(delegate("other")).await.unwrap();
        waits.recv().await.unwrap();
        assert!(matches!(
            results.recv().await.unwrap().body,
            Some(Body::DelegationAccepted(_))
        ));
        let result = |msg: AgentHostMessage| {
            let Some(Body::DelegationResult(r)) = msg.body else {
                panic!()
            };
            (r.delegation_id, r.outcome.unwrap())
        };
        assert_eq!(
            result(results.recv().await.unwrap()),
            ("other".into(), completed("other answer".into()))
        );
        assert!(results.try_recv().is_err());
        push.send(json!({"registration_ids":["stale"],"text":"stale-event"}))
            .await
            .unwrap();
        push.send(json!({"registration_ids":[key],"kind":"POSTED","text":"unrelated-message"}))
            .await
            .unwrap();
        waits.recv().await.unwrap();
        assert!(results.try_recv().is_err());
        assert!(matches!(
            call.lifetime.as_mut().unwrap().try_recv(),
            Err(oneshot::error::TryRecvError::Empty)
        ));
        for message in ["first alert", "second alert"] {
            push.send(json!({"registration_ids":[key],"kind":"POSTED","text":message}))
                .await
                .unwrap();
            waits.recv().await.unwrap();
            let Some(Body::DelegationProgress(progress)) = results.try_recv().unwrap().body else {
                panic!("expected a nonterminal alert")
            };
            assert_eq!(progress.delegation_id, "watch");
            assert_eq!(progress.text, "新微信消息到了");
            assert!(!alerts.progress("watch", "duplicate"));
            assert!(results.try_recv().is_err());
            assert!(matches!(
                call.lifetime.as_mut().unwrap().try_recv(),
                Err(oneshot::error::TryRecvError::Empty)
            ));
        }
        push.send(json!({"registration_ids":[key],"kind":"POSTED","text":"incoming-message"}))
            .await
            .unwrap();
        assert_eq!(
            result(results.recv().await.unwrap()),
            ("watch".into(), completed("message arrived".into()))
        );
        assert!(call.lifetime.take().unwrap().await.is_err());
        journal.begin_wake();
        let history = json!(journal.load(THREAD).await.unwrap()).to_string();
        assert_eq!(history.matches("unrelated-message").count(), 1);
        assert_eq!(history.matches("incoming-message").count(), 1);
        assert!(!history.contains("stale-event"));
        stop.shutdown();
        task.await.unwrap().unwrap();
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn stopping_one_interest_leaves_the_other_pending() {
    let (queue, mut results) = mpsc::channel(8);
    let reports = Reports::register(
        Outbox {
            conversation: "test".into(),
            queue,
            errors: mpsc::channel(1).0,
        },
        &mut FunctionRegistry::new(),
    );
    let mut role = BackendAgentRole::new(
        THREAD.into(),
        reports.clone(),
        Arc::new(Model::default()),
        Some(mpsc::channel(4).1),
    );
    let mut owners = Vec::new();
    for id in ["a", "b"] {
        role.handle_message(AgentHostMessage::new(
            "test",
            Delegation {
                delegation_id: id.into(),
                task: "watch".into(),
            },
        ))
        .unwrap();
        let (tx, rx) = oneshot::channel();
        assert!(reports.wait_for(id, format!("key-{id}"), tx));
        owners.push(rx);
        assert!(matches!(
            results.try_recv().unwrap().body,
            Some(Body::DelegationAccepted(_))
        ));
    }
    assert!(reports.unregister("b", "key-a"));
    assert!(!reports.unregister("b", "key-a"));
    assert!(matches!(
        owners[0].try_recv(),
        Err(oneshot::error::TryRecvError::Closed)
    ));
    assert!(matches!(
        owners[1].try_recv(),
        Err(oneshot::error::TryRecvError::Empty)
    ));
    let actions = role
        .handle_message(AgentHostMessage::new(
            "test",
            canary_agent_host_channel::CancelDelegation {
                delegation_id: "b".into(),
                reason: "stop".into(),
            },
        ))
        .unwrap();
    assert!(matches!(actions.as_slice(), [HostAction::Abort { .. }]));
    assert!(matches!(
        owners[1].try_recv(),
        Err(oneshot::error::TryRecvError::Closed)
    ));
    for id in ["a", "b"] {
        let Some(Body::DelegationResult(r)) = results.try_recv().unwrap().body else {
            panic!()
        };
        assert_eq!(r.delegation_id, id);
        assert!(matches!(r.outcome, Some(Outcome::Cancelled(_))));
    }
    assert!(results.try_recv().is_err());
}
