use std::ffi::{c_char, CStr, CString};
use std::panic::catch_unwind;
use std::ptr;

/// 原生 C ABI 调用入口。
///
/// # Safety
/// `path` 和 `input` 必须指向有效的以 NUL 结尾的 UTF-8 C 字符串，且在调用期间保持可读；
/// 返回的非空指针必须由调用方通过 `ma_free` 释放一次。
#[no_mangle]
pub unsafe extern "C" fn ma_call(path: *const c_char, input: *const c_char) -> *mut c_char {
    if path.is_null() || input.is_null() {
        return ptr::null_mut();
    }
    catch_unwind(|| {
        let path = CStr::from_ptr(path).to_str().ok()?;
        let input = CStr::from_ptr(input).to_str().ok()?;
        Some(CString::new(crate::dispatch(path, input)).ok()?.into_raw())
    })
    .ok()
    .flatten()
    .unwrap_or(ptr::null_mut())
}

/// 释放 `ma_call` 返回的 C 字符串。
///
/// # Safety
/// `result` 必须为空指针，或是由 `ma_call` 返回且尚未释放的指针。
#[no_mangle]
pub unsafe extern "C" fn ma_free(result: *mut c_char) {
    if !result.is_null() {
        drop(CString::from_raw(result))
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_dev_mobileagent_Core_call(
    mut env: jni::JNIEnv,
    _object: jni::objects::JObject,
    path: jni::objects::JString,
    input: jni::objects::JString,
) -> jni::sys::jstring {
    catch_unwind(std::panic::AssertUnwindSafe(|| {
        let path: String = env.get_string(&path).ok()?.into();
        let input: String = env.get_string(&input).ok()?.into();
        Some(
            env.new_string(crate::dispatch(&path, &input))
                .ok()?
                .into_raw(),
        )
    }))
    .ok()
    .flatten()
    .unwrap_or(ptr::null_mut())
}
