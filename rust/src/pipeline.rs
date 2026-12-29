//! Procesado de la ráfaga, sin inteligencia artificial:
//!
//! 1. Se decodifica el fotograma de referencia (el más nítido, elegido en Kotlin).
//! 2. Se estima la traslación de cada fotograma respecto a la referencia.
//! 3. Se promedian los fotogramas alineados (con interpolación bilineal) para reducir ruido.
//! 4. Balance de blancos suave (mundo gris con ganancias limitadas).
//! 5. Contraste local (unsharp mask de radio grande sobre la luminancia).
//! 6. Nitidez suave (unsharp mask de radio 1 con umbral para no realzar el ruido).
//! 7. Se codifica el JPEG final en un archivo temporal y se renombra al destino.
//!
//! Todo el trabajo pesado se reparte por filas o columnas con Rayon usando
//! `núcleos - 1` hilos, de modo que quede al menos un núcleo libre para la cámara.
//! Si algo falla, el destino no se crea (y si existía una salida previa se borra).

use crate::align::{estimate_translation, LumaPyramid, BASE_MAX};
use jpeg_decoder::{Decoder, PixelFormat};
use jpeg_encoder::{ColorType, Encoder, SamplingFactor};
use rayon::prelude::*;
use std::fmt;
use std::fs::{self, File};
use std::io::BufReader;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::time::{Duration, Instant};

const DEFAULT_MAX_DIM: u32 = 4096;
const DEFAULT_QUALITY: u8 = 92;

/// Error del procesado con un código estable para que Kotlin distinga la falta de memoria.
#[derive(Debug, Clone)]
pub struct PipelineError {
    pub code: &'static str,
    pub message: String,
}

impl PipelineError {
    pub fn new(code: &'static str, message: impl Into<String>) -> Self {
        PipelineError {
            code,
            message: message.into(),
        }
    }

    pub fn memory(message: impl Into<String>) -> Self {
        PipelineError::new("memoria", message)
    }
}

impl fmt::Display for PipelineError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "[{}] {}", self.code, self.message)
    }
}

impl std::error::Error for PipelineError {}

/// Opciones que llegan desde Kotlin como `max_dim=2048;quality=92`.
#[derive(Debug, Clone, Copy)]
pub struct Options {
    /// Lado mayor máximo de la imagen procesada (la original no se toca).
    pub max_dim: u32,
    /// Calidad del JPEG de salida (60..=98).
    pub quality: u8,
    /// Zoom digital (recorte central) que se aplica tras decodificar (1.0..=8.0).
    pub zoom: f32,
}

impl Default for Options {
    fn default() -> Self {
        Options {
            max_dim: DEFAULT_MAX_DIM,
            quality: DEFAULT_QUALITY,
            zoom: 1.0,
        }
    }
}

pub fn parse_options(text: &str) -> Options {
    let mut options = Options::default();
    for part in text.split(|c: char| c == ';' || c == '\n' || c == ',') {
        let part = part.trim();
        if let Some(value) = part.strip_prefix("max_dim=") {
            if let Ok(n) = value.trim().parse::<u32>() {
                options.max_dim = n.clamp(256, 8192);
            }
        } else if let Some(value) = part.strip_prefix("quality=") {
            if let Ok(q) = value.trim().parse::<u8>() {
                options.quality = q.clamp(60, 98);
            }
        } else if let Some(value) = part.strip_prefix("zoom=") {
            if let Ok(z) = value.trim().parse::<f32>() {
                if z.is_finite() {
                    options.zoom = z.clamp(1.0, 8.0);
                }
            }
        }
    }
    options
}

/// Resultado de un procesado correcto. Se serializa como líneas `clave=valor`.
#[derive(Debug, Clone)]
pub struct Report {
    pub width: u32,
    pub height: u32,
    pub frames_total: usize,
    pub frames_used: usize,
    pub frames_skipped: usize,
    pub decode_ref_ms: f64,
    pub align_ms: f64,
    pub average_ms: f64,
    pub white_balance_ms: f64,
    pub local_contrast_ms: f64,
    pub sharpen_ms: f64,
    pub encode_ms: f64,
    pub total_ms: f64,
    pub noise_before: f64,
    pub noise_after: f64,
    pub output_bytes: u64,
}

impl Report {
    pub fn to_text(&self) -> String {
        let mut s = String::with_capacity(512);
        s.push_str("status=ok\n");
        s.push_str(&format!("width={}\nheight={}\n", self.width, self.height));
        s.push_str(&format!("frames_total={}\n", self.frames_total));
        s.push_str(&format!("frames_used={}\n", self.frames_used));
        s.push_str(&format!("frames_skipped={}\n", self.frames_skipped));
        s.push_str(&format!("decode_ref_ms={:.1}\n", self.decode_ref_ms));
        s.push_str(&format!("align_ms={:.1}\n", self.align_ms));
        s.push_str(&format!("average_ms={:.1}\n", self.average_ms));
        s.push_str(&format!("white_balance_ms={:.1}\n", self.white_balance_ms));
        s.push_str(&format!("local_contrast_ms={:.1}\n", self.local_contrast_ms));
        s.push_str(&format!("sharpen_ms={:.1}\n", self.sharpen_ms));
        s.push_str(&format!("encode_ms={:.1}\n", self.encode_ms));
        s.push_str(&format!("total_ms={:.1}\n", self.total_ms));
        s.push_str(&format!("noise_before={:.3}\n", self.noise_before));
        s.push_str(&format!("noise_after={:.3}\n", self.noise_after));
        s.push_str(&format!("output_bytes={}\n", self.output_bytes));
        s
    }
}

/// Texto de error con el mismo formato `clave=valor` que [Report::to_text].
pub fn error_report(err: &PipelineError) -> String {
    let clean = err.message.replace(|c: char| c == '\n' || c == '\r', " ");
    format!("status=error\ncode={}\nmessage={}\n", err.code, clean)
}

fn ms(duration: Duration) -> f64 {
    duration.as_secs_f64() * 1000.0
}

static POOL_THREADS: OnceLock<usize> = OnceLock::new();

/// Crea el pool global de Rayon con un hilo menos que núcleos (mínimo uno).
/// Devuelve cuántos hilos quedaron configurados.
pub fn init_thread_pool() -> usize {
    let cores = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(2);
    let threads = cores.saturating_sub(1).max(1);
    // Si otro código ya creó el pool global, se ignora el error y se usa el existente.
    let _ = rayon::ThreadPoolBuilder::new()
        .num_threads(threads)
        .thread_name(|i| format!("nitid-worker-{i}"))
        .build_global();
    *POOL_THREADS.get_or_init(|| threads)
}

// ------------------------------------------------------------------ memoria

fn try_alloc_u8(n: usize) -> Result<Vec<u8>, PipelineError> {
    let mut v: Vec<u8> = Vec::new();
    v.try_reserve_exact(n)
        .map_err(|_| PipelineError::memory("no hay memoria para el buffer de imagen"))?;
    v.resize(n, 0);
    Ok(v)
}

fn try_alloc_u16(n: usize) -> Result<Vec<u16>, PipelineError> {
    let mut v: Vec<u16> = Vec::new();
    v.try_reserve_exact(n)
        .map_err(|_| PipelineError::memory("no hay memoria para el buffer de trabajo"))?;
    v.resize(n, 0);
    Ok(v)
}

/// Memoria libre aproximada en Linux/Android leyendo `/proc/meminfo`.
fn available_memory_bytes() -> Option<u64> {
    let text = fs::read_to_string("/proc/meminfo").ok()?;
    for line in text.lines() {
        if let Some(rest) = line.strip_prefix("MemAvailable:") {
            let kb: u64 = rest.split_whitespace().next()?.parse().ok()?;
            return Some(kb.saturating_mul(1024));
        }
    }
    None
}

/// Comprueba antes de reservar nada grande que hay memoria suficiente.
/// Si no se puede leer `/proc/meminfo` (por ejemplo en las pruebas de escritorio) no limita.
fn preflight_memory(work_w: usize, work_h: usize) -> Result<(), PipelineError> {
    if let Some(avail) = available_memory_bytes() {
        let px = (work_w as u64).saturating_mul(work_h as u64);
        // ~16 bytes por píxel (RGB, acumulador u16, fotograma actual y margen del decodificador)
        // más 96 MB de holgura para el propio proceso y el sistema.
        let estimate = px.saturating_mul(16).saturating_add(96 * 1024 * 1024);
        if avail < estimate {
            return Err(PipelineError::memory(format!(
                "memoria insuficiente: {} MB libres, {} MB estimados",
                avail / (1024 * 1024),
                estimate / (1024 * 1024)
            )));
        }
    }
    Ok(())
}

// ------------------------------------------------------------------ JPEG

struct Frame {
    rgb: Vec<u8>,
    width: usize,
    height: usize,
}

struct Decoded {
    frame: Frame,
    exif: Option<Vec<u8>>,
}

fn open_decoder(path: &Path) -> Result<Decoder<BufReader<File>>, PipelineError> {
    let file = File::open(path)
        .map_err(|e| PipelineError::new("io", format!("no se pudo abrir un fotograma: {e}")))?;
    Ok(Decoder::new(BufReader::new(file)))
}

fn read_jpeg_size(path: &Path) -> Result<(u32, u32), PipelineError> {
    let mut decoder = open_decoder(path)?;
    decoder
        .read_info()
        .map_err(|e| PipelineError::new("decodificar", format!("la referencia no es un JPEG válido: {e}")))?;
    let info = decoder
        .info()
        .ok_or_else(|| PipelineError::new("decodificar", "la referencia no tiene cabecera JPEG"))?;
    Ok((info.width as u32, info.height as u32))
}

/// Factor de reducción DCT (1, 2, 4 u 8) para que el lado mayor no supere `max_dim`
/// sin bajar más resolución de la necesaria.
fn choose_dct_factor(w: u32, h: u32, max_dim: u32) -> u32 {
    let longest = w.max(h);
    for factor in [1u32, 2, 4, 8] {
        if longest.div_ceil(factor) <= max_dim {
            return factor;
        }
    }
    8
}

fn div_ceil(a: u32, b: u32) -> u32 {
    (a + b - 1) / b
}

/// Decodifica un JPEG aplicando una reducción DCT (`factor` = 1, 2, 4 u 8) y, si
/// aún así supera `max_dim`, un reescalado bilineal final. Conserva el EXIF de
/// la referencia (incluida la orientación) para incrustarlo en la salida.
fn decode_at(
    path: &Path,
    factor: u32,
    max_dim: u32,
    want_exif: bool,
    zoom: f32,
) -> Result<Decoded, PipelineError> {
    let mut decoder = open_decoder(path)?;
    decoder
        .read_info()
        .map_err(|e| PipelineError::new("decodificar", format!("JPEG no válido: {e}")))?;
    let info = decoder
        .info()
        .ok_or_else(|| PipelineError::new("decodificar", "JPEG sin cabecera"))?;
    let ow = info.width as u32;
    let oh = info.height as u32;
    if ow == 0 || oh == 0 {
        return Err(PipelineError::new("decodificar", "JPEG con dimensiones vacías"));
    }
    if factor > 1 {
        // Pedir el tamaño exacto de la escala deseada hace que jpeg-decoder elija ese factor DCT.
        let req_w = div_ceil(ow, factor).min(u16::MAX as u32) as u16;
        let req_h = div_ceil(oh, factor).min(u16::MAX as u32) as u16;
        decoder
            .scale(req_w, req_h)
            .map_err(|e| PipelineError::new("decodificar", format!("no se pudo escalar el JPEG: {e}")))?;
    }
    let pixels = decoder
        .decode()
        .map_err(|e| PipelineError::new("decodificar", format!("JPEG dañado o no soportado: {e}")))?;
    let info = decoder
        .info()
        .ok_or_else(|| PipelineError::new("decodificar", "JPEG sin información tras decodificar"))?;
    let w = info.width as usize;
    let h = info.height as usize;
    if w == 0 || h == 0 {
        return Err(PipelineError::new("decodificar", "JPEG vacío tras decodificar"));
    }

    let rgb = match info.pixel_format {
        PixelFormat::RGB24 => pixels,
        PixelFormat::L8 => {
            if pixels.len() < w * h {
                return Err(PipelineError::new("decodificar", "JPEG en gris incompleto"));
            }
            let mut out = try_alloc_u8(w * h * 3)?;
            out.par_chunks_mut(w * 3)
                .zip(pixels.par_chunks(w))
                .for_each(|(dst, src)| {
                    for (x, &g) in src.iter().enumerate() {
                        dst[x * 3] = g;
                        dst[x * 3 + 1] = g;
                        dst[x * 3 + 2] = g;
                    }
                });
            out
        }
        other => {
            return Err(PipelineError::new(
                "decodificar",
                format!("formato JPEG no soportado ({other:?})"),
            ));
        }
    };
    if rgb.len() != w * h * 3 {
        return Err(PipelineError::new("decodificar", "tamaño de píxeles inesperado"));
    }

    let exif = if want_exif {
        decoder.exif_data().map(|tiff| {
            let mut payload = Vec::with_capacity(6 + tiff.len());
            payload.extend_from_slice(b"Exif\0\0");
            payload.extend_from_slice(tiff);
            payload
        })
    } else {
        None
    };

    let (rgb, width, height) = if (w as u32).max(h as u32) > max_dim {
        downscale_to_fit(rgb, w, h, max_dim)?
    } else {
        (rgb, w, h)
    };
    let (rgb, width, height) = crop_center(rgb, width, height, zoom)?;

    Ok(Decoded {
        frame: Frame {
            rgb,
            width,
            height,
        },
        exif,
    })
}

/// Recorte central para el zoom digital que supera el máximo de la cámara.
fn crop_center(
    rgb: Vec<u8>,
    w: usize,
    h: usize,
    zoom: f32,
) -> Result<(Vec<u8>, usize, usize), PipelineError> {
    if zoom <= 1.001 || w < 16 || h < 16 {
        return Ok((rgb, w, h));
    }
    let cw = ((w as f32 / zoom).round() as usize).clamp(16, w);
    let ch = ((h as f32 / zoom).round() as usize).clamp(16, h);
    if cw == w && ch == h {
        return Ok((rgb, w, h));
    }
    let left = (w - cw) / 2;
    let top = (h - ch) / 2;
    let mut out = try_alloc_u8(cw * ch * 3)?;
    out.par_chunks_mut(cw * 3).enumerate().for_each(|(y, row)| {
        let sy = top + y;
        let start = (sy * w + left) * 3;
        row.copy_from_slice(&rgb[start..start + cw * 3]);
    });
    Ok((out, cw, ch))
}

/// Reescalado bilineal cuando la reducción DCT (1/8) no basta para llegar a `max_dim`.
fn downscale_to_fit(
    rgb: Vec<u8>,
    w: usize,
    h: usize,
    max_dim: u32,
) -> Result<(Vec<u8>, usize, usize), PipelineError> {
    let maxd = max_dim as f64;
    let scale = maxd / (w.max(h) as f64);
    let nw = ((w as f64 * scale).round() as usize).clamp(1, w);
    let nh = ((h as f64 * scale).round() as usize).clamp(1, h);
    if nw == w && nh == h {
        return Ok((rgb, w, h));
    }
    let mut out = try_alloc_u8(nw * nh * 3)?;
    out.par_chunks_mut(nw * 3).enumerate().for_each(|(y, row)| {
        let sy = (((y as f32 + 0.5) * h as f32 / nh as f32) - 0.5).clamp(0.0, (h - 1) as f32);
        let y0 = sy.floor() as usize;
        let y1 = (y0 + 1).min(h - 1);
        let fy = sy - y0 as f32;
        for x in 0..nw {
            let sx = (((x as f32 + 0.5) * w as f32 / nw as f32) - 0.5).clamp(0.0, (w - 1) as f32);
            let x0 = sx.floor() as usize;
            let x1 = (x0 + 1).min(w - 1);
            let fx = sx - x0 as f32;
            let i00 = (y0 * w + x0) * 3;
            let i10 = (y0 * w + x1) * 3;
            let i01 = (y1 * w + x0) * 3;
            let i11 = (y1 * w + x1) * 3;
            let o = x * 3;
            for c in 0..3 {
                let top = rgb[i00 + c] as f32 * (1.0 - fx) + rgb[i10 + c] as f32 * fx;
                let bottom = rgb[i01 + c] as f32 * (1.0 - fx) + rgb[i11 + c] as f32 * fx;
                row[o + c] = (top * (1.0 - fy) + bottom * fy).round().clamp(0.0, 255.0) as u8;
            }
        }
    });
    Ok((out, nw, nh))
}

fn encode_jpeg(
    path: &Path,
    rgb: &[u8],
    w: usize,
    h: usize,
    quality: u8,
    exif: Option<&[u8]>,
) -> Result<(), PipelineError> {
    if w > u16::MAX as usize || h > u16::MAX as usize {
        return Err(PipelineError::new("codificar", "imagen demasiado grande para JPEG"));
    }
    let mut encoder = Encoder::new_file(path, quality)
        .map_err(|e| PipelineError::new("io", format!("no se pudo crear el JPEG de salida: {e}")))?;
    encoder.set_sampling_factor(SamplingFactor::R_4_2_0);
    encoder.set_optimized_huffman_tables(false);
    if let Some(exif) = exif {
        encoder
            .add_app_segment(1, exif)
            .map_err(|e| PipelineError::new("codificar", format!("no se pudo conservar el EXIF: {e}")))?;
    }
    encoder
        .encode(rgb, w as u16, h as u16, ColorType::Rgb)
        .map_err(|e| PipelineError::new("codificar", format!("no se pudo codificar el JPEG: {e}")))?;
    Ok(())
}

fn partial_path(output: &Path) -> PathBuf {
    let mut name = output.as_os_str().to_os_string();
    name.push(".parcial");
    PathBuf::from(name)
}

// ------------------------------------------------------------------ métrica de ruido

#[derive(Clone, Copy, Default)]
struct NoiseAcc {
    sums: [u64; 4],
    counts: [u64; 4],
}

impl NoiseAcc {
    fn add(&mut self, other: &NoiseAcc) {
        for i in 0..4 {
            self.sums[i] += other.sums[i];
            self.counts[i] += other.counts[i];
        }
    }
}

/// Estimación del ruido de luminancia: media del valor absoluto del laplaciano de
/// 4 vecinos en píxeles interiores cuya zona 3x3 es lisa (rango local pequeño).
/// Se prueba primero con umbrales estrictos y, si hay pocos píxeles lisos, se
/// amplía el umbral; en el peor caso se usan todos los píxeles interiores.
/// Un valor menor significa menos ruido de alta frecuencia.
pub fn noise_metric(rgb: &[u8], w: usize, h: usize) -> f64 {
    if w < 8 || h < 8 || rgb.len() < w * h * 3 {
        return 0.0;
    }
    let mut luma = vec![0u8; w * h];
    luma.par_chunks_mut(w).enumerate().for_each(|(y, row)| {
        let src = &rgb[y * w * 3..(y + 1) * w * 3];
        for x in 0..w {
            let r = src[x * 3] as u32;
            let g = src[x * 3 + 1] as u32;
            let b = src[x * 3 + 2] as u32;
            row[x] = ((77 * r + 150 * g + 29 * b + 128) >> 8) as u8;
        }
    });

    const THRESHOLDS: [i32; 4] = [10, 24, 64, 255];
    let acc = (1..h - 1)
        .into_par_iter()
        .fold(NoiseAcc::default, |mut acc, y| {
            for x in 1..w - 1 {
                let c = luma[y * w + x] as i32;
                let up = luma[(y - 1) * w + x] as i32;
                let down = luma[(y + 1) * w + x] as i32;
                let left = luma[y * w + x - 1] as i32;
                let right = luma[y * w + x + 1] as i32;
                let ul = luma[(y - 1) * w + x - 1] as i32;
                let ur = luma[(y - 1) * w + x + 1] as i32;
                let dl = luma[(y + 1) * w + x - 1] as i32;
                let dr = luma[(y + 1) * w + x + 1] as i32;
                let mn = c.min(up).min(down).min(left).min(right).min(ul).min(ur).min(dl).min(dr);
                let mx = c.max(up).max(down).max(left).max(right).max(ul).max(ur).max(dl).max(dr);
                let range = mx - mn;
                let lap = (4 * c - up - down - left - right).unsigned_abs() as u64;
                for (k, &threshold) in THRESHOLDS.iter().enumerate() {
                    if range <= threshold {
                        acc.sums[k] += lap;
                        acc.counts[k] += 1;
                    }
                }
            }
            acc
        })
        .reduce(NoiseAcc::default, |mut a, b| {
            a.add(&b);
            a
        });

    let total = ((w - 2) * (h - 2)) as u64;
    for k in 0..3 {
        if acc.counts[k] > 0 && acc.counts[k] * 100 >= total {
            return acc.sums[k] as f64 / acc.counts[k] as f64;
        }
    }
    if acc.counts[3] == 0 {
        0.0
    } else {
        acc.sums[3] as f64 / acc.counts[3] as f64
    }
}

// ------------------------------------------------------------------ etapas

/// Luma en punto fijo 1/16 de nivel (0..4080) a partir de tres componentes 0..255.
#[inline]
fn luma16(r: i32, g: i32, b: i32) -> i32 {
    (77 * r + 150 * g + 29 * b + 8) >> 4
}

/// Suma el fotograma desplazado (muestreo bilineal en `(x + shift_x, y + shift_y)`)
/// al acumulador u16. Los bordes se replican.
fn add_aligned(acc: &mut [u16], frame: &[u8], w: usize, h: usize, shift_x: f32, shift_y: f32) {
    let row_len = w * 3;
    acc.par_chunks_mut(row_len)
        .enumerate()
        .for_each(|(y, out_row)| {
            let sy = y as f32 + shift_y;
            let yf = sy.floor();
            let fy = sy - yf;
            let y0 = (yf as i32).clamp(0, h as i32 - 1) as usize;
            let y1 = ((yf as i32) + 1).clamp(0, h as i32 - 1) as usize;
            let row0 = &frame[y0 * row_len..(y0 + 1) * row_len];
            let row1 = &frame[y1 * row_len..(y1 + 1) * row_len];
            for x in 0..w {
                let sx = x as f32 + shift_x;
                let xf = sx.floor();
                let fx = sx - xf;
                let x0 = (xf as i32).clamp(0, w as i32 - 1) as usize;
                let x1 = ((xf as i32) + 1).clamp(0, w as i32 - 1) as usize;
                let i00 = x0 * 3;
                let i10 = x1 * 3;
                let w00 = (1.0 - fx) * (1.0 - fy);
                let w10 = fx * (1.0 - fy);
                let w01 = (1.0 - fx) * fy;
                let w11 = fx * fy;
                let o = x * 3;
                for c in 0..3 {
                    let v = row0[i00 + c] as f32 * w00
                        + row0[i10 + c] as f32 * w10
                        + row1[i00 + c] as f32 * w01
                        + row1[i10 + c] as f32 * w11;
                    let v = v.round().clamp(0.0, 255.0) as u16;
                    out_row[o + c] = out_row[o + c].saturating_add(v);
                }
            }
        });
}

/// Balance de blancos tipo "mundo gris" suavizado: ganancias limitadas a ±16 %
/// y aplicadas al 65 %, conservando la luminancia media para no alterar la exposición.
fn white_balance(rgb: &mut [u8], w: usize, h: usize) {
    let sums = rgb
        .par_chunks(w * 3)
        .fold(
            || [0u64; 3],
            |mut acc, row| {
                for px in row.chunks_exact(3) {
                    acc[0] += px[0] as u64;
                    acc[1] += px[1] as u64;
                    acc[2] += px[2] as u64;
                }
                acc
            },
        )
        .reduce(
            || [0u64; 3],
            |mut a, b| {
                for c in 0..3 {
                    a[c] += b[c];
                }
                a
            },
        );

    let n = (w * h).max(1) as f64;
    let mean = [sums[0] as f64 / n, sums[1] as f64 / n, sums[2] as f64 / n];
    let gray = (mean[0] + mean[1] + mean[2]) / 3.0;
    if gray < 4.0 {
        return;
    }

    let mut gains = [1.0f32; 3];
    for c in 0..3 {
        let raw = if mean[c] > 1.0 { gray / mean[c] } else { 1.0 };
        let limited = raw.clamp(0.86, 1.16);
        gains[c] = (1.0 + 0.65 * (limited - 1.0)) as f32;
    }
    // Compensar el cambio de luminancia media que introducen las ganancias.
    let lum_before = 0.2126 * mean[0] + 0.7152 * mean[1] + 0.0722 * mean[2];
    let lum_after = 0.2126 * mean[0] * gains[0] as f64
        + 0.7152 * mean[1] * gains[1] as f64
        + 0.0722 * mean[2] * gains[2] as f64;
    if lum_after > 1e-6 {
        let fix = (lum_before / lum_after).clamp(0.9, 1.1) as f32;
        for g in gains.iter_mut() {
            *g *= fix;
        }
    }

    let mut luts = [[0u8; 256]; 3];
    for c in 0..3 {
        for (v, slot) in luts[c].iter_mut().enumerate() {
            *slot = ((v as f32 * gains[c]).round()).clamp(0.0, 255.0) as u8;
        }
    }
    rgb.par_chunks_mut(w * 3).for_each(|row| {
        for px in row.chunks_exact_mut(3) {
            px[0] = luts[0][px[0] as usize];
            px[1] = luts[1][px[1] as usize];
            px[2] = luts[2][px[2] as usize];
        }
    });
}

/// Calcula la media de una caja de radio `r` (bordes replicados) sobre `plane`.
///
/// Al volver, `plane` contiene la media en orden column-major: `plane[x * h + y]`.
/// `temp` es un buffer auxiliar del mismo tamaño que se usa como paso intermedio.
fn box_mean_in_place(plane: &mut [u16], temp: &mut [u16], w: usize, h: usize, r: usize) {
    let r = r.min(w.saturating_sub(1)).min(h.saturating_sub(1));
    let win = (2 * r + 1) as u32;
    let half = win / 2;

    // Pasada horizontal: temp[y*w + x] = media de plane[y, x-r ..= x+r].
    temp.par_chunks_mut(w).enumerate().for_each(|(y, out)| {
        let row = &plane[y * w..(y + 1) * w];
        let mut sum = row[0] as u32 * (r as u32 + 1);
        for x in 1..=r {
            sum += row[x.min(w - 1)] as u32;
        }
        for x in 0..w {
            out[x] = ((sum + half) / win) as u16;
            let remove = row[x.saturating_sub(r)] as u32;
            let add = row[(x + r + 1).min(w - 1)] as u32;
            sum = sum + add - remove;
        }
    });

    // Pasada vertical: plane[x*h + y] = media de temp[y-r ..= y+r, x].
    plane.par_chunks_mut(h).enumerate().for_each(|(x, out)| {
        let mut sum = temp[x] as u32 * (r as u32 + 1);
        for y in 1..=r {
            sum += temp[y.min(h - 1) * w + x] as u32;
        }
        for y in 0..h {
            out[y] = ((sum + half) / win) as u16;
            let remove = temp[y.saturating_sub(r) * w + x] as u32;
            let add = temp[(y + r + 1).min(h - 1) * w + x] as u32;
            sum = sum + add - remove;
        }
    });
}

/// Contraste local: refuerza suavemente la diferencia entre la luminancia de cada
/// píxel y la media de su entorno (radio grande), sin cambiar el tono.
fn local_contrast(rgb: &mut [u8], w: usize, h: usize) -> Result<(), PipelineError> {
    let n = w * h;
    let mut plane = try_alloc_u16(n)?;
    let mut temp = try_alloc_u16(n)?;

    plane
        .par_chunks_mut(w)
        .enumerate()
        .for_each(|(y, row)| {
            let src = &rgb[y * w * 3..(y + 1) * w * 3];
            for x in 0..w {
                row[x] = luma16(src[x * 3] as i32, src[x * 3 + 1] as i32, src[x * 3 + 2] as i32)
                    as u16;
            }
        });

    let r = (w.min(h) / 90).clamp(8, 22);
    box_mean_in_place(&mut plane, &mut temp, w, h, r);
    drop(temp);

    const STRENGTH: f32 = 0.34;
    const MAX_DELTA: f32 = 16.0;
    rgb.par_chunks_mut(w * 3).enumerate().for_each(|(y, row)| {
        for x in 0..w {
            let i = x * 3;
            let (rr, gg, bb) = (row[i] as i32, row[i + 1] as i32, row[i + 2] as i32);
            let luma = luma16(rr, gg, bb);
            let mean = plane[x * h + y] as i32;
            let detail = (luma - mean) as f32 / 16.0;
            let d = (detail * STRENGTH).clamp(-MAX_DELTA, MAX_DELTA).round() as i32;
            if d != 0 {
                row[i] = (rr + d).clamp(0, 255) as u8;
                row[i + 1] = (gg + d).clamp(0, 255) as u8;
                row[i + 2] = (bb + d).clamp(0, 255) as u8;
            }
        }
    });
    Ok(())
}

/// Nitidez suave: unsharp mask de radio 1 sobre la luminancia, con umbral para no
/// amplificar el ruido más fino y con un límite de cambio para que el resultado
/// siga pareciendo natural.
fn sharpen(rgb: &mut [u8], w: usize, h: usize) -> Result<(), PipelineError> {
    let n = w * h;
    let mut plane = try_alloc_u16(n)?;
    let mut temp = try_alloc_u16(n)?;

    plane
        .par_chunks_mut(w)
        .enumerate()
        .for_each(|(y, row)| {
            let src = &rgb[y * w * 3..(y + 1) * w * 3];
            for x in 0..w {
                row[x] = luma16(src[x * 3] as i32, src[x * 3 + 1] as i32, src[x * 3 + 2] as i32)
                    as u16;
            }
        });

    box_mean_in_place(&mut plane, &mut temp, w, h, 1);
    drop(temp);

    const STRENGTH: f32 = 0.55;
    const THRESHOLD: f32 = 1.6;
    const MAX_DELTA: f32 = 11.0;
    rgb.par_chunks_mut(w * 3).enumerate().for_each(|(y, row)| {
        for x in 0..w {
            let i = x * 3;
            let (rr, gg, bb) = (row[i] as i32, row[i + 1] as i32, row[i + 2] as i32);
            let luma = luma16(rr, gg, bb);
            let mean = plane[x * h + y] as i32;
            let detail = (luma - mean) as f32 / 16.0;
            if detail.abs() >= THRESHOLD {
                let d = (detail * STRENGTH).clamp(-MAX_DELTA, MAX_DELTA).round() as i32;
                if d != 0 {
                    row[i] = (rr + d).clamp(0, 255) as u8;
                    row[i + 1] = (gg + d).clamp(0, 255) as u8;
                    row[i + 2] = (bb + d).clamp(0, 255) as u8;
                }
            }
        }
    });
    Ok(())
}

// ------------------------------------------------------------------ entrada pública

/// Procesa una ráfaga. `frames[0]` debe ser el fotograma de referencia (el más nítido).
///
/// Nunca deja una salida a medias: si el procesado falla, `output` no existe.
/// Los errores de memoria se devuelven con código `memoria` para que Kotlin
/// reintente con menos resolución o menos fotogramas.
pub fn process_burst(frames: &[String], output: &Path, options_text: &str) -> Result<Report, PipelineError> {
    // Si el pánico se dispara en algún punto, se convierte en error y se limpia la salida.
    match catch_unwind(AssertUnwindSafe(|| process_burst_inner(frames, output, options_text))) {
        Ok(result) => match result {
            Ok(report) => Ok(report),
            Err(err) => {
                let _ = fs::remove_file(output);
                Err(err)
            }
        },
        Err(_) => {
            let _ = fs::remove_file(output);
            Err(PipelineError::new("interno", "fallo inesperado del procesado"))
        }
    }
}

fn process_burst_inner(frames: &[String], output: &Path, options_text: &str) -> Result<Report, PipelineError> {
    let options = parse_options(options_text);
    let _workers = init_thread_pool();
    let total_start = Instant::now();

    // Nunca debe quedar una salida anterior si este procesado falla.
    let _ = fs::remove_file(output);

    if frames.is_empty() {
        return Err(PipelineError::new("entrada", "la ráfaga está vacía"));
    }

    // 1) Cabecera de la referencia para elegir la reducción DCT y comprobar memoria.
    let ref_path = Path::new(&frames[0]);
    let (ow, oh) = read_jpeg_size(ref_path)?;
    let factor = choose_dct_factor(ow, oh, options.max_dim);
    let rough_w = div_ceil(ow, factor) as usize;
    let rough_h = div_ceil(oh, factor) as usize;
    preflight_memory(rough_w, rough_h)?;

    // 2) Decodificar la referencia.
    let t = Instant::now();
    let decoded_ref = decode_at(ref_path, factor, options.max_dim, true, options.zoom)?;
    let Decoded {
        frame:
            Frame {
                rgb: ref_rgb,
                width: w,
                height: h,
            },
        exif,
    } = decoded_ref;
    if w < 16 || h < 16 {
        return Err(PipelineError::new("entrada", "la imagen es demasiado pequeña para procesarla"));
    }
    let decode_ref_ms = ms(t.elapsed());
    let noise_before = noise_metric(&ref_rgb, w, h);

    // 3) Pirámide de la referencia y acumulador inicializado con ella.
    let mut align_total = Duration::ZERO;
    let mut add_total = Duration::ZERO;
    let mut decode_other_total = Duration::ZERO;

    let t = Instant::now();
    let ref_pyramid = LumaPyramid::from_rgb(&ref_rgb, w, h, BASE_MAX);
    align_total += t.elapsed();

    let n = w * h * 3;
    let mut acc = try_alloc_u16(n)?;
    acc.par_chunks_mut(w * 3)
        .zip(ref_rgb.par_chunks(w * 3))
        .for_each(|(a, r)| {
            for (slot, &v) in a.iter_mut().zip(r.iter()) {
                *slot = v as u16;
            }
        });

    let mut used: usize = 1;
    let mut skipped: usize = 0;

    for path in frames.iter().skip(1) {
        let t = Instant::now();
        let decoded = match decode_at(Path::new(path), factor, options.max_dim, false, options.zoom) {
            Ok(d) => d,
            Err(_) => {
                // Un fotograma corrupto no tira la ráfaga: se descarta y se sigue.
                decode_other_total += t.elapsed();
                skipped += 1;
                continue;
            }
        };
        decode_other_total += t.elapsed();
        let frame = decoded.frame;
        if frame.width != w || frame.height != h {
            skipped += 1;
            continue;
        }

        let t = Instant::now();
        let frame_pyramid = LumaPyramid::from_rgb(&frame.rgb, w, h, BASE_MAX);
        let shift = estimate_translation(&ref_pyramid, &frame_pyramid);
        align_total += t.elapsed();

        // Desplazamientos enormes (más del 6 % del ancho o alto) se consideran fallos
        // de alineación: es mejor descartar el fotograma que emborronar la media.
        let accepted = match shift {
            Some((sx, sy)) if sx.abs() <= w as f32 * 0.06 && sy.abs() <= h as f32 * 0.06 => {
                Some((sx, sy))
            }
            _ => None,
        };
        match accepted {
            Some((sx, sy)) => {
                let t = Instant::now();
                add_aligned(&mut acc, &frame.rgb, w, h, sx, sy);
                add_total += t.elapsed();
                used += 1;
            }
            None => skipped += 1,
        }
    }

    // 4) Promediar: dividir el acumulador entre los fotogramas usados.
    let t = Instant::now();
    let mut rgb = try_alloc_u8(n)?;
    let divisor = used as u32;
    rgb.par_chunks_mut(w * 3)
        .zip(acc.par_chunks(w * 3))
        .for_each(|(out, sum)| {
            for (o, &s) in out.iter_mut().zip(sum.iter()) {
                *o = ((s as u32 + divisor / 2) / divisor).min(255) as u8;
            }
        });
    drop(acc);
    drop(ref_rgb);
    let average_ms = ms(decode_other_total + add_total + t.elapsed());
    let align_ms = ms(align_total);

    // 5) Balance de blancos.
    let t = Instant::now();
    white_balance(&mut rgb, w, h);
    let white_balance_ms = ms(t.elapsed());

    // 6) Contraste local.
    let t = Instant::now();
    local_contrast(&mut rgb, w, h)?;
    let local_contrast_ms = ms(t.elapsed());

    // 7) Nitidez suave.
    let t = Instant::now();
    sharpen(&mut rgb, w, h)?;
    let sharpen_ms = ms(t.elapsed());

    let noise_after = noise_metric(&rgb, w, h);

    // 8) Codificar a un archivo temporal y renombrar solo si todo ha ido bien.
    let t = Instant::now();
    if let Some(parent) = output.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent).map_err(|e| {
                PipelineError::new("io", format!("no se pudo crear la carpeta de salida: {e}"))
            })?;
        }
    }
    let tmp = partial_path(output);
    let _ = fs::remove_file(&tmp);
    if let Err(err) = encode_jpeg(&tmp, &rgb, w, h, options.quality, exif.as_deref()) {
        let _ = fs::remove_file(&tmp);
        return Err(err);
    }
    if let Err(e) = fs::rename(&tmp, output) {
        let _ = fs::remove_file(&tmp);
        return Err(PipelineError::new("io", format!("no se pudo guardar la foto mejorada: {e}")));
    }
    let encode_ms = ms(t.elapsed());
    let output_bytes = fs::metadata(output).map(|m| m.len()).unwrap_or(0);
    let total_ms = ms(total_start.elapsed());

    Ok(Report {
        width: w as u32,
        height: h as u32,
        frames_total: frames.len(),
        frames_used: used,
        frames_skipped: skipped,
        decode_ref_ms,
        align_ms,
        average_ms,
        white_balance_ms,
        local_contrast_ms,
        sharpen_ms,
        encode_ms,
        total_ms,
        noise_before,
        noise_after,
        output_bytes,
    })
}

// ------------------------------------------------------------------ pruebas

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    /// Generador pseudoaleatorio determinista (xorshift32) para que la prueba sea reproducible.
    struct Rng(u32);

    impl Rng {
        fn next_u32(&mut self) -> u32 {
            let mut x = self.0;
            x ^= x << 13;
            x ^= x >> 17;
            x ^= x << 5;
            self.0 = x;
            x
        }

        /// Uniforme en [-1, 1).
        fn signed(&mut self) -> f32 {
            (self.next_u32() as f32 / u32::MAX as f32) * 2.0 - 1.0
        }
    }

    /// Escena sintética con degradados, textura y un objeto naranja.
    fn scene_color(x: f32, y: f32) -> (f32, f32, f32) {
        let dx = x - 300.0;
        let dy = y - 190.0;
        if dx * dx + dy * dy < 68.0 * 68.0 {
            return (210.0, 120.0, 55.0);
        }
        if x > 60.0 && x < 130.0 && y > 230.0 && y < 320.0 {
            return (55.0, 130.0, 170.0);
        }
        let r = 118.0 + 42.0 * (x * 0.031).sin() + 20.0 * (y * 0.013 + 0.7).cos();
        let g = 112.0 + 38.0 * ((x + y) * 0.021).sin() + 18.0 * (y * 0.027).cos();
        let b = 104.0 + 34.0 * ((x - y) * 0.017 + 1.1).cos() + 16.0 * (x * 0.011).sin();
        (r, g, b)
    }

    /// Crea un JPEG de prueba: escena desplazada `(shift_x, shift_y)` más ruido uniforme.
    fn make_noisy_jpeg(
        path: &Path,
        w: usize,
        h: usize,
        shift_x: f32,
        shift_y: f32,
        noise_amp: f32,
        seed: u32,
    ) {
        let mut rng = Rng(seed);
        let mut rgb = vec![0u8; w * h * 3];
        for y in 0..h {
            for x in 0..w {
                let (r, g, b) = scene_color(x as f32 - shift_x, y as f32 - shift_y);
                let i = (y * w + x) * 3;
                let nr = rng.signed() * noise_amp;
                let ng = rng.signed() * noise_amp;
                let nb = rng.signed() * noise_amp;
                rgb[i] = (r + nr).round().clamp(0.0, 255.0) as u8;
                rgb[i + 1] = (g + ng).round().clamp(0.0, 255.0) as u8;
                rgb[i + 2] = (b + nb).round().clamp(0.0, 255.0) as u8;
            }
        }
        let mut encoder = Encoder::new_file(path, 95).expect("crear JPEG de prueba");
        encoder.set_sampling_factor(SamplingFactor::R_4_2_0);
        encoder
            .encode(&rgb, w as u16, h as u16, ColorType::Rgb)
            .expect("codificar JPEG de prueba");
    }

    fn decode_rgb_file(path: &Path) -> (Vec<u8>, usize, usize) {
        let file = File::open(path).expect("abrir JPEG");
        let mut decoder = Decoder::new(BufReader::new(file));
        let pixels = decoder.decode().expect("decodificar JPEG");
        let info = decoder.info().expect("info JPEG");
        assert_eq!(info.pixel_format, PixelFormat::RGB24);
        (pixels, info.width as usize, info.height as usize)
    }

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("{}-{}", name, std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).expect("crear carpeta temporal");
        dir
    }

    #[test]
    fn options_are_parsed_and_clamped() {
        let o = parse_options("max_dim=2048;quality=92;zoom=2.5");
        assert_eq!(o.max_dim, 2048);
        assert_eq!(o.quality, 92);
        assert!((o.zoom - 2.5).abs() < 1e-6);
        let o = parse_options("max_dim=10;quality=200;zoom=99");
        assert_eq!(o.max_dim, 256);
        assert_eq!(o.quality, 98);
        assert_eq!(o.zoom, 8.0);
        let o = parse_options("zoom=0.2");
        assert_eq!(o.zoom, 1.0);
        let o = parse_options("");
        assert_eq!(o.max_dim, DEFAULT_MAX_DIM);
        assert_eq!(o.quality, DEFAULT_QUALITY);
        assert_eq!(o.zoom, 1.0);
    }

    #[test]
    fn pipeline_reduces_noise_and_changes_output() {
        let dir = temp_dir("nitid-prueba-ruido");
        let (w, h) = (480usize, 360usize);
        let shifts: [(f32, f32); 8] = [
            (0.0, 0.0),
            (2.4, -1.7),
            (-3.1, 2.2),
            (1.2, 3.4),
            (-2.6, -2.9),
            (3.8, 0.9),
            (-1.5, 0.6),
            (0.4, -3.6),
        ];
        let mut paths = Vec::new();
        for (i, (sx, sy)) in shifts.iter().enumerate() {
            let path = dir.join(format!("frame_{i}.jpg"));
            make_noisy_jpeg(&path, w, h, *sx, *sy, 30.0, 0x1234_5678u32.wrapping_add(i as u32 * 7919));
            paths.push(path.to_string_lossy().to_string());
        }

        let output = dir.join("mejorada.jpg");
        let report = process_burst(&paths, &output, "max_dim=2048;quality=92")
            .expect("el procesado debería terminar bien");
        println!("informe: {}", report.to_text().replace('\n', " "));

        assert_eq!(report.frames_total, shifts.len());
        assert!(
            report.frames_used >= shifts.len() - 1,
            "se esperaban casi todos los fotogramas alineados, usados={} saltados={}",
            report.frames_used,
            report.frames_skipped
        );
        assert_eq!((report.width, report.height), (w as u32, h as u32));
        assert!(output.exists(), "debe existir la foto mejorada");
        assert_eq!(report.output_bytes, fs::metadata(&output).unwrap().len());
        assert!(report.total_ms > 0.0);
        assert!(report.decode_ref_ms >= 0.0 && report.encode_ms > 0.0);

        let (out_rgb, ow, oh) = decode_rgb_file(&output);
        let (ref_rgb, rw, rh) = decode_rgb_file(Path::new(&paths[0]));
        assert_eq!((ow, oh), (rw, rh));

        // 1) La salida es distinta de la original, tanto en bytes como en píxeles.
        let bytes_in = fs::read(&paths[0]).unwrap();
        let bytes_out = fs::read(&output).unwrap();
        assert_ne!(bytes_in, bytes_out, "el JPEG mejorado no puede ser idéntico al original");
        assert_ne!(out_rgb, ref_rgb, "los píxeles mejorados deben cambiar respecto al original");
        let diff: u64 = out_rgb
            .iter()
            .zip(ref_rgb.iter())
            .map(|(&a, &b)| (a as i32 - b as i32).unsigned_abs() as u64)
            .sum();
        let mean_diff = diff as f64 / out_rgb.len() as f64;
        assert!(mean_diff > 0.3, "diferencia media demasiado pequeña: {mean_diff:.3}");

        // 2) La salida tiene menos ruido que la original.
        let noise_in = noise_metric(&ref_rgb, rw, rh);
        let noise_out = noise_metric(&out_rgb, ow, oh);
        println!("ruido: original={noise_in:.3} mejorada={noise_out:.3} (informe: antes={:.3} después={:.3})", report.noise_before, report.noise_after);
        assert!(
            noise_out < noise_in * 0.85,
            "la mejorada debería tener bastante menos ruido: original={noise_in:.3} mejorada={noise_out:.3}"
        );
        assert!(
            report.noise_after < report.noise_before * 0.85,
            "métrica interna: antes={:.3} después={:.3}",
            report.noise_before,
            report.noise_after
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn failure_removes_stale_output_and_never_writes_a_new_one() {
        let dir = temp_dir("nitid-prueba-fallo");
        let output = dir.join("mejorada.jpg");
        fs::write(&output, b"salida vieja que no debe quedar").unwrap();

        let missing = vec![dir.join("no_existe.jpg").to_string_lossy().to_string()];
        let err = process_burst(&missing, &output, "max_dim=2048;quality=92")
            .expect_err("una referencia inexistente debe fallar");
        assert_eq!(err.code, "io");
        assert!(!output.exists(), "si el procesado falla no debe quedar ninguna salida");
        assert!(!partial_path(&output).exists(), "tampoco debe quedar el archivo temporal");

        // Ráfaga vacía: error de entrada y ninguna salida.
        let output2 = dir.join("mejorada2.jpg");
        let err2 = process_burst(&[], &output2, "").expect_err("una ráfaga vacía debe fallar");
        assert_eq!(err2.code, "entrada");
        assert!(!output2.exists());

        // Referencia que no es un JPEG: error de decodificación y ninguna salida.
        let bogus = dir.join("falso.jpg");
        let mut f = File::create(&bogus).unwrap();
        f.write_all(b"esto no es un jpeg").unwrap();
        drop(f);
        let output3 = dir.join("mejorada3.jpg");
        let frames = vec![bogus.to_string_lossy().to_string()];
        let err3 = process_burst(&frames, &output3, "").expect_err("un archivo que no es JPEG debe fallar");
        assert_eq!(err3.code, "decodificar");
        assert!(!output3.exists());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn zoom_crops_center_and_changes_output_size() {
        let dir = temp_dir("nitid-prueba-zoom");
        let (w, h) = (480usize, 360usize);
        let a = dir.join("frame_0.jpg");
        let b = dir.join("frame_1.jpg");
        make_noisy_jpeg(&a, w, h, 0.0, 0.0, 8.0, 101);
        make_noisy_jpeg(&b, w, h, 1.0, -0.5, 8.0, 202);
        let frames = vec![
            a.to_string_lossy().to_string(),
            b.to_string_lossy().to_string(),
        ];
        let output = dir.join("zoom.jpg");
        let report = process_burst(&frames, &output, "max_dim=2048;quality=92;zoom=2.0")
            .expect("el procesado con zoom debe terminar bien");
        assert_eq!((report.width, report.height), ((w / 2) as u32, (h / 2) as u32));
        let (_, ow, oh) = decode_rgb_file(&output);
        assert_eq!((ow, oh), (w / 2, h / 2));
        assert_eq!(report.output_bytes, fs::metadata(&output).unwrap().len());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn corrupt_extra_frame_is_skipped_not_fatal() {
        let dir = temp_dir("nitid-prueba-corrupto");
        let (w, h) = (320usize, 240usize);
        let good0 = dir.join("frame_0.jpg");
        let good1 = dir.join("frame_1.jpg");
        make_noisy_jpeg(&good0, w, h, 0.0, 0.0, 12.0, 11);
        make_noisy_jpeg(&good1, w, h, 1.5, -1.0, 12.0, 22);
        let corrupt = dir.join("frame_2.jpg");
        fs::write(&corrupt, b"basura").unwrap();

        let frames = vec![
            good0.to_string_lossy().to_string(),
            corrupt.to_string_lossy().to_string(),
            good1.to_string_lossy().to_string(),
        ];
        let output = dir.join("mejorada.jpg");
        let report = process_burst(&frames, &output, "max_dim=2048;quality=92")
            .expect("un fotograma corrupto no debe impedir la mejora");
        assert_eq!(report.frames_total, 3);
        assert_eq!(report.frames_used, 2);
        assert_eq!(report.frames_skipped, 1);
        assert!(output.exists());

        let _ = fs::remove_dir_all(&dir);
    }
}
