use anyhow::{ensure, Context};
use nokhwa::{
    utils::{CameraFormat, CameraIndex, FrameFormat, RequestedFormat, RequestedFormatType},
    Camera,
};
use openh264::{
    encoder::{BitRate, Encoder, EncoderConfig, FrameRate, FrameType, IntraFramePeriod},
    formats::YUVBuffer,
    OpenH264API,
};
use std::time::{Duration, Instant};
use tokio::sync::mpsc;

pub struct Frame {
    pub key: bool,
    pub data: Vec<u8>,
}

// AVFoundation's yuvs output is packed Y0 U Y1 V. Average adjacent
// rows for 4:2:0 and ignore any alignment padding at the end of a row.
fn planar(bytes: &[u8], w: usize, h: usize) -> anyhow::Result<YUVBuffer> {
    ensure!(
        w > 0
            && h > 0
            && w.is_multiple_of(2)
            && h.is_multiple_of(2)
            && bytes.len().is_multiple_of(h),
        "Invalid camera dimensions"
    );
    let stride = bytes.len() / h;
    ensure!(stride >= 2 * w, "Short YUYV frame");
    let n = w * h;
    let mut dst = vec![0; n * 3 / 2];
    for y in (0..h).step_by(2) {
        let first = &bytes[y * stride..];
        let second = &first[stride..];
        for x in (0..w).step_by(2) {
            let i = y * w + x;
            let j = x * 2;
            dst[i] = first[j];
            dst[i + 1] = first[j + 2];
            dst[i + w] = second[j];
            dst[i + w + 1] = second[j + 2];
            let k = n + y * w / 4 + x / 2;
            dst[k] = first[j + 1].midpoint(second[j + 1]);
            dst[k + n / 4] = first[j + 3].midpoint(second[j + 3]);
        }
    }
    Ok(YUVBuffer::from_vec(dst, w, h))
}

fn encoder([fps, kbps, key_ms]: [u32; 3]) -> anyhow::Result<Encoder> {
    ensure!(
        (1..=30).contains(&fps) && (16..=4000).contains(&kbps) && (1000..=60000).contains(&key_ms),
        "Invalid negotiated video settings"
    );
    let config = EncoderConfig::new()
        .bitrate(BitRate::from_bps(kbps * 1000))
        .max_frame_rate(FrameRate::from_hz(fps as f32))
        .intra_frame_period(IntraFramePeriod::from_num_frames(fps * key_ms / 1000));
    Ok(Encoder::with_api_config(
        OpenH264API::from_source(),
        config,
    )?)
}

fn encode(enc: &mut Encoder, image: &YUVBuffer) -> anyhow::Result<Frame> {
    let out = enc.encode(image)?;
    Ok(Frame {
        key: matches!(out.frame_type(), FrameType::IDR),
        data: out.to_vec(),
    })
}

pub fn check() -> anyhow::Result<()> {
    let mut enc = encoder([10, 700, 2000])?;
    let image = planar(&[16, 128, 16, 128].repeat(640 * 480 / 2), 640, 480)?;
    let frame = encode(&mut enc, &image)?;
    let units: Vec<_> = frame
        .data
        .windows(4)
        .filter(|w| w[..3] == [0, 0, 1])
        .map(|w| w[3] & 31)
        .collect();
    ensure!(
        frame.key && [7, 8, 5].iter().all(|id| units.contains(id)),
        "Missing SPS, PPS or IDR"
    );
    eprintln!("OpenH264 keyframe OK ({} bytes)", frame.data.len());
    Ok(())
}

pub async fn authorize() -> anyhow::Result<()> {
    let (tx, mut rx) = mpsc::channel(1);
    nokhwa::nokhwa_initialize(move |allowed| {
        let _ = tx.try_send(allowed);
    });
    ensure!(
        rx.recv().await == Some(true),
        "Camera access denied. Run from Terminal and allow Camera under System Settings → Privacy & Security."
    );
    Ok(())
}

pub fn start(config: [u32; 3], tx: mpsc::Sender<anyhow::Result<Frame>>) -> anyhow::Result<()> {
    std::thread::Builder::new()
        .name("camera".into())
        .spawn(move || {
            if let Err(e) = capture(config, &tx) {
                let _ = tx.blocking_send(Err(e));
            }
        })?;
    Ok(())
}

fn capture(config: [u32; 3], tx: &mpsc::Sender<anyhow::Result<Frame>>) -> anyhow::Result<()> {
    let mut enc = encoder(config)?;
    let wanted = CameraFormat::new_from(640, 480, FrameFormat::YUYV, 30);
    let request =
        RequestedFormat::with_formats(RequestedFormatType::Closest(wanted), &[FrameFormat::YUYV]);
    let mut camera = Camera::new(CameraIndex::Index(0), request).context("Open default camera")?;
    camera.open_stream()?;
    let period = Duration::from_secs_f64(1. / config[0] as f64);
    let mut next = Instant::now();
    while !tx.is_closed() {
        let frame = camera.frame()?;
        let now = Instant::now();
        if now < next {
            continue;
        }
        next = (next + period).max(now);
        let res = frame.resolution();
        ensure!(
            res.width() <= 640 && res.height() <= 640,
            "Expected a VGA camera stream"
        );
        let image = planar(frame.buffer(), res.width() as usize, res.height() as usize)?;
        let packet = encode(&mut enc, &image)?;
        if !packet.data.is_empty() && tx.blocking_send(Ok(packet)).is_err() {
            break;
        }
    }
    camera.stop_stream()?;
    Ok(())
}

#[test]
fn annex_b() {
    check().unwrap();
}
