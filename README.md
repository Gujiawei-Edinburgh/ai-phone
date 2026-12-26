# AI Phone

The [Android prototype](android/README.md) runs both Canary hosts in a
dedicated process. A foreground service manages the session over Binder.
Start with the offline device test on an ARM64 Android 12+ phone.

The Mac example can run MOSS-Live with one API key or include the Canary
backend for delegation and speculative inference. Both platforms use the
same Rust WebSocket adapter and frontend host.

## Run locally

Keep the Canary checkout at `../github/lite-agent` relative to this repository.
The path dependencies were tested with Canary commit `8cfa407`. Use a recent
stable Rust toolchain and a working C compiler for SQLite and TLS.

```sh
cargo test --workspace --locked --all-targets
cargo clippy --workspace --locked --all-targets -- -D warnings
```

The tests use an in-memory WebSocket peer, a controlled backend model, the
real Canary hosts and SQLite. No keys or device permissions are needed.

## MacBook quick check

Run from Terminal on macOS with Xcode Command Line Tools installed. The
first build compiles OpenH264 from source. Allow Terminal access to Camera
and Microphone when prompted. If access was denied, check System Settings →
Privacy & Security and restart Terminal.

```sh
cargo run --locked --example live -- --check-encoder
cargo run --locked --example live -- --check-devices
```

The first command validates a synthetic H.264 keyframe without hardware.
The second captures five seconds locally. Speak and watch for a nonzero mic
peak and frame count. No media is saved or transmitted during either check.
Add `--audio-only` to skip the camera.

Set `MOSS_API_KEY` in your shell and run the live example.

```sh
cargo run --locked --example live
```

The example sends live microphone and camera input to MOSS, plays replies
through the default output and prints transcripts. The journal for this
mode is in memory. Press Ctrl-C to stop. For a quick test, hold up an object,
ask “我手里拿的是什么？” and interrupt the reply with “等一下”. Try
`--audio-only` if you want to test voice first.

[Audio](examples/mac/audio.rs) adapts the former Canary voice example from
the parent of commit `1ae9cab`. CPAL handles CoreAudio, Rubato resamples
device audio and Sonora processes echo using the actual speaker output.
[Playback](examples/mac/audio/playback.rs) estimates delivery from device
timestamps. [Video](examples/mac/video.rs) captures VGA YUYV through Nokhwa's
AVFoundation backend and encodes Annex B H.264 using OpenH264. These
dependencies are scoped to macOS examples and tests.

## Test backend delegation

Set `BACKEND_API_KEY` and `BACKEND_MODEL` alongside `MOSS_API_KEY`, then run
`cargo run --locked --example live -- --backend`. This enables the second
host, client delegation and speculative backend requests. Both providers
may charge for usage. Transcript updates can reach the backend before a
delegation. The local `phone.sqlite` journal may include private messages,
objectives and results in plaintext.

The backend uses Canary's streaming Chat Completions client. The defaults are
`BACKEND_BASE_URL=https://api.deepseek.com` and `BACKEND_REASONING_EFFORT=high`.
Choose a compatible model. The registry includes the reporting tool only.

## PCM pipe example

The previous pipe interface remains available with the same three keys.
Supply 16 kHz mono PCM16LE with trailing silence. It records 48 kHz mono
PCM16LE and uses server-timed playback acknowledgements.

```sh
cargo run --locked --example pcm < input.pcm > reply.pcm
```

## Integration boundaries

- [Host composition](src/lib.rs) creates one in-process channel and two
  independent agents in backend mode. Each direction has one bounded FIFO sender.
  The observer enqueues synchronously. An unavailable queue fails the session.
- [MOSS driver](src/moss.rs) negotiates client delegation and tagged media
  using the [MOSS WebSocket protocol](https://platform.moss.cn/docs/reference/moss-live/).
  Use `Session::live(key, true, delegation)` for camera and local playback. Use the negotiated
  `session.video` settings and `camera_frame` for complete H.264 Annex B frames.
  Send continuous audio and interleave video through the same input receiver.
  Drain the output continuously. Acknowledge rendered chunks and flush the affected run on `PlaybackEvent::Stop`.
- [Frontend](src/frontend.rs) receives all transcripts and control events
  through Canary's session output in wire order. The adapter wraps every text
  event in a typed envelope. A spoken string that looks like JSON is still user
  text. Only `on_event` dispatches through the passthrough decision maker.
  MOSS makes the delegation decision without another inference call.
- [Backend](src/backend.rs) replaces partial text by utterance ID, cancels
  superseded drafts and runs a single model request per speculative update.
  It never executes speculative tool calls. Each new delegation consumes the
  pending transcript prefix and any ready draft as context for a fresh model
  request. Late revisions of consumed utterances do not rewrite earlier work.
  New objectives steer the running turn. `ReportIntermediateResult` finishes
  one ID early. The final answer resolves all remaining IDs. Cancelling one
  fused ID removes it and steers the shared execution. Cancelling the last
  pending ID aborts the turn. Tools already running can have side effects.
- [SQLite](src/store.rs) persists Canary journals with revision checks and
  context caches. Leases, drafts and pending delegation membership are local
  to the process. Reopening the app starts a fresh conversation.

The example registers only the reporting tool. Supply additional backend
functions through the registry passed to `ai_phone::run`. Live API behavior,
reconnects, device media handling and real-world delegation accuracy still
need testing.
