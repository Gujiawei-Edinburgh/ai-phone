use super::Device;
use ai_phone::moss::{Playback, PlaybackEvent};
use anyhow::{ensure, Context, Result};
use std::collections::VecDeque;

struct Chunk {
    id: String,
    pcm: Vec<u8>,
    submitted: usize,
}

struct Response {
    run: String,
    turn: String,
    chunks: VecDeque<Chunk>,
    done: bool,
    acknowledged: u64,
}

#[derive(Default)]
pub(super) struct Player {
    queue: VecDeque<Response>,
    context: Option<(String, String, String)>,
    queued_bytes: usize,
}

impl Player {
    pub fn idle(&self) -> bool {
        self.queue.is_empty()
    }

    pub async fn event(
        &mut self,
        event: PlaybackEvent,
        device: &mut impl Device,
        ack: &Playback,
    ) -> Result<()> {
        match event {
            PlaybackEvent::Context { run, turn, chunk } => {
                self.context = Some((run, turn, chunk));
            }
            PlaybackEvent::Done { run, turn } => {
                if let Some(response) = self.queue.iter_mut().find(|r| r.run == run) {
                    response.done = true;
                } else {
                    ack.completed(&run, &turn).await?;
                }
            }
            PlaybackEvent::Stop { run, turn } => {
                if self.context.as_ref().is_some_and(|c| c.0 == run) {
                    self.context = None;
                }
                let mut played_ms = 0;
                if let Some(i) = self.queue.iter().position(|r| r.run == run) {
                    let mut response = self.queue.remove(i).unwrap();
                    if i == 0 {
                        let head = device.position()?;
                        device.flush()?;
                        self.queued_bytes -= response.collect(head, ack).await?;
                        played_ms = head.saturating_sub(response.acknowledged) / 48;
                    }
                    for chunk in response.chunks {
                        self.queued_bytes -= chunk.pcm.len();
                    }
                }
                ack.stopped(&run, &turn, played_ms).await?;
            }
        }
        Ok(())
    }

    pub fn enqueue(&mut self, pcm: Vec<u8>) -> Result<()> {
        let (run, turn, id) = self.context.take().context("missing chunk context")?;
        ensure!(
            !pcm.is_empty() && pcm.len().is_multiple_of(2),
            "invalid PCM"
        );
        self.queued_bytes += pcm.len();
        ensure!(self.queued_bytes <= 48_000 * 2 * 60, "playback overrun");
        if self.queue.back().is_none_or(|r| r.run != run) {
            self.queue.push_back(Response {
                run,
                turn,
                chunks: VecDeque::new(),
                done: false,
                acknowledged: 0,
            });
        }
        let response = self.queue.back_mut().unwrap();
        response.chunks.push_back(Chunk {
            id,
            pcm,
            submitted: 0,
        });
        Ok(())
    }

    pub async fn tick(&mut self, device: &mut impl Device, ack: &Playback) -> Result<()> {
        let Some(response) = self.queue.front_mut() else {
            return Ok(());
        };
        self.queued_bytes -= response.collect(device.position()?, ack).await?;
        if response.done && response.chunks.is_empty() {
            device.flush()?;
            ack.completed(&response.run, &response.turn).await?;
            self.queue.pop_front();
            return Ok(());
        }
        // Never block the model event loop behind AudioTrack.write, especially
        // during barge-in. Offer at most 40 ms per JNI transfer.
        for chunk in &mut response.chunks {
            if chunk.submitted < chunk.pcm.len() {
                let end = (chunk.submitted + 3840).min(chunk.pcm.len());
                let n = device.play(&chunk.pcm[chunk.submitted..end])?;
                ensure!(n <= end - chunk.submitted && n % 2 == 0, "AudioTrack write");
                chunk.submitted += n;
                if chunk.submitted < chunk.pcm.len() {
                    break;
                }
            }
        }
        Ok(())
    }
}

impl Response {
    // The device head counts rendered 48 kHz frames, not bytes accepted by write().
    async fn collect(&mut self, head: u64, ack: &Playback) -> Result<usize> {
        let mut bytes = 0;
        while let Some(c) = self.chunks.front() {
            let end = self.acknowledged + c.pcm.len() as u64 / 2;
            if end > head || c.submitted < c.pcm.len() {
                break;
            }
            ack.chunk(&self.run, &self.turn, &c.id).await?;
            bytes += c.pcm.len();
            self.acknowledged = end;
            self.chunks.pop_front();
        }
        Ok(bytes)
    }
}
