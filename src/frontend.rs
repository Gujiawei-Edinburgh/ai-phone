use crate::{Outbox, TranscriptUpdate};
use canary_agent_host::{AgentRole, HostAction, HostError, HostObservation};
use canary_agent_host_channel::{
    agent_host_message::Body, delegation_result::Outcome, AgentHostMessage, CancelDelegation,
    Delegation, Transcript,
};
use canary_agent_runtime::{
    ModelOutput, TurnModelEvent, TurnOutcome, TurnStateEvent, TurnStreamEvent,
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::sync::mpsc;

pub(crate) const PHONE_INSTRUCTIONS: &str = "你是 AI Phone 的语音助手。闲聊、一般知识和对实时摄像头画面的提问直接回答。
需要手机能力时，立即通过客户端后台委派任务，保留用户的原始目标、对象和条件。不要只口头答应，也不要假设自己没有权限。
例如“我现在在哪儿”委派查询当前位置；“帮我留意张三的微信”委派监听本次会话内张三的微信通知；“不用留意了”委派停止对应监听；“刚才微信收到了什么”委派查询已观察到的消息，不能假定能读取聊天记录。
手机界面和摄像头是两个不同的信息来源。没有屏幕共享功能，绝不要让用户开启屏幕共享。若“你现在能看到什么”指代不明，先问是摄像头画面还是哪个应用的界面。
用户明确要求查看指定应用的当前页面或查找按钮时，委派后台读取该应用的界面结构，带上应用名和目标。例如“美团当前页面有团购吗？”委派查找美团的团购入口。应用不明确先问清楚。
目前只能读取界面，不能代点、输入或滚动。用户要求点击时说明限制，询问是否需要帮忙找按钮，未经同意不要读取。回忆之前交代的事情时优先使用对话和后台记忆。
“帮我留意微信”表示本次会话持续监听微信新消息，每次收到后台的新消息提醒时主动简短播报，不等用户追问。等待期间可以继续聊天，不重复委派同一请求。依据后台结果回答，不编造位置、消息或执行状态。仅要求提醒时不要朗读消息正文。";

#[derive(Debug, Serialize, Deserialize)]
pub(crate) enum MossControlEvent {
    DelegationCreated {
        id: String,
        objective: String,
        context: Value,
    },
    DelegationCancelled {
        id: String,
        reason: String,
    },
    PlaybackInterrupted,
}

#[derive(Debug, Serialize, Deserialize)]
pub(crate) enum MossOutput {
    Playback(crate::moss::PlaybackEvent),
    Transcript(TranscriptUpdate),
    Control(MossControlEvent),
    Assistant(String),
}

pub(crate) struct PassthroughDecisionMaker;
impl PassthroughDecisionMaker {
    fn decide(&self, id: String, objective: String, context: Value) -> Delegation {
        Delegation {
            delegation_id: id,
            task: serde_json::json!({"objective":objective,"context":context}).to_string(),
        }
    }
}
#[derive(Debug)]
pub enum Output {
    Playback(crate::moss::PlaybackEvent),
    Audio(Vec<u8>),
    User { text: String, finalized: bool },
    Assistant(String),
    PlaybackInterrupted,
}
pub(crate) struct Observer {
    pub out: Option<Outbox>,
    pub decision: PassthroughDecisionMaker,
    pub output: mpsc::Sender<Output>,
}
impl Observer {
    pub fn on_event(&self, event: HostObservation) -> anyhow::Result<()> {
        let output = match event {
            HostObservation::Agent(TurnStreamEvent::Model(TurnModelEvent::SessionOutput(
                output,
            ))) => output,
            HostObservation::Agent(TurnStreamEvent::State(TurnStateEvent::InputRejected {
                reason,
            })) => anyhow::bail!("{reason}"),
            HostObservation::Finished(Ok(TurnOutcome::Failed { error })) => {
                anyhow::bail!("MOSS session failed: {error}")
            }
            HostObservation::Finished(Err(e)) | HostObservation::ActionFailed(e) => {
                return Err(e.into())
            }
            _ => return Ok(()),
        };
        // The adapter envelopes *every* text event. User text is only ever a field.
        let local = match output {
            ModelOutput::Audio(bytes) => Output::Audio(bytes),
            ModelOutput::Transcript { text, finalized } => {
                match serde_json::from_str::<MossOutput>(&text)? {
                    MossOutput::Transcript(update) => {
                        if let Some(out) = &self.out {
                            out.send(Transcript {
                                text: serde_json::to_string(&update)?,
                                finalized,
                            });
                        }
                        Output::User {
                            text: update.text,
                            finalized,
                        }
                    }
                    MossOutput::Playback(event) => Output::Playback(event),
                    MossOutput::Assistant(text) => Output::Assistant(text),
                    MossOutput::Control(MossControlEvent::PlaybackInterrupted) => {
                        Output::PlaybackInterrupted
                    }
                    MossOutput::Control(MossControlEvent::DelegationCreated {
                        id,
                        objective,
                        context,
                    }) => {
                        if let Some(out) = &self.out {
                            out.send(self.decision.decide(id, objective, context));
                        }
                        return Ok(());
                    }
                    MossOutput::Control(MossControlEvent::DelegationCancelled { id, reason }) => {
                        if let Some(out) = &self.out {
                            out.send(CancelDelegation {
                                delegation_id: id,
                                reason,
                            });
                        }
                        return Ok(());
                    }
                }
            }
        };
        self.output
            .try_send(local)
            .map_err(|_| anyhow::anyhow!("media output closed or full"))
    }
}

pub(crate) struct FrontendAgentRole(pub mpsc::Sender<MossControlCommand>);
#[derive(Debug)]
pub(crate) struct MossControlCommand {
    pub id: String,
    pub status: &'static str,
    pub content: String,
}
impl AgentRole for FrontendAgentRole {
    fn handle_message(
        &mut self,
        msg: AgentHostMessage,
    ) -> canary_agent_host::Result<Vec<HostAction>> {
        let (id, status, content) = match msg.body {
            Some(Body::DelegationProgress(p)) => (p.delegation_id, "in_progress", p.text),
            Some(Body::DelegationResult(r)) => match r.outcome {
                Some(Outcome::Completed(output)) => (r.delegation_id, "completed", output.text),
                Some(Outcome::Rejected(reason)) => (r.delegation_id, "failed", reason),
                Some(Outcome::Failed(e)) => (r.delegation_id, "failed", e.message),
                _ => return Ok(vec![]),
            },
            _ => return Ok(vec![]),
        };
        self.0
            .try_send(MossControlCommand {
                id,
                status,
                content,
            })
            .map_err(|_| HostError::Role("MOSS command queue unavailable".into()))?;
        Ok(vec![])
    }
}
