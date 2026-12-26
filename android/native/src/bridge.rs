use super::{drive, Device, Journal, Registry};
use anyhow::Result;
use jni::{
    errors::{Error, ThrowRuntimeExAndDefault},
    jni_sig, jni_str,
    objects::{JByteArray, JObject, JString},
    Env, EnvUnowned, JValue,
};
use std::sync::{Arc, Mutex};
use tokio::runtime::Builder;

static SESSIONS: Registry = Registry(std::sync::Mutex::new(None));

// Only RAM survives between wakes. A new consent scope or provider resets context.
static MEMORY: Mutex<Option<(String, Arc<Journal>)>> = Mutex::new(None);

fn memory(scope: String) -> Arc<Journal> {
    let mut slot = MEMORY.lock().unwrap();
    if let Some((old, journal)) = slot.as_ref() {
        if old == &scope {
            return journal.clone();
        }
    }
    let journal = Arc::new(Journal::default());
    *slot = Some((scope, journal.clone()));
    journal
}

// Only the worker calling run() uses this Env. Tokio's block_on polls the outer
// future on that same attached thread. No JNI local references escape the call.
struct Android<'a, 'local> {
    env: &'a mut Env<'local>,
    sink: JObject<'local>,
}

impl Device for Android<'_, '_> {
    fn start(&mut self, fps: i32, kbps: i32, interval: i32) -> Result<()> {
        self.env.call_method(
            &self.sink,
            jni_str!("startMedia"),
            jni_sig!((int, int, int) -> void),
            &[fps.into(), kbps.into(), interval.into()],
        )?;
        Ok(())
    }
    fn ready(&mut self) -> Result<()> {
        self.env.call_method(
            &self.sink,
            jni_str!("agentReady"),
            jni_sig!(() -> void),
            &[],
        )?;
        Ok(())
    }
    fn perceive(&mut self, request: i64, command: &str) -> Result<()> {
        self.env.with_local_frame(4, |env| {
            let text = env.new_string(command)?;
            env.call_method(
                &self.sink,
                jni_str!("perceive"),
                jni_sig!((long, java.lang.String) -> void),
                &[request.into(), JValue::Object(&text)],
            )?;
            Ok::<_, Error>(())
        })?;
        Ok(())
    }
    fn play(&mut self, pcm: &[u8]) -> Result<usize> {
        let written = self.env.with_local_frame(4, |env| {
            let bytes = env.byte_array_from_slice(pcm)?;
            env.call_method(
                &self.sink,
                jni_str!("play"),
                jni_sig!((byte[]) -> int),
                &[JValue::Object(&bytes)],
            )?
            .i()
        })?;
        Ok(written.try_into()?)
    }
    fn position(&mut self) -> Result<u64> {
        let head = self
            .env
            .call_method(&self.sink, jni_str!("position"), jni_sig!(() -> long), &[])?
            .j()?;
        Ok(head.try_into()?)
    }
    fn flush(&mut self) -> Result<()> {
        self.env
            .call_method(&self.sink, jni_str!("flush"), jni_sig!(() -> void), &[])?;
        Ok(())
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_aiphone_NativeSession_run<'local>(
    mut env: EnvUnowned<'local>,
    sink: JObject<'local>,
    context: JObject<'local>,
    id: i64,
    config: JString<'local>,
    scope: JString<'local>,
    video: bool,
    offline: bool,
) -> bool {
    env.with_env(|env| -> Result<bool, Error> {
        rustls_platform_verifier::android::init_with_env(env, context)?;
        let Ok(registration) = SESSIONS.open_with(id, memory(scope.to_string())) else {
            return Ok(false);
        };
        // Covers cancellation before the worker entered JNI.
        if env
            .call_method(&sink, jni_str!("isCancelled"), jni_sig!(() -> boolean), &[])?
            .z()?
        {
            return Ok(true);
        }
        let Ok(rt) = Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
        else {
            return Ok(false);
        };
        let mut device = Android { env, sink };
        let result = rt.block_on(drive(
            registration,
            &config.to_string(),
            video,
            offline,
            &mut device,
        ));
        rt.shutdown_timeout(std::time::Duration::from_secs(1));
        // Never expose request bodies, key material, or provider text in logcat.
        Ok(result.is_ok())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_dev_aiphone_NativeSession_submit<'local>(
    mut env: EnvUnowned<'local>,
    _: JObject<'local>,
    id: i64,
    kind: i32,
    data: JByteArray<'local>,
) -> bool {
    env.with_env(|env| -> Result<bool, Error> {
        Ok(SESSIONS
            .submit(id, kind, env.convert_byte_array(&data)?)
            .is_ok())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_dev_aiphone_NativeSession_stop(
    mut env: EnvUnowned<'_>,
    _: JObject<'_>,
    id: i64,
) {
    env.with_env(|_| -> Result<(), Error> {
        SESSIONS.close(id);
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_dev_aiphone_NativeSession_receive<'local>(
    mut env: EnvUnowned<'local>,
    _: JObject<'local>,
    id: i64,
    request: i64,
    payload: JString<'local>,
) -> bool {
    env.with_env(|_| -> Result<bool, Error> {
        Ok(SESSIONS.receive(id, request, &payload.to_string()).is_ok())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}
