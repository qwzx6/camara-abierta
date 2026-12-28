//! Puente JNI con Kotlin. Solo se compila cuando el objetivo es Android.
//!
//! Kotlin llama a `NativeProcessor.nativeProcessBurst(frames, salida, opciones)`.
//! Siempre devuelve texto `clave=valor` (con `status=ok` o `status=error`), de modo
//! que un fallo del procesado se convierte en un error visible y nunca en una
//! excepción que tumbe la app.

use crate::pipeline::{error_report, process_burst};
use jni::objects::{JClass, JObjectArray, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use std::path::Path;

fn read_string(env: &mut JNIEnv, value: &JString) -> Result<String, String> {
    let java_str = env.get_string(value).map_err(|e| e.to_string())?;
    Ok(java_str
        .to_str()
        .map(|s| s.to_owned())
        .unwrap_or_else(|_| java_str.to_string_lossy().into_owned()))
}

fn run<'local>(
    env: &mut JNIEnv<'local>,
    frames: &JObjectArray<'local>,
    output: &JString<'local>,
    options: &JString<'local>,
) -> Result<String, String> {
    let len = env.get_array_length(frames).map_err(|e| e.to_string())?;
    if len < 0 {
        return Err("lista de fotogramas inválida".to_string());
    }
    let mut paths: Vec<String> = Vec::with_capacity(len as usize);
    for i in 0..len {
        let element = env
            .get_object_array_element(frames, i)
            .map_err(|e| e.to_string())?;
        let java = JString::from(element);
        let text = read_string(env, &java)?;
        paths.push(text);
    }
    let output_path = read_string(env, output)?;
    let options_text = read_string(env, options)?;

    let text = match process_burst(&paths, Path::new(&output_path), &options_text) {
        Ok(report) => report.to_text(),
        Err(err) => error_report(&err),
    };
    Ok(text)
}

/// `Java_com_qwzx6_nitid_NativeProcessor_nativeProcessBurst`
#[no_mangle]
pub extern "system" fn Java_com_qwzx6_nitid_NativeProcessor_nativeProcessBurst<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    frames: JObjectArray<'local>,
    output: JString<'local>,
    options: JString<'local>,
) -> jstring {
    let text = match run(&mut env, &frames, &output, &options) {
        Ok(text) => text,
        Err(message) => {
            let clean = message.replace(|c: char| c == '\n' || c == '\r', " ");
            format!("status=error\ncode=jni\nmessage={clean}\n")
        }
    };
    match env.new_string(text) {
        Ok(java_text) => java_text.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
