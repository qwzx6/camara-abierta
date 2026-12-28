//! Núcleo nativo de Nitid.
//!
//! Contiene el procesado de la ráfaga (sin inteligencia artificial) y el puente JNI
//! que lo expone a Kotlin como `com.qwzx6.nitid.NativeProcessor`.

pub mod align;
pub mod pipeline;

#[cfg(target_os = "android")]
mod android_bridge;

pub use pipeline::{
    error_report, parse_options, process_burst, Options, PipelineError, Report,
};
