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
