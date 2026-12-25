use super::Converter;
use ai_phone::moss::{Playback, PlaybackEvent};
use anyhow::{ensure, Context};
use rubato::Resampler;
use std::{
    collections::VecDeque,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use tokio::sync::Notify;

struct Chunk {
    id: String,
    start: u64,
    end: u64,
    scheduled_end: Option<Instant>,
}
struct Response {
    run: String,
    turn: String,
    converter: Converter,
    input_frames: u64,
    raw_frames: u64,
    rendered: u64,
    samples: VecDeque<f32>,
    chunks: VecDeque<Chunk>,
    finished: bool,
    // Device timestamps describe actual scheduled spans, including underruns.
    spans: VecDeque<(Instant, u64, u64)>,
}

impl Response {
    fn new(run: String, turn: String, rate: u32) -> anyhow::Result<Self> {
        Ok(Self {
            run,
            turn,
            converter: Converter::new(48000, rate)?,
            input_frames: 0,
            raw_frames: 0,
            rendered: 0,
            samples: VecDeque::new(),
            chunks: VecDeque::new(),
            finished: false,
            spans: VecDeque::new(),
        })
    }
    fn end(&self, rate: u32) -> u64 {
        self.input_frames * u64::from(rate) / 48000
    }
    fn append(&mut self, rate: u32, values: impl IntoIterator<Item = f32>) -> anyhow::Result<()> {
        let output = self.converter.push(values)?;
        let delay = self.converter.resampler.output_delay() as u64;
        let start = delay
            .saturating_sub(self.raw_frames)
            .min(output.len() as u64);
        let end = (delay + self.end(rate))
            .saturating_sub(self.raw_frames)
            .min(output.len() as u64);
        self.raw_frames += output.len() as u64;
        self.samples.extend(&output[start as usize..end as usize]);
        Ok(())
    }
    fn partial_ms(&self, now: Instant, rate: u32) -> u64 {
        let Some(chunk) = self.chunks.front() else {
            return 0;
        };
        let position =
            self.spans
                .iter()
                .rev()
                .find(|(t, _, _)| *t <= now)
                .map_or(0, |(t, start, end)| {
                    (start + (now.duration_since(*t).as_secs_f64() * rate as f64) as u64).min(*end)
                });
        position.min(chunk.end).saturating_sub(chunk.start) * 1000 / u64::from(rate)
    }
}

enum Receipt {
    Chunk(String, String, String),
    Done(String, String),
    Stopped(String, String, u64),
}

#[derive(Default)]
struct State {
    rate: u32,
    context: Option<(String, String, String)>,
    queue: VecDeque<Response>,
    receipts: VecDeque<Receipt>,
}
impl State {
    fn collect(&mut self, now: Instant) {
        for response in &mut self.queue {
            while response
                .chunks
                .front()
                .and_then(|c| c.scheduled_end)
                .is_some_and(|t| t <= now)
            {
                let chunk = response.chunks.pop_front().unwrap();
                self.receipts.push_back(Receipt::Chunk(
                    response.run.clone(),
                    response.turn.clone(),
                    chunk.id,
                ));
            }
            if response.finished && response.chunks.is_empty() {
                self.receipts
                    .push_back(Receipt::Done(response.run.clone(), response.turn.clone()));
            }
        }
        self.queue.retain(|r| !r.finished || !r.chunks.is_empty());
    }
}

#[derive(Default, Clone)]
pub struct PlaybackControl {
    state: Arc<Mutex<State>>,
    pub(super) changed: Arc<Notify>,
}
impl PlaybackControl {
    pub(super) fn configure(&self, rate: u32) {
        self.state.lock().unwrap().rate = rate;
    }
    pub fn event(&self, event: PlaybackEvent) -> anyhow::Result<()> {
        let mut state = self.state.lock().unwrap();
        let rate = state.rate;
        let now = Instant::now();
        state.collect(now);
        match event {
            PlaybackEvent::Context { run, turn, chunk } => state.context = Some((run, turn, chunk)),
            PlaybackEvent::Done { run, turn } => {
                if let Some(r) = state.queue.iter_mut().find(|r| r.run == run) {
                    let padding = r.converter.resampler.input_frames_next() * 2;
                    r.append(rate, std::iter::repeat_n(0., padding))?;
                    r.finished = true;
                } else {
                    state.receipts.push_back(Receipt::Done(run, turn));
                }
            }
            PlaybackEvent::Stop { run, turn } => {
                if state.context.as_ref().is_some_and(|c| c.0 == run) {
                    state.context = None;
                }
                let ms = state
                    .queue
                    .iter()
                    .find(|r| r.run == run)
                    .map_or(0, |r| r.partial_ms(now, rate));
                state.queue.retain(|r| r.run != run);
                state.receipts.push_back(Receipt::Stopped(run, turn, ms));
            }
        }
        self.changed.notify_one();
        Ok(())
    }
    pub fn enqueue(&self, data: Vec<u8>) -> anyhow::Result<()> {
        let mut state = self.state.lock().unwrap();
        let (run, turn, id) = state
            .context
            .take()
            .context("missing MOSS chunk metadata")?;
        ensure!(data.len().is_multiple_of(2), "unaligned MOSS PCM");
        let rate = state.rate;
        if !state.queue.iter().any(|r| r.run == run) {
            state
                .queue
                .push_back(Response::new(run.clone(), turn, rate)?);
        }
        let r = state.queue.iter_mut().find(|r| r.run == run).unwrap();
        let start = r.end(rate);
        r.input_frames += (data.len() / 2) as u64;
        let end = r.end(rate);
        r.chunks.push_back(Chunk {
            id,
            start,
            end,
            scheduled_end: (end == 0).then(Instant::now),
        });
        r.append(
            rate,
            data.chunks_exact(2)
                .map(|p| i16::from_le_bytes([p[0], p[1]]) as f32 / 32768.),
        )
    }
    pub(super) fn render(&self, frames: usize, at: Instant) -> Vec<f32> {
        let mut out = vec![0.; frames];
        let Ok(mut state) = self.state.try_lock() else {
            return out;
        };
        let rate = state.rate as f64;
        let mut offset = 0;
        for r in &mut state.queue {
            let count = r.samples.len().min(frames - offset);
            if count != 0 {
                for dst in &mut out[offset..offset + count] {
                    *dst = r.samples.pop_front().unwrap().clamp(-1., 1.);
                }
                let from = r.rendered;
                r.rendered += count as u64;
                let start = at + Duration::from_secs_f64(offset as f64 / rate);
                while r.spans.len() > 1 && r.spans[1].0 <= Instant::now() {
                    r.spans.pop_front();
                }
                r.spans.push_back((start, from, r.rendered));
                for c in r.chunks.iter_mut().take_while(|c| c.end <= r.rendered) {
                    c.scheduled_end.get_or_insert_with(|| {
                        start + Duration::from_secs_f64(c.end.saturating_sub(from) as f64 / rate)
                    });
                }
                offset += count;
            }
            if offset == frames || !r.finished {
                break;
            }
        }
        if offset > 0 {
            self.changed.notify_one();
        }
        out
    }
    pub async fn flush(&self, ack: &Playback) -> anyhow::Result<()> {
        let receipts = {
            let mut state = self.state.lock().unwrap();
            state.collect(Instant::now());
            std::mem::take(&mut state.receipts)
        };
        for receipt in receipts {
            match receipt {
                Receipt::Chunk(r, t, c) => ack.chunk(&r, &t, &c).await?,
                Receipt::Done(r, t) => ack.completed(&r, &t).await?,
                Receipt::Stopped(r, t, ms) => ack.stopped(&r, &t, ms).await?,
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn queued() -> PlaybackControl {
        let control = PlaybackControl::default();
        control.configure(48_000);
        control
            .event(PlaybackEvent::Context {
                run: "r".into(),
                turn: "t".into(),
                chunk: "c".into(),
            })
            .unwrap();
        control.enqueue(vec![0; 9600]).unwrap();
        control
            .event(PlaybackEvent::Done {
                run: "r".into(),
                turn: "t".into(),
            })
            .unwrap();
        control
    }
    #[test]
    fn completion_follows_device_clock() {
        let player = queued();
        let start = Instant::now() + Duration::from_secs(1);
        player.render(4800, start);
        let mut state = player.state.lock().unwrap();
        state.collect(start + Duration::from_millis(99));
        assert!(state.receipts.is_empty());
        state.collect(start + Duration::from_millis(101));
        assert!(matches!(state.receipts.pop_front(),Some(Receipt::Chunk(_,_,c)) if c=="c"));
        assert!(matches!(
            state.receipts.pop_front(),
            Some(Receipt::Done(..))
        ));
    }
    #[test]
    fn interrupted_chunk_does_not_finish() {
        let player = queued();
        let start = Instant::now();
        player.render(960, start);
        assert_eq!(
            player.state.lock().unwrap().queue[0]
                .partial_ms(start + Duration::from_millis(13), 48000),
            13
        );
        player
            .event(PlaybackEvent::Stop {
                run: "r".into(),
                turn: "t".into(),
            })
            .unwrap();
        let mut state = player.state.lock().unwrap();
        state.collect(start + Duration::from_secs(1));
        assert!(matches!(
            state.receipts.pop_front(),
            Some(Receipt::Stopped(..))
        ));
        assert!(state.receipts.is_empty());
        assert!(state.queue.is_empty());
    }
}
