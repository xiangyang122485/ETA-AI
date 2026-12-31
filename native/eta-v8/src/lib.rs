use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::jstring;
use jni::{JNIEnv, JavaVM};
use std::cell::RefCell;
use std::collections::HashMap;
use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::rc::Rc;
use std::sync::{Mutex, Once, OnceLock};

thread_local! {
    static VM: RefCell<Option<usize>> = RefCell::new(None);
    static HOST: RefCell<Option<GlobalRef>> = RefCell::new(None);
    static ENGINE: RefCell<Option<Rc<Engine>>> = RefCell::new(None);
}

struct ContextEntry {
    // 每个插件 Context 拥有独立 MicrotaskQueue，句柄必须与 Context 一起存活并在 Context 之前释放。
    context: v8::Global<v8::Context>,
    _microtasks: v8::MicrotaskQueueHandle,
}

struct CachedScript {
    source: String,
    script: v8::Global<v8::UnboundScript>,
}

struct Engine {
    // 全局句柄必须在所属 Isolate 销毁前释放：字段按声明顺序 drop，Isolate 放最后。
    // bootstrap 只编译一次，后续每个插件 Context 绑定同一份 UnboundScript。
    bootstrap: RefCell<Option<(String, v8::Global<v8::UnboundScript>)>>,
    // 普通插件脚本按源码哈希缓存已编译的 UnboundScript，重复调用直接绑定执行；容量有界，防内存膨胀。
    scripts: RefCell<HashMap<u64, CachedScript>>,
    script_order: RefCell<Vec<u64>>,
    contexts: RefCell<HashMap<String, ContextEntry>>,
    order: RefCell<Vec<String>>,
    isolate: RefCell<v8::OwnedIsolate>,
}

static ACTIVE_ISOLATE: OnceLock<Mutex<Option<v8::IsolateHandle>>> = OnceLock::new();

fn active_isolate_slot() -> &'static Mutex<Option<v8::IsolateHandle>> {
    ACTIVE_ISOLATE.get_or_init(|| Mutex::new(None))
}

impl Drop for Engine {
    fn drop(&mut self) {
        if let Ok(mut slot) = active_isolate_slot().lock() {
            *slot = None;
        }
        // 每次执行后 isolate 会 exit；释放 contexts 前重新进入，避免持久句柄在未进入的 isolate 上销毁。
        unsafe { self.isolate.get_mut().enter(); }
    }
}

struct IsolateEntry(*const v8::Isolate);

impl IsolateEntry {
    fn new(isolate: &v8::Isolate) -> Self {
        unsafe { isolate.enter(); }
        Self(isolate)
    }
}

impl Drop for IsolateEntry {
    fn drop(&mut self) {
        unsafe { (*self.0).exit(); }
    }
}

const MAX_CONTEXTS: usize = 24;
const MAX_CACHED_SCRIPTS: usize = 32;
const MAX_CACHEABLE_SCRIPT_BYTES: usize = 512 * 1024;
const MIN_CACHEABLE_SCRIPT_BYTES: usize = 128;

fn source_key(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    for byte in bytes {
        hash ^= *byte as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

impl Engine {
    fn shared() -> Rc<Self> {
        ENGINE.with(|cached| {
            if let Some(engine) = cached.borrow().as_ref() {
                return engine.clone();
            }
            static INITIALIZE: Once = Once::new();
            INITIALIZE.call_once(|| {
                v8::V8::initialize_platform(v8::new_default_platform(0, false).make_shared());
                v8::V8::initialize();
            });
            let params = v8::CreateParams::default()
                .heap_limits(32 * 1024 * 1024, 256 * 1024 * 1024);
            let mut isolate = v8::Isolate::new(params);
            isolate.set_microtasks_policy(v8::MicrotasksPolicy::Explicit);
            if let Ok(mut slot) = active_isolate_slot().lock() {
                *slot = Some(isolate.thread_safe_handle());
            }
            unsafe { isolate.exit(); }
            let engine = Rc::new(Self {
                bootstrap: RefCell::new(None),
                scripts: RefCell::new(HashMap::new()),
                script_order: RefCell::new(Vec::new()),
                contexts: RefCell::new(HashMap::new()),
                order: RefCell::new(Vec::new()),
                isolate: RefCell::new(isolate),
            });
            *cached.borrow_mut() = Some(engine.clone());
            engine
        })
    }
}

fn throw_java(env: &mut JNIEnv, message: &str) {
    let _ = env.throw_new("java/lang/IllegalStateException", message);
}

fn take_java_exception(env: &mut JNIEnv) -> Option<String> {
    if !env.exception_check().unwrap_or(false) {
        return None;
    }
    let throwable = env.exception_occurred().ok()?;
    let _ = env.exception_clear();
    let text = env
        .call_method(&throwable, "toString", "()Ljava/lang/String;", &[])
        .ok()
        .and_then(|value| value.l().ok())
        .and_then(|obj| {
            let text = JString::from(obj);
            env.get_string(&text).ok().map(|s| s.into())
        });
    text.or_else(|| Some("JAVA_EXCEPTION".to_string()))
}

fn call_java_host(method: &str, payload: &str) -> Result<String, String> {
    let vm_ptr = VM.with(|slot| *slot.borrow()).ok_or_else(|| "JVM_UNAVAILABLE".to_string())?;
    let vm = unsafe { JavaVM::from_raw(vm_ptr as *mut jni::sys::JavaVM) }.map_err(|error| error.to_string())?;
    let mut guard = vm.attach_current_thread().map_err(|error| error.to_string())?;
    let env = &mut *guard;
    HOST.with(|slot| {
        let borrow = slot.borrow();
        let host = borrow.as_ref().ok_or_else(|| "HOST_UNAVAILABLE".to_string())?;
        let jmethod = env.new_string(method).map_err(|error| error.to_string())?;
        let jpayload = env.new_string(payload).map_err(|error| error.to_string())?;
        let method_obj: JObject = jmethod.into();
        let payload_obj: JObject = jpayload.into();
        let result = env.call_method(
            host.as_obj(),
            "hostCall",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
            &[JValue::Object(&method_obj), JValue::Object(&payload_obj)],
        );
        match result {
            Ok(value) => {
                let obj = value.l().map_err(|error| error.to_string())?;
                let text = JString::from(obj);
                env.get_string(&text).map(|s| s.into()).map_err(|error| error.to_string())
            }
            Err(error) => Err(take_java_exception(env).unwrap_or_else(|| error.to_string())),
        }
    })
}

fn call_java_emit_pcm(bytes: Vec<u8>) -> Result<(), String> {
    let vm_ptr = VM.with(|slot| *slot.borrow()).ok_or_else(|| "JVM_UNAVAILABLE".to_string())?;
    let vm = unsafe { JavaVM::from_raw(vm_ptr as *mut jni::sys::JavaVM) }.map_err(|error| error.to_string())?;
    let mut guard = vm.attach_current_thread().map_err(|error| error.to_string())?;
    let env = &mut *guard;
    let array: JByteArray = env.byte_array_from_slice(&bytes).map_err(|error| error.to_string())?;
    let obj: JObject = array.into();
    HOST.with(|slot| {
        let borrow = slot.borrow();
        let host = borrow.as_ref().ok_or_else(|| "HOST_UNAVAILABLE".to_string())?;
        match env.call_method(host.as_obj(), "emitPcm", "([B)V", &[JValue::Object(&obj)]) {
            Ok(_) => Ok(()),
            Err(error) => Err(take_java_exception(env).unwrap_or_else(|| error.to_string())),
        }
    })
}

fn value_to_bytes(scope: &mut v8::PinScope<'_, '_>, value: v8::Local<v8::Value>) -> Result<Vec<u8>, String> {
    if value.is_uint8_array() {
        let view = v8::Local::<v8::ArrayBufferView>::try_from(value)
            .map_err(|_| "TTS_PCM_MUST_BE_UINT8_ARRAY".to_string())?;
        let length = view.byte_length();
        if length > 16 * 1024 * 1024 {
            return Err("TTS_PCM_TOO_LARGE".to_string());
        }
        let mut output = vec![0u8; length];
        let copied = view.copy_contents(&mut output);
        output.truncate(copied);
        return Ok(output);
    }
    if value.is_array_buffer() {
        let buffer = v8::Local::<v8::ArrayBuffer>::try_from(value)
            .map_err(|_| "TTS_PCM_MUST_BE_UINT8_ARRAY".to_string())?;
        let length = buffer.byte_length();
        if length > 16 * 1024 * 1024 {
            return Err("TTS_PCM_TOO_LARGE".to_string());
        }
        let mut output = vec![0u8; length];
        if let Some(ptr) = buffer.data() {
            unsafe {
                std::ptr::copy_nonoverlapping(ptr.as_ptr() as *const u8, output.as_mut_ptr(), length);
            }
        }
        return Ok(output);
    }
    if value.is_array() {
        let array = v8::Local::<v8::Array>::try_from(value)
            .map_err(|_| "TTS_PCM_MUST_BE_UINT8_ARRAY".to_string())?;
        let length = array.length();
        if length > 16 * 1024 * 1024 {
            return Err("TTS_PCM_TOO_LARGE".to_string());
        }
        let mut output = Vec::with_capacity(length as usize);
        for index in 0..length {
            let item = array.get_index(scope, index)
                .ok_or_else(|| "TTS_PCM_MUST_BE_UINT8_ARRAY".to_string())?;
            let byte = item.int32_value(scope).ok_or_else(|| "TTS_PCM_MUST_BE_UINT8_ARRAY".to_string())?;
            output.push(byte as u8);
        }
        return Ok(output);
    }
    Err("TTS_PCM_MUST_BE_UINT8_ARRAY".to_string())
}

fn throw_js_error(scope: &mut v8::PinScope<'_, '_>, message: &str) {
    if let Some(text) = v8::String::new(scope, message) {
        let exception = v8::Exception::error(scope, text);
        scope.throw_exception(exception);
    }
}

fn host_call_callback<'s>(
    scope: &mut v8::PinScope<'s, '_>,
    arguments: v8::FunctionCallbackArguments<'s>,
    mut result: v8::ReturnValue,
) {
    let output = catch_unwind(AssertUnwindSafe(|| -> Result<String, String> {
        let method = arguments.get(0).to_rust_string_lossy(scope);
        let payload = arguments.get(1).to_rust_string_lossy(scope);
        if method.is_empty() {
            return Err("HOST_CALL_METHOD_MUST_BE_STRING".to_string());
        }
        call_java_host(&method, &payload)
    }));
    match output {
        Ok(Ok(value)) => {
            if let Some(text) = v8::String::new(scope, &value) {
                result.set(text.into());
            }
        }
        Ok(Err(error)) => throw_js_error(scope, &error),
        Err(_) => throw_js_error(scope, "HOST_CALL_PANIC"),
    }
}

fn emit_pcm_callback<'s>(
    scope: &mut v8::PinScope<'s, '_>,
    arguments: v8::FunctionCallbackArguments<'s>,
    _result: v8::ReturnValue,
) {
    let output = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
        let bytes = value_to_bytes(scope, arguments.get(0))?;
        call_java_emit_pcm(bytes)
    }));
    if let Ok(Err(error)) = output {
        throw_js_error(scope, &error);
    } else if output.is_err() {
        throw_js_error(scope, "TTS_CALLBACK_PANIC");
    }
}

fn install_host_functions(scope: &mut v8::PinScope<'_, '_>) -> Result<(), String> {
    let global = scope.get_current_context().global(scope);
    let host_call = v8::Function::builder(host_call_callback)
        .build(scope)
        .ok_or_else(|| "HOST_FUNCTION_BUILD_FAILED".to_string())?;
    let key = v8::String::new(scope, "hostCall").ok_or_else(|| "STRING_ALLOC_FAILED".to_string())?;
    global.set(scope, key.into(), host_call.into());

    let emit_pcm = v8::Function::builder(emit_pcm_callback)
        .build(scope)
        .ok_or_else(|| "HOST_FUNCTION_BUILD_FAILED".to_string())?;
    let key = v8::String::new(scope, "emitPcm").ok_or_else(|| "STRING_ALLOC_FAILED".to_string())?;
    global.set(scope, key.into(), emit_pcm.into());
    Ok(())
}

fn drain_microtasks(scope: &mut v8::PinScope<'_, '_>) -> Result<(), String> {
    v8::tc_scope!(let scope, scope);
    let context = scope.get_current_context();
    if let Some(queue) = context.get_microtask_queue() {
        queue.perform_checkpoint(scope);
        if scope.has_terminated() || scope.is_execution_terminating() {
            scope.cancel_terminate_execution();
            return Err("PLUGIN_EXECUTION_TIMEOUT".to_string());
        }
        if let Some(exception) = scope.exception() {
            return Err(exception.to_rust_string_lossy(scope));
        }
    }
    Ok(())
}

fn run_source_in_current_context(
    engine: &Rc<Engine>,
    scope: &mut v8::PinScope<'_, '_>,
    source: &str,
    cacheable: bool,
) -> Result<String, String> {
    v8::tc_scope!(let scope, scope);
    let key = source_key(source.as_bytes());
    let mut cached = None;
    if cacheable {
        let cache = engine.scripts.borrow();
        if let Some(entry) = cache.get(&key) {
            if entry.source == source {
                cached = Some(v8::Local::new(scope, &entry.script));
            }
        }
    }
    let script = if let Some(unbound) = cached {
        if cacheable {
            let mut order = engine.script_order.borrow_mut();
            order.retain(|item| *item != key);
            order.push(key);
        }
        unbound.bind_to_current_context(scope)
    } else {
        let code = v8::String::new(scope, source).ok_or_else(|| "SCRIPT_TOO_LARGE".to_string())?;
        let compiled = match v8::Script::compile(scope, code, None) {
            Some(script) => script,
            None => {
                if scope.has_terminated() || scope.is_execution_terminating() {
                    scope.cancel_terminate_execution();
                    return Err("PLUGIN_EXECUTION_TIMEOUT".to_string());
                }
                return Err(scope.exception()
                    .map(|exception| exception.to_rust_string_lossy(scope))
                    .unwrap_or_else(|| "PLUGIN_EXECUTION_FAILED".to_string()));
            }
        };
        let unbound = compiled.get_unbound_script(scope);
        if cacheable {
            let mut cache = engine.scripts.borrow_mut();
            let mut order = engine.script_order.borrow_mut();
            if cache.len() >= MAX_CACHED_SCRIPTS {
                if let Some(oldest) = order.first().copied() {
                    order.remove(0);
                    cache.remove(&oldest);
                }
            }
            cache.insert(key, CachedScript {
                source: source.to_string(),
                script: v8::Global::new(scope, unbound),
            });
            order.retain(|item| *item != key);
            order.push(key);
        }
        unbound.bind_to_current_context(scope)
    };
    let value = match script.run(scope) {
        Some(value) => value,
        None => {
            if scope.has_terminated() || scope.is_execution_terminating() {
                scope.cancel_terminate_execution();
                return Err("PLUGIN_EXECUTION_TIMEOUT".to_string());
            }
            return Err(scope.exception()
                .map(|exception| exception.to_rust_string_lossy(scope))
                .unwrap_or_else(|| "PLUGIN_EXECUTION_FAILED".to_string()));
        }
    };
    if scope.has_terminated() || scope.is_execution_terminating() {
        scope.cancel_terminate_execution();
        return Err("PLUGIN_EXECUTION_TIMEOUT".to_string());
    }
    if let Some(exception) = scope.exception() {
        return Err(exception.to_rust_string_lossy(scope));
    }
    if value.is_null() || value.is_undefined() {
        return Ok("null".to_string());
    }
    if value.is_string() {
        let text = value.to_rust_string_lossy(scope);
        return Ok(if text.trim().is_empty() { "null".to_string() } else { text });
    }
    let text = value
        .to_string(scope)
        .map(|s| s.to_rust_string_lossy(scope))
        .unwrap_or_else(|| "null".to_string());
    Ok(if text.trim().is_empty() { "null".to_string() } else { text })
}

/**
 * V8 bootstrap 只编译一次并缓存为 UnboundScript；每个插件 Context 直接绑定同一份字节码，
 * 避免每次新建 Context 都重新解析并编译大型 V8NodeCompat prelude。
 */
fn run_bootstrap(engine: &Rc<Engine>, scope: &mut v8::PinScope<'_, '_>, bootstrap: &str) -> Result<(), String> {
    v8::tc_scope!(let scope, scope);
    let mut cached = None;
    {
        let cache = engine.bootstrap.borrow();
        if let Some((source, script)) = cache.as_ref() {
            if source == bootstrap {
                cached = Some(v8::Local::new(scope, script));
            }
        }
    }
    let script = if let Some(unbound) = cached {
        unbound.bind_to_current_context(scope)
    } else {
        let code = v8::String::new(scope, bootstrap).ok_or_else(|| "SCRIPT_TOO_LARGE".to_string())?;
        let compiled = match v8::Script::compile(scope, code, None) {
            Some(script) => script,
            None => {
                if scope.has_terminated() || scope.is_execution_terminating() {
                    scope.cancel_terminate_execution();
                    return Err("PLUGIN_EXECUTION_TIMEOUT".to_string());
                }
                return Err(scope.exception()
                    .map(|exception| exception.to_rust_string_lossy(scope))
                    .unwrap_or_else(|| "PLUGIN_EXECUTION_FAILED".to_string()));
            }
        };
        let unbound = compiled.get_unbound_script(scope);
        let global = v8::Global::new(scope, unbound);
        *engine.bootstrap.borrow_mut() = Some((bootstrap.to_string(), global));
        unbound.bind_to_current_context(scope)
    };
    let _value = match script.run(scope) {
        Some(value) => value,
        None => {
            if scope.has_terminated() || scope.is_execution_terminating() {
                scope.cancel_terminate_execution();
                return Err("PLUGIN_EXECUTION_TIMEOUT".to_string());
            }
            return Err(scope.exception()
                .map(|exception| exception.to_rust_string_lossy(scope))
                .unwrap_or_else(|| "PLUGIN_EXECUTION_FAILED".to_string()));
        }
    };
    if scope.has_terminated() || scope.is_execution_terminating() {
        scope.cancel_terminate_execution();
        return Err("PLUGIN_EXECUTION_TIMEOUT".to_string());
    }
    if let Some(exception) = scope.exception() {
        return Err(exception.to_rust_string_lossy(scope));
    }
    Ok(())
}

fn create_context(engine: &Rc<Engine>, key: &str, bootstrap: &str) -> Result<(), String> {
    let mut guard = engine.isolate.borrow_mut();
    let isolate = &mut *guard;
    let _entry = IsolateEntry::new(isolate);
    let microtasks = v8::MicrotaskQueue::new(isolate, v8::MicrotasksPolicy::Explicit);
    let outcome = {
        v8::scope!(let scope, isolate);
        let context = v8::Context::new(scope, Default::default());
        context.set_microtask_queue(&microtasks);
        let scope = &mut v8::ContextScope::new(scope, context);
        let result = (|| -> Result<(), String> {
            install_host_functions(scope)?;
            if !bootstrap.is_empty() {
                run_bootstrap(engine, scope, bootstrap)?;
            }
            Ok(())
        })();
        let result = if result.is_ok() { drain_microtasks(scope) } else { result };
        if result.is_ok() {
            let global = v8::Global::new(scope, context);
            {
                let mut contexts = engine.contexts.borrow_mut();
                let mut order = engine.order.borrow_mut();
                if contexts.len() >= MAX_CONTEXTS {
                    if let Some(oldest) = order.first().cloned() {
                        order.remove(0);
                        contexts.remove(&oldest);
                    }
                }
                contexts.insert(key.to_string(), ContextEntry { context: global, _microtasks: microtasks });
                order.retain(|item| item != key);
                order.push(key.to_string());
            }
        }
        result
    };
    outcome
}

fn ensure_and_run(
    engine: &Rc<Engine>,
    key: &str,
    bootstrap: &str,
    script_name: &str,
    source: &str,
) -> Result<String, String> {
    let exists = engine.contexts.borrow().contains_key(key);
    if !exists {
        create_context(engine, key, bootstrap)?;
    }
    let cacheable = source.len() >= MIN_CACHEABLE_SCRIPT_BYTES
        && source.len() <= MAX_CACHEABLE_SCRIPT_BYTES
        && script_name != "eta-setup"
        && script_name != "tts-setup"
        && script_name != "eta-async-step";
    let mut guard = engine.isolate.borrow_mut();
    let isolate = &mut *guard;
    let _entry = IsolateEntry::new(isolate);
    // 清掉上一次超时终止残留的标志，防止上下文被 V8 永久视为 terminating。
    isolate.cancel_terminate_execution();
    let outcome = {
        v8::scope!(let scope, isolate);
        let context_local = {
            let contexts = engine.contexts.borrow();
            let entry = contexts.get(key).ok_or_else(|| "CONTEXT_MISSING".to_string())?;
            v8::Local::new(scope, &entry.context)
        };
        let scope = &mut v8::ContextScope::new(scope, context_local);
        let result = run_source_in_current_context(engine, scope, source, cacheable);
        match result {
            Ok(value) => match drain_microtasks(scope) {
                Ok(()) => Ok(value),
                Err(error) => Err(error),
            },
            Err(error) => Err(error),
        }
    };
    isolate.cancel_terminate_execution();
    if matches!(&outcome, Err(error) if error == "PLUGIN_EXECUTION_TIMEOUT") {
        // 被超时中断的 Context 可能停留在半执行状态，直接丢弃，下一次请求用干净的 Context。
        engine.contexts.borrow_mut().remove(key);
        engine.order.borrow_mut().retain(|item| item != key);
    }
    outcome
}

#[no_mangle]
pub extern "system" fn Java_io_github_mangi_eta_plugin_NativeV8Bridge_nativeExecute(
    mut env: JNIEnv,
    _this: JObject,
    context_key: JString,
    bootstrap: JString,
    script_name: JString,
    source: JString,
    host: JObject,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<String, String> {
        let key: String = env.get_string(&context_key).map_err(|e| e.to_string())?.into();
        let bootstrap: String = env.get_string(&bootstrap).map_err(|e| e.to_string())?.into();
        let script_name: String = env.get_string(&script_name).map_err(|e| e.to_string())?.into();
        let source: String = env.get_string(&source).map_err(|e| e.to_string())?.into();
        let vm = env.get_java_vm().map_err(|e| e.to_string())?;
        let host_ref = env.new_global_ref(&host).map_err(|e| e.to_string())?;
        VM.with(|slot| *slot.borrow_mut() = Some(vm.get_java_vm_pointer() as usize));
        HOST.with(|slot| *slot.borrow_mut() = Some(host_ref));
        let engine = Engine::shared();
        let outcome = ensure_and_run(&engine, &key, &bootstrap, &script_name, &source);
        outcome
    })).unwrap_or_else(|_| Err("V8_NATIVE_PANIC".to_string()));
    HOST.with(|slot| *slot.borrow_mut() = None);
    match result {
        Ok(value) => match env.new_string(value) {
            Ok(text) => text.into_raw(),
            Err(error) => {
                throw_java(&mut env, &error.to_string());
                std::ptr::null_mut()
            }
        },
        Err(error) => {
            throw_java(&mut env, &error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_mangi_eta_plugin_NativeV8Bridge_nativeDispose(
    _env: JNIEnv,
    _this: JObject,
) {
    ENGINE.with(|slot| {
        *slot.borrow_mut() = None;
    });
    HOST.with(|slot| *slot.borrow_mut() = None);
}

/// 供 Kotlin 超时/取消路径从其他线程中断当前 V8 执行，等价于 Operit2 的 terminate_execution。
#[no_mangle]
pub extern "system" fn Java_io_github_mangi_eta_plugin_NativeV8Bridge_nativeTerminate(
    _env: JNIEnv,
    _this: JObject,
) {
    if let Ok(slot) = active_isolate_slot().lock() {
        if let Some(handle) = slot.as_ref() {
            handle.terminate_execution();
        }
    }
}

/// Android 17（API 37）的 libc 已不再导出 `__clear_cache`，而 V8 的 arm64 静态库仍引用该符号。
/// 在本地提供该符号，按 ARM64 要求执行数据缓存清理与指令缓存失效，避免 `dlopen` 失败。
#[cfg(target_arch = "aarch64")]
#[no_mangle]
pub unsafe extern "C" fn __clear_cache(begin: *mut u8, end: *mut u8) {
    use std::arch::asm;
    let start = begin as usize;
    let stop = end as usize;
    if start >= stop {
        return;
    }
    let ctr: u64;
    asm!("mrs {}, ctr_el0", out(reg) ctr, options(nostack, preserves_flags));
    let dcache_line = 4usize << ((ctr >> 16) & 0xf);
    let icache_line = 4usize << (ctr & 0xf);
    let mut addr = start & !(dcache_line - 1);
    while addr < stop {
        asm!("dc cvau, {}", in(reg) addr, options(nostack, preserves_flags));
        addr += dcache_line;
    }
    asm!("dsb ish", options(nostack, preserves_flags));
    let mut addr = start & !(icache_line - 1);
    while addr < stop {
        asm!("ic ivau, {}", in(reg) addr, options(nostack, preserves_flags));
        addr += icache_line;
    }
    asm!("dsb ish", "isb", options(nostack, preserves_flags));
}

#[allow(dead_code)]
fn _keep_types(_: *const c_void, _: JClass) {}
