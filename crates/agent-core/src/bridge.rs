use std::ffi::{c_char, CStr, CString};
use std::panic::catch_unwind;
use std::ptr;

// 输入指针仅在调用期间借用；返回值由调用方用 ma_free 释放一次。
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
