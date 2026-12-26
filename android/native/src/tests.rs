use super::*;

#[test]
fn single_session_separates_old_callbacks_and_tracks_audio_time() {
    let registry = Registry::default();
    let mut old = registry.open(1).unwrap();
    assert!(registry.open(2).is_err());
    assert!(registry.submit(1, 0, vec![0; 320]).is_err());
    registry.submit(1, 0, vec![1; 640]).unwrap();
    registry.submit(1, 2, vec![9]).unwrap();
    assert!(matches!(old.input.try_recv(), Ok(UserInput::Audio(_))));
    assert!(matches!(old.input.try_recv(), Ok(UserInput::Video(bytes))
        if bytes == camera_frame(320, true, &[9])));
    registry.close(1);
    let _next = registry.open(2).unwrap();
    drop(old);
    assert!(registry.submit(1, 0, vec![0; 640]).is_err());
    registry.submit(2, 0, vec![0; 640]).unwrap();
}

#[test]
fn capture_backpressure_is_bounded_and_stop_is_independent() {
    let registry = Registry::default();
    let mut session = registry.open(1).unwrap();
    for _ in 0..32 {
        registry.submit(1, 0, vec![0; 640]).unwrap();
    }
    assert!(registry.submit(1, 0, vec![0; 640]).is_err());
    registry.close(1);
    assert!(matches!(
        session.cancelled.try_recv(),
        Err(oneshot::error::TryRecvError::Closed)
    ));
}

struct FakeDevice<'a> {
    registry: &'a Registry,
    head: u64,
    completed: bool,
}
impl Device for FakeDevice<'_> {
    fn start(&mut self, fps: i32, _: i32, _: i32) -> Result<()> {
        self.registry.submit(1, 0, vec![0; 640])?;
        if fps != 0 {
            self.registry.submit(1, 2, vec![0, 0, 0, 1, 0x65])?;
        }
        Ok(())
    }
    fn ready(&mut self) -> Result<()> {
        self.registry.close(1);
        Ok(())
    }
    fn play(&mut self, pcm: &[u8]) -> Result<usize> {
        let written = pcm.len().min(960);
        self.head += written as u64 / 2;
        Ok(written)
    }
    fn position(&mut self) -> Result<u64> {
        Ok(self.head)
    }
    fn flush(&mut self) -> Result<()> {
        if self.completed {
            assert!(self.head < 48_000, "interrupted reply finished playing");
        } else {
            assert_eq!(self.head, 4800);
        }
        self.completed = true;
        self.head = 0;
        Ok(())
    }
}

#[tokio::test]
async fn offline_audio_and_video_each_require_both_hosts_and_playback() {
    let registry = Registry::default();
    for video in [false, true] {
        let mut device = FakeDevice {
            registry: &registry,
            head: 0,
            completed: false,
        };
        let session = registry.open(1).unwrap();
        time::timeout(
            Duration::from_secs(5),
            drive(session, "", video, true, &mut device),
        )
        .await
        .unwrap()
        .unwrap();
        assert!(device.completed);
    }
}

#[tokio::test]
async fn stop_before_connect_prevents_starting_media() {
    let registry = Registry::default();
    let session = registry.open(1).unwrap();
    registry.close(1);
    let mut device = FakeDevice {
        registry: &registry,
        head: 0,
        completed: false,
    };
    drive(session, "", true, false, &mut device).await.unwrap();
    assert!(!device.completed);
}
