//! JNI exports for `io.framex.app.bridge.FrameXNative`.
//!
//! Sessions are registered by an opaque handle. Every entry point other than
//! `nativeRelease` and `nativeGetStats` expects a live handle and degrades to
//! a safe default when the handle is unknown.

use crate::mixer::AudioMixer;
use crate::session::{now_ms, Session};
use jni::objects::{GlobalRef, JByteArray, JByteBuffer, JObject, JString, JValue};
use jni::sys::{jboolean, jbyteArray, jfloat, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

/// `GlobalRef` is only touched while a JNI call frame with an attached thread
/// is active, so moving it across the registry mutex is sound.
struct CallbackRef(GlobalRef);
unsafe impl Send for CallbackRef {}

type SessionHandle = Arc<Mutex<Session>>;

#[derive(Clone)]
struct SessionEntry {
    session: SessionHandle,
    mixer: Arc<Mutex<AudioMixer>>,
    recording: Arc<AtomicBool>,
}

fn sessions() -> &'static Mutex<HashMap<i64, SessionEntry>> {
    static SESSIONS: OnceLock<Mutex<HashMap<i64, SessionEntry>>> = OnceLock::new();
    SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn callbacks() -> &'static Mutex<HashMap<i64, CallbackRef>> {
    static CALLBACKS: OnceLock<Mutex<HashMap<i64, CallbackRef>>> = OnceLock::new();
    CALLBACKS.get_or_init(|| Mutex::new(HashMap::new()))
}

static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn session_entry(handle: jlong) -> Option<SessionEntry> {
    lock(sessions()).get(&handle).cloned()
}

fn session_for(handle: jlong) -> Option<SessionHandle> {
    session_entry(handle).map(|entry| entry.session)
}

fn java_string(env: &mut JNIEnv, value: &JString) -> Result<String, String> {
    env.get_string(value)
        .map(Into::into)
        .map_err(|err| format!("invalid Java string: {err}"))
}

fn callback_for(handle: jlong) -> Option<GlobalRef> {
    lock(callbacks()).get(&handle).map(|entry| entry.0.clone())
}

fn clear_pending_exception(env: &mut JNIEnv) {
    if let Ok(true) = env.exception_check() {
        let _ = env.exception_clear();
    }
}

fn notify_replay_saved(env: &mut JNIEnv, handle: jlong, path: &str) {
    let Some(callback) = callback_for(handle) else {
        return;
    };
    let Ok(path_string) = env.new_string(path) else {
        return;
    };
    let path_object: JObject = path_string.into();
    let _ = env.call_method(
        callback.as_obj(),
        "onReplaySaved",
        "(Ljava/lang/String;)V",
        &[JValue::Object(&path_object)],
    );
    clear_pending_exception(env);
}

fn notify_error(env: &mut JNIEnv, handle: jlong, code: i32, message: &str) {
    let Some(callback) = callback_for(handle) else {
        return;
    };
    let Ok(message_string) = env.new_string(message) else {
        return;
    };
    let message_object: JObject = message_string.into();
    let _ = env.call_method(
        callback.as_obj(),
        "onError",
        "(ILjava/lang/String;)V",
        &[JValue::Int(code), JValue::Object(&message_object)],
    );
    clear_pending_exception(env);
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeInit<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config_json: JString<'local>,
) -> jlong {
    let result = (|| -> Result<i64, String> {
        let config = java_string(&mut env, &config_json)?;
        let session = Session::new(&config)?;
        let entry = SessionEntry {
            mixer: session.mixer_handle(),
            recording: session.recording_flag(),
            session: Arc::new(Mutex::new(session)),
        };
        let handle = NEXT_HANDLE.fetch_add(1, Ordering::SeqCst);
        lock(sessions()).insert(handle, entry);
        Ok(handle)
    })();
    match result {
        Ok(handle) => handle,
        Err(message) => {
            let _ = env.throw_new("java/lang/IllegalStateException", message);
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeStart<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    projection_token: jint,
    _surface: JObject<'local>,
) -> jboolean {
    let Some(session) = session_for(handle) else {
        let _ = env.throw_new(
            "java/lang/IllegalStateException",
            "native session handle is not valid",
        );
        return JNI_FALSE;
    };
    let result = {
        let mut guard = lock(&session);
        guard.start(projection_token, now_ms())
    };
    if result.is_ok() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeStop<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    let Some(session) = session_for(handle) else {
        return;
    };
    let mut guard = lock(&session);
    let _ = guard.finish(now_ms());
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeRelease<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    let key = handle;
    lock(callbacks()).remove(&key);
    lock(sessions()).remove(&key);
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeSaveInstantReplay<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    output_path: JString<'local>,
) -> jboolean {
    let Some(session) = session_for(handle) else {
        return JNI_FALSE;
    };
    let path = match java_string(&mut env, &output_path) {
        Ok(path) => path,
        Err(message) => {
            lock(&session).set_last_error(message);
            return JNI_FALSE;
        }
    };

    let plan_result = {
        let guard = lock(&session);
        guard.extract_replay()
    };
    let plan = match plan_result {
        Ok(plan) => plan,
        Err(message) => {
            lock(&session).set_last_error(message.clone());
            notify_error(&mut env, handle, 2, &message);
            return JNI_FALSE;
        }
    };

    match Session::render_replay(&plan, &path) {
        Ok(summary) => {
            lock(&session).note_replay_saved();
            notify_replay_saved(&mut env, handle, &summary.path);
            JNI_TRUE
        }
        Err(message) => {
            lock(&session).set_last_error(message.clone());
            notify_error(&mut env, handle, 2, &message);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeGetStats<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jstring {
    let json = match session_for(handle) {
        Some(session) => {
            let guard = lock(&session);
            guard.stats_json(now_ms())
        }
        None => "{}".to_string(),
    };
    match env.new_string(json) {
        Ok(output) => output.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn direct_buffer_slice_at<'a>(
    env: &JNIEnv<'a>,
    buffer: &JByteBuffer<'a>,
    offset: jint,
    length: jint,
) -> Option<&'a [u8]> {
    if offset < 0 || length <= 0 || buffer.is_null() {
        return None;
    }
    let ptr = env.get_direct_buffer_address(buffer).ok()?;
    let cap = env.get_direct_buffer_capacity(buffer).ok()?;
    let start = offset as usize;
    if start >= cap {
        return None;
    }
    let len = (length as usize).min(cap - start);
    if ptr.is_null() || len == 0 {
        return None;
    }
    Some(unsafe { std::slice::from_raw_parts((ptr as *const u8).add(start), len) })
}

fn direct_buffer_slice<'a>(
    env: &JNIEnv<'a>,
    buffer: &JByteBuffer<'a>,
    length: jint,
) -> Option<&'a [u8]> {
    direct_buffer_slice_at(env, buffer, 0, length)
}

/// Direct C ABI entry point used by `libframex_audio` (Oboe realtime callback)
/// to push captured mic PCM into the mixer without bouncing through Kotlin/JNI.
///
/// # Safety
/// When non-null, `data` must be valid for reads of `length` bytes for the
/// duration of this call.
#[no_mangle]
pub unsafe extern "C" fn framex_core_push_audio_pcm(
    handle: i64,
    data: *const u8,
    length: i32,
    pts_us: i64,
    is_mic: u8,
) {
    if data.is_null() || length <= 0 {
        return;
    }
    let Some(entry) = session_entry(handle) else {
        return;
    };
    if !entry.recording.load(Ordering::Acquire) {
        return;
    }
    let slice = std::slice::from_raw_parts(data, length as usize);
    let monotonic_pts = if pts_us > 0 { Some(pts_us) } else { None };
    let mut mixer = lock(&entry.mixer);
    mixer.push_with_pts(is_mic != 0, slice, monotonic_pts);
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeOnAudioData<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    length: jint,
    pts_us: jlong,
    is_mic: jboolean,
) {
    let Some(entry) = session_entry(handle) else {
        return;
    };
    if !entry.recording.load(Ordering::Acquire) {
        return;
    }
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return;
    };
    let len = (length.max(0) as usize).min(bytes.len());
    if len == 0 {
        return;
    }
    let monotonic_pts = if pts_us > 0 { Some(pts_us) } else { None };
    let mut mixer = lock(&entry.mixer);
    mixer.push_with_pts(is_mic != 0, &bytes[..len], monotonic_pts);
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeOnAudioDirect<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    buffer: JByteBuffer<'local>,
    length: jint,
    pts_us: jlong,
    is_mic: jboolean,
) {
    let Some(entry) = session_entry(handle) else {
        return;
    };
    if !entry.recording.load(Ordering::Acquire) {
        return;
    }
    let Some(slice) = direct_buffer_slice(&env, &buffer, length) else {
        return;
    };
    let monotonic_pts = if pts_us > 0 { Some(pts_us) } else { None };
    let mut mixer = lock(&entry.mixer);
    mixer.push_with_pts(is_mic != 0, slice, monotonic_pts);
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeDrainMixedAudio<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    max_samples: jint,
) -> jbyteArray {
    let samples = match session_entry(handle) {
        Some(entry) => {
            let mut mixer = lock(&entry.mixer);
            mixer.drain_mixed(max_samples.max(0) as usize)
        }
        None => Vec::new(),
    };
    let mut bytes = Vec::with_capacity(samples.len() * 2);
    for sample in samples {
        bytes.extend_from_slice(&sample.to_le_bytes());
    }
    match env.byte_array_from_slice(&bytes) {
        Ok(array) => array.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeDrainMixedAudioDirect<
    'local,
>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    buffer: JByteBuffer<'local>,
    max_samples: jint,
) -> jint {
    if max_samples <= 0 || buffer.is_null() {
        return 0;
    }
    let Ok(ptr) = env.get_direct_buffer_address(&buffer) else {
        return 0;
    };
    let Ok(cap) = env.get_direct_buffer_capacity(&buffer) else {
        return 0;
    };
    if ptr.is_null() || cap < 4 {
        return 0;
    }
    let cap_samples = (cap / 2) - ((cap / 2) % 2);
    let request = (max_samples as usize).min(cap_samples);
    if request == 0 {
        return 0;
    }
    let Some(entry) = session_entry(handle) else {
        return 0;
    };
    thread_local! {
        static SCRATCH_PCM: std::cell::RefCell<Vec<i16>> =
            std::cell::RefCell::new(Vec::with_capacity(8_192));
    }
    SCRATCH_PCM.with(|cell| {
        let mut scratch = cell.borrow_mut();
        {
            let mut mixer = lock(&entry.mixer);
            mixer.drain_mixed_into(request, &mut scratch);
        }
        let sample_count = scratch.len().min(cap / 2);
        let byte_len = sample_count * 2;
        if byte_len == 0 {
            return 0;
        }
        #[cfg(target_endian = "little")]
        unsafe {
            std::ptr::copy_nonoverlapping(scratch.as_ptr() as *const u8, ptr, byte_len);
        }
        #[cfg(not(target_endian = "little"))]
        {
            let dst = unsafe { std::slice::from_raw_parts_mut(ptr, byte_len) };
            for (i, sample) in scratch.iter().take(sample_count).enumerate() {
                let le = sample.to_le_bytes();
                dst[i * 2] = le[0];
                dst[i * 2 + 1] = le[1];
            }
        }
        byte_len as jint
    })
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeSetCallback<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    callback: JObject<'local>,
) {
    let key = handle;
    if callback.is_null() {
        lock(callbacks()).remove(&key);
        return;
    }
    match env.new_global_ref(&callback) {
        Ok(global) => {
            lock(callbacks()).insert(key, CallbackRef(global));
        }
        Err(_) => {
            lock(callbacks()).remove(&key);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeConfigureVideo<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    mime: JString<'local>,
    width: jint,
    height: jint,
    csd0: JByteArray<'local>,
    csd1: JByteArray<'local>,
) -> jboolean {
    let Some(session) = session_for(handle) else {
        return JNI_FALSE;
    };
    let mime = match java_string(&mut env, &mime) {
        Ok(value) => value,
        Err(message) => {
            lock(&session).set_last_error(message);
            return JNI_FALSE;
        }
    };
    let Ok(csd0_bytes) = env.convert_byte_array(&csd0) else {
        lock(&session).set_last_error("cannot read video csd-0".to_string());
        return JNI_FALSE;
    };
    let Ok(csd1_bytes) = env.convert_byte_array(&csd1) else {
        lock(&session).set_last_error("cannot read video csd-1".to_string());
        return JNI_FALSE;
    };
    let result = {
        let mut guard = lock(&session);
        guard.configure_video(&mime, width, height, &csd0_bytes, &csd1_bytes)
    };
    match result {
        Ok(()) => JNI_TRUE,
        Err(message) => {
            lock(&session).set_last_error(message);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeConfigureAudio<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    mime: JString<'local>,
    sample_rate: jint,
    channels: jint,
    csd: JByteArray<'local>,
) -> jboolean {
    let Some(session) = session_for(handle) else {
        return JNI_FALSE;
    };
    let mime = match java_string(&mut env, &mime) {
        Ok(value) => value,
        Err(message) => {
            lock(&session).set_last_error(message);
            return JNI_FALSE;
        }
    };
    let Ok(asc) = env.convert_byte_array(&csd) else {
        lock(&session).set_last_error("cannot read audio csd-0".to_string());
        return JNI_FALSE;
    };
    let result = {
        let mut guard = lock(&session);
        guard.configure_audio(&mime, sample_rate, channels, &asc)
    };
    match result {
        Ok(()) => JNI_TRUE,
        Err(message) => {
            lock(&session).set_last_error(message);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeSubmitVideoSample<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    pts_us: jlong,
    flags: jint,
) -> jboolean {
    let Some(session) = session_for(handle) else {
        return JNI_FALSE;
    };
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return JNI_FALSE;
    };
    let accepted = {
        let mut guard = lock(&session);
        guard.submit_video(bytes, pts_us, flags)
    };
    if accepted {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeSubmitVideoDirect<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    buffer: JByteBuffer<'local>,
    length: jint,
    pts_us: jlong,
    flags: jint,
) -> jboolean {
    let Some(session) = session_for(handle) else {
        return JNI_FALSE;
    };
    let Some(slice) = direct_buffer_slice(&env, &buffer, length) else {
        return JNI_FALSE;
    };
    let accepted = {
        let mut guard = lock(&session);
        guard.submit_video_slice(slice, pts_us, flags)
    };
    if accepted {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeSubmitVideoDirectAt<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    buffer: JByteBuffer<'local>,
    offset: jint,
    length: jint,
    pts_us: jlong,
    flags: jint,
) -> jboolean {
    let Some(session) = session_for(handle) else {
        return JNI_FALSE;
    };
    let Some(slice) = direct_buffer_slice_at(&env, &buffer, offset, length) else {
        return JNI_FALSE;
    };
    let accepted = {
        let mut guard = lock(&session);
        guard.submit_video_slice(slice, pts_us, flags)
    };
    if accepted {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeSubmitAudioSample<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    pts_us: jlong,
    sample_count: jint,
) -> jboolean {
    let Some(session) = session_for(handle) else {
        return JNI_FALSE;
    };
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return JNI_FALSE;
    };
    let accepted = {
        let mut guard = lock(&session);
        guard.submit_audio(bytes, pts_us, sample_count.max(0) as u32)
    };
    if accepted {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeSubmitAudioDirect<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    buffer: JByteBuffer<'local>,
    length: jint,
    pts_us: jlong,
    sample_count: jint,
) -> jboolean {
    let Some(session) = session_for(handle) else {
        return JNI_FALSE;
    };
    let Some(slice) = direct_buffer_slice(&env, &buffer, length) else {
        return JNI_FALSE;
    };
    let accepted = {
        let mut guard = lock(&session);
        guard.submit_audio_slice(slice, pts_us, sample_count.max(0) as u32)
    };
    if accepted {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeSubmitAudioDirectAt<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    buffer: JByteBuffer<'local>,
    offset: jint,
    length: jint,
    pts_us: jlong,
    sample_count: jint,
) -> jboolean {
    let Some(session) = session_for(handle) else {
        return JNI_FALSE;
    };
    let Some(slice) = direct_buffer_slice_at(&env, &buffer, offset, length) else {
        return JNI_FALSE;
    };
    let accepted = {
        let mut guard = lock(&session);
        guard.submit_audio_slice(slice, pts_us, sample_count.max(0) as u32)
    };
    if accepted {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeDisableAudio<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    let Some(session) = session_for(handle) else {
        return;
    };
    let mut guard = lock(&session);
    guard.disable_audio();
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeReportQueueDepth<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    depth: jint,
) {
    let Some(session) = session_for(handle) else {
        return;
    };
    let mut guard = lock(&session);
    guard.report_queue_depth(depth.max(0) as u32, now_ms());
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeReportThermal<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    status: JString<'local>,
    temp_c: jfloat,
) {
    let Some(session) = session_for(handle) else {
        return;
    };
    let status = match java_string(&mut env, &status) {
        Ok(value) => value,
        Err(_) => return,
    };
    let temperature = if temp_c.is_finite() && temp_c >= 0.0 {
        Some(temp_c)
    } else {
        None
    };
    let mut guard = lock(&session);
    guard.report_thermal(&status, temperature);
}

#[no_mangle]
pub extern "system" fn Java_io_framex_app_bridge_FrameXNative_nativeLastError<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jstring {
    let message = match session_for(handle) {
        Some(session) => {
            let guard = lock(&session);
            guard.last_error()
        }
        None => "native session handle is not valid".to_string(),
    };
    match env.new_string(message) {
        Ok(output) => output.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
