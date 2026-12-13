//! JNI entry points used by `com.metrolist.android.recognition.NativeFingerprint`.
//!
//! Contract:
//! - One call per recognition (never per sample or per row).
//! - Input is copied once out of the JVM heap; the signature is the only output.
//! - Errors and panics return `null` so Kotlin can fall back to the reference implementation.

use jni::objects::{JByteArray, JObject};
use jni::sys::{jint, jstring};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};

/// Must match `NativeFingerprint.NATIVE_API_VERSION` in Kotlin.
const NATIVE_API_VERSION: jint = 1;

#[no_mangle]
pub extern "system" fn Java_com_metrolist_android_recognition_NativeFingerprint_apiVersion(
    _env: JNIEnv,
    _this: JObject,
) -> jint {
    NATIVE_API_VERSION
}

#[no_mangle]
pub extern "system" fn Java_com_metrolist_android_recognition_NativeFingerprint_fingerprintPcm16(
    env: JNIEnv,
    _this: JObject,
    pcm: JByteArray,
    input_rate: jint,
) -> jstring {
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        if pcm.is_null() || input_rate <= 0 {
            return None;
        }
        let bytes = env.convert_byte_array(&pcm).ok()?;
        crate::fingerprint_pcm16_le(&bytes, input_rate as u32).ok()
    }));

    match outcome {
        Ok(Some(signature)) => match env.new_string(signature) {
            Ok(value) => value.into_raw(),
            Err(_) => std::ptr::null_mut(),
        },
        _ => std::ptr::null_mut(),
    }
}
