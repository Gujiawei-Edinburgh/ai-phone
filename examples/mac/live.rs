use crate::{audio::AudioDevices, video};
use ai_phone::{
    moss::{camera_frame, Playback, Session},
    store::SqliteStore,
    Output,
};
use anyhow::{bail, ensure, Context};
use canary_agent_openai::{ChatCompletionsClient, ModelConfig};
use canary_agent_runtime::{FunctionRegistry, ModelClient, UserInput};
use std::{env, sync::Arc, time::Duration};
use tokio::{sync::mpsc, time};

const HELP: &str =
    "cargo run --example live -- [--audio-only] [--backend | --check-devices | --check-encoder]
Default: sends live microphone and camera to MOSS-Live (MOSS_API_KEY).
--audio-only      Disable the camera.
--backend         Enable Canary delegation (BACKEND_API_KEY and BACKEND_MODEL).
--check-devices   Capture locally for 5 seconds without network or storage.
--check-encoder   Encode a synthetic frame without devices or network.
Ctrl-C stops the session.";

pub async fn run() -> anyhow::Result<()> {
    let args: Vec<_> = env::args().skip(1).collect();
    let has = |flag: &str| args.iter().any(|a| a == flag);
    if has("--help") || has("-h") {
        println!("{HELP}");
        return Ok(());
    }
    for a in &args {
        ensure!(
            matches!(
                a.as_str(),
                "--check-devices" | "--check-encoder" | "--audio-only" | "--backend"
            ),
            "{HELP}"
        );
    }
    let video = !has("--audio-only");
    let local = has("--check-devices");
    if has("--check-encoder") {
        return video::check();
    }
    let key = if local {
        String::new()
    } else {
        env::var("MOSS_API_KEY").context("Set MOSS_API_KEY or use --check-devices")?
    };
    let backend: Option<Arc<dyn ModelClient>> = if has("--backend") && !local {
        Some(Arc::new(ChatCompletionsClient::new(ModelConfig {
            base_url: env::var("BACKEND_BASE_URL")
                .unwrap_or_else(|_| "https://api.deepseek.com".into()),
            api_key: env::var("BACKEND_API_KEY").context("Set BACKEND_API_KEY")?,
            model: env::var("BACKEND_MODEL").context("Set BACKEND_MODEL")?,
            reasoning_effort: env::var("BACKEND_REASONING_EFFORT")
                .unwrap_or_else(|_| "high".into()),
        })))
    } else {
        None
    };
    if video {
        video::authorize().await?;
    }
    let mut config = [10, 700, 2000];
    let connected = if local {
        None
    } else {
        eprintln!(
            "Connecting to MOSS-Live, camera={video}, backend={}",
            backend.is_some()
        );
        let (session, playback) = time::timeout(
            Duration::from_secs(20),
            Session::live(&key, video, backend.is_some()),
        )
        .await??;
        if let Some(stream) = &session.video {
            let value = |k: &str| stream[k].as_u64().context("Incomplete video negotiation");
            ensure!(
                value("max_long_side")? >= 640,
                "MOSS requested a smaller camera resolution"
            );
            config = [
                value("fps")? as u32,
                value("bitrate_kbps")? as u32,
                value("keyframe_interval_ms")? as u32,
            ];
            eprintln!("Camera settings {stream}");
        }
        Some((session, playback))
    };
    let (camera, frames) = mpsc::channel(3);
    if video {
        video::start(config, camera)?;
    }
    let devices = AudioDevices::open().context(
        "Cannot start CoreAudio. Check the Mac input/output devices and grant your terminal Microphone access in Privacy & Security"
    )?;
    if let Some((session, playback)) = connected {
        let (tx, input) = mpsc::channel(32);
        let (output, rx) = mpsc::channel(256);
        let store = SqliteStore::open(if backend.is_some() {
            "phone.sqlite"
        } else {
            ":memory:"
        })
        .await?;
        let agent = ai_phone::run_session(
            session,
            backend,
            Arc::new(store),
            FunctionRegistry::new(),
            input,
            output,
        );
        tokio::pin!(agent);
        eprintln!("Live. Press Ctrl-C to stop.");
        let session = Live {
            input: tx,
            output: rx,
            ack: playback,
        };
        tokio::select! {
            r=&mut agent=>r?,
            r=bridge(devices,frames,video,Some(session))=>{
                r?;
                time::timeout(Duration::from_secs(3),agent).await??;
            }
        }
    } else {
        eprintln!("Checking local capture for 5 seconds. Speak normally.");
        bridge(devices, frames, video, None).await?;
    }
    Ok(())
}

struct Live {
    input: mpsc::Sender<UserInput>,
    output: mpsc::Receiver<Output>,
    ack: Playback,
}

async fn bridge(
    mut devices: AudioDevices,
    mut frames: mpsc::Receiver<anyhow::Result<video::Frame>>,
    video: bool,
    mut session: Option<Live>,
) -> anyhow::Result<()> {
    let mut mic = devices.microphone.take().context("missing microphone")?;
    let mut samples = 0;
    let mut last_audio = time::Instant::now();
    let mut last_video = last_audio;
    let mut frame_count = 0;
    let mut peak = 0;
    let deadline = time::sleep(Duration::from_secs(5));
    tokio::pin!(deadline);
    let mut tick = time::interval(Duration::from_millis(10));
    let mut audio = Vec::with_capacity(640);
    loop {
        tokio::select! {
            _=tokio::signal::ctrl_c()=>return Ok(()),
            _=&mut deadline,if session.is_none()=>{
                eprintln!("Microphone: {samples} samples, peak {peak}/32768. Camera: {frame_count} frames.");
                ensure!(samples>0 && (!video||frame_count>0),"Missing capture data");
                ensure!(peak>0,"Only silence captured. Check microphone permissions.");
                return Ok(());
            },
            _=devices.errors.changed()=>bail!("Audio error: {:?}",*devices.errors.borrow()),
            packet=mic.recv()=>{
                let packet=packet.context("microphone closed")?;
                last_audio = time::Instant::now();
                samples += packet.len() as u64 / 2;
                if let Some(s)=&session{
                    audio.extend(packet);
                    while audio.len()>=640{
                        s.input.send(UserInput::Audio(audio.drain(..640).collect())).await?;
                    }
                }else{
                    for b in packet.chunks_exact(2){peak=peak.max(i16::from_le_bytes([b[0],b[1]]).unsigned_abs());}
                }
            },
            frame=frames.recv(),if video=>{
                let frame=frame.context("camera stopped")??;
                if frame_count==0{eprintln!("Camera streaming");}
                last_video = time::Instant::now();
                frame_count += 1;
                if let Some(s)=&session{
                    s.input.send(UserInput::Video(camera_frame(samples,frame.key,&frame.data))).await?;
                }
            },
            out=async{
                match session.as_mut(){
                    Some(s)=>s.output.recv().await,
                    None=>std::future::pending().await,
                }
            }=>match out{
                None=>return Ok(()),
                Some(Output::User{text,finalized:true})=>eprintln!("You   {text}"),
                Some(Output::Assistant(text))=>eprintln!("MOSS  {text}"),
                Some(Output::Playback(event))=>devices.playback.event(event)?,
                Some(Output::Audio(data))=>devices.playback.enqueue(data)?,
                _=>{}
            },
            _ = tick.tick() => {
                let limit = Duration::from_secs(10);
                ensure!(last_audio.elapsed() < limit, "No microphone samples for 10 seconds");
                ensure!(!video || last_video.elapsed() < limit, "No camera frames for 10 seconds");
            },
            _=devices.feedback_changed.notified()=>{},
        }
        if let Some(s) = &session {
            devices.playback.flush(&s.ack).await?;
        }
    }
}
