//! macOS microphone, speaker and camera smoke test for MOSS-Live.
#[cfg(target_os = "macos")]
#[path = "mac/audio.rs"]
mod audio;
#[cfg(target_os = "macos")]
#[path = "mac/live.rs"]
mod mac;
#[cfg(target_os = "macos")]
#[path = "mac/video.rs"]
mod video;

#[cfg(target_os = "macos")]
#[tokio::main]
async fn main() -> anyhow::Result<()> {
    mac::run().await
}

#[cfg(not(target_os = "macos"))]
fn main() {
    eprintln!("This example requires macOS. Use the pcm example on other platforms.");
}
