use akun_core::error::{AkunError, AkunResult};
use jni::objects::{JByteArray, JString};
use jni::sys::jbyteArray;
use jni::JNIEnv;
use zeroize::Zeroizing;

pub fn jstring_to_rust(env: &mut JNIEnv, input: &JString) -> AkunResult<String> {
    if input.is_null() {
        return Err(AkunError::InvalidRpcRequest("Null JNI string argument.".into()));
    }
    let s = env
        .get_string(input)
        .map_err(|_| AkunError::InvalidRpcRequest("Failed to read JNI UTF-8 string.".into()))?;
    Ok(s.into())
}

pub fn jbytearray_to_zeroizing(env: &JNIEnv, arr: &JByteArray) -> AkunResult<Zeroizing<Vec<u8>>> {
    if arr.is_null() {
        return Err(AkunError::InvalidRpcRequest("Null JNI byte array argument.".into()));
    }
    let bytes = env
        .convert_byte_array(arr)
        .map_err(|_| AkunError::InvalidRpcRequest("Failed to read JNI byte array.".into()))?;
    Ok(Zeroizing::new(bytes))
}

pub fn bytes_to_jbytearray(env: &JNIEnv, bytes: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(bytes) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
