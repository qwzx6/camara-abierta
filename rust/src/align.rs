//! Alineación de los fotogramas de la ráfaga respecto al de referencia.
//!
//! Se estima un desplazamiento (traslación) con una pirámide de luminancia:
//! búsqueda exhaustiva en el nivel más grueso y refinamiento en los niveles
//! siguientes, terminando con interpolación parabólica de precisión subpíxel.
//! No corrige rotación ni cambio de perspectiva: en una ráfaga corta a pulso
//! el movimiento dominante es la traslación.

use rayon::prelude::*;

/// Ancho máximo del nivel base de la pirámide (en píxeles).
pub const BASE_MAX: usize = 768;
/// Radio de búsqueda (en píxeles del nivel) en el nivel más grueso.
const COARSE_SEARCH: i32 = 6;
/// Radio de refinamiento en cada nivel más fino.
const REFINE_SEARCH: i32 = 2;
/// Margen que se descarta en los bordes al comparar dos niveles.
const SAD_MARGIN: i32 = 1;

#[derive(Clone)]
pub struct LumaLevel {
    pub w: usize,
    pub h: usize,
    pub data: Vec<u8>,
}

pub struct LumaPyramid {
    /// Cuántos píxeles de la imagen original representa cada píxel del nivel base.
    pub step: usize,
    /// `levels[0]` es el nivel base (más grande) y el último es el más grueso.
    pub levels: Vec<LumaLevel>,
}

impl LumaPyramid {
    /// Construye la pirámide a partir de una imagen RGB (3 bytes por píxel).
    /// El nivel base promedia bloques de `step x step` píxeles; los siguientes
    /// niveles promedian bloques de 2x2 del nivel anterior.
    pub fn from_rgb(rgb: &[u8], w: usize, h: usize, max_base: usize) -> LumaPyramid {
        let step = ((w.max(h) + max_base - 1) / max_base).max(1);
        let bw = (w / step).max(1);
        let bh = (h / step).max(1);

        let mut base = vec![0u8; bw * bh];
        base.par_chunks_mut(bw).enumerate().for_each(|(by, row)| {
            let y0 = by * step;
            let y1 = (y0 + step).min(h);
            for bx in 0..bw {
                let x0 = bx * step;
                let x1 = (x0 + step).min(w);
                let mut sr: u32 = 0;
                let mut sg: u32 = 0;
                let mut sb: u32 = 0;
                let mut count: u32 = 0;
                for y in y0..y1 {
                    let mut idx = (y * w + x0) * 3;
                    for _ in x0..x1 {
                        sr += rgb[idx] as u32;
                        sg += rgb[idx + 1] as u32;
                        sb += rgb[idx + 2] as u32;
                        idx += 3;
                        count += 1;
                    }
                }
                if count == 0 {
                    row[bx] = 0;
                } else {
                    // Luma BT.601 aproximada, redondeada.
                    let luma = (77 * sr + 150 * sg + 29 * sb + 128 * count) / (256 * count);
                    row[bx] = luma.min(255) as u8;
                }
            }
        });

        let mut levels = vec![LumaLevel {
            w: bw,
            h: bh,
            data: base,
        }];

        while levels.len() < 8 {
            let (pw, ph) = {
                let last = levels.last().unwrap();
                (last.w, last.h)
            };
            if pw < 64 || ph < 64 {
                break;
            }
            let nw = pw / 2;
            let nh = ph / 2;
            if nw < 16 || nh < 16 {
                break;
            }
            let prev = &levels.last().unwrap().data;
            let mut next = vec![0u8; nw * nh];
            for y in 0..nh {
                let r0 = 2 * y * pw;
                let r1 = (2 * y + 1) * pw;
                for x in 0..nw {
                    let c0 = 2 * x;
                    let c1 = c0 + 1;
                    let sum = prev[r0 + c0] as u32
                        + prev[r0 + c1] as u32
                        + prev[r1 + c0] as u32
                        + prev[r1 + c1] as u32;
                    next[y * nw + x] = ((sum + 2) / 4) as u8;
                }
            }
            levels.push(LumaLevel {
                w: nw,
                h: nh,
                data: next,
            });
        }

        LumaPyramid { step, levels }
    }
}

/// Suma de diferencias absolutas medias entre `a(x, y)` y `b(x + dx, y + dy)`
/// en la zona de solape, sin contar un margen en los bordes.
fn sad(a: &LumaLevel, b: &LumaLevel, dx: i32, dy: i32) -> Option<f64> {
    if a.w != b.w || a.h != b.h {
        return None;
    }
    let w = a.w as i32;
    let h = a.h as i32;
    let x0 = 0.max(-dx) + SAD_MARGIN;
    let x1 = w.min(w - dx) - SAD_MARGIN;
    let y0 = 0.max(-dy) + SAD_MARGIN;
    let y1 = h.min(h - dy) - SAD_MARGIN;
    if x1 - x0 < 4 || y1 - y0 < 4 {
        return None;
    }
    let mut sum: u64 = 0;
    let mut count: u64 = 0;
    for y in y0..y1 {
        let a_row = &a.data[y as usize * a.w..(y as usize + 1) * a.w];
        let b_row = &b.data[(y + dy) as usize * b.w..((y + dy) as usize + 1) * b.w];
        for x in x0..x1 {
            let d = a_row[x as usize] as i32 - b_row[(x + dx) as usize] as i32;
            sum += d.unsigned_abs() as u64;
            count += 1;
        }
    }
    if count == 0 {
        None
    } else {
        Some(sum as f64 / count as f64)
    }
}

/// Desplazamiento fraccionario dentro de un píxel a partir del coste del mínimo
/// y de sus dos vecinos.
fn parabolic(c_minus: f64, c0: f64, c_plus: f64) -> f32 {
    let denom = c_minus - 2.0 * c0 + c_plus;
    if denom > 1e-9 {
        ((0.5 * (c_minus - c_plus) / denom).clamp(-0.5, 0.5)) as f32
    } else {
        0.0
    }
}

fn best_in_window(a: &LumaLevel, b: &LumaLevel, cx: i32, cy: i32, radius: i32) -> Option<((i32, i32), f64)> {
    let mut best: Option<((i32, i32), f64)> = None;
    for dy in -radius..=radius {
        for dx in -radius..=radius {
            let nx = cx + dx;
            let ny = cy + dy;
            if let Some(cost) = sad(a, b, nx, ny) {
                if best.map_or(true, |(_, bc)| cost < bc) {
                    best = Some(((nx, ny), cost));
                }
            }
        }
    }
    best
}

/// Estima cuánto hay que desplazar `frame` para que coincida con `reference`.
///
/// Devuelve `(dx, dy)` en píxeles de la imagen original: el contenido que en la
/// referencia está en `(x, y)` aparece en el fotograma en `(x + dx, y + dy)`.
/// Por tanto, para promediar hay que muestrear el fotograma en `(x + dx, y + dy)`.
/// Devuelve `None` si no hay suficiente solape o las pirámides no encajan.
pub fn estimate_translation(reference: &LumaPyramid, frame: &LumaPyramid) -> Option<(f32, f32)> {
    if reference.levels.is_empty() || reference.levels.len() != frame.levels.len() {
        return None;
    }
    let base_r = &reference.levels[0];
    let base_f = &frame.levels[0];
    if base_r.w != base_f.w || base_r.h != base_f.h {
        return None;
    }
    let top = reference.levels.len() - 1;

    let (mut ix, mut iy) = {
        let (best, _) = best_in_window(
            &reference.levels[top],
            &frame.levels[top],
            0,
            0,
            COARSE_SEARCH,
        )?;
        best
    };

    // De grueso a fino. En cada nivel se parte del doble de la posición anterior.
    // Si la imagen es tan pequeña que solo hay un nivel, se usa directamente el resultado grueso.
    let mut fine = (ix, iy);
    for level in (0..top).rev() {
        let px = ix * 2;
        let py = iy * 2;
        let (best, _) = best_in_window(
            &reference.levels[level],
            &frame.levels[level],
            px,
            py,
            REFINE_SEARCH,
        )?;
        ix = best.0;
        iy = best.1;
        fine = best;
    }

    // Precisión subpíxel en el nivel base.
    let r = &reference.levels[0];
    let f = &frame.levels[0];
    let c0 = sad(r, f, fine.0, fine.1)?;
    let cxm = sad(r, f, fine.0 - 1, fine.1).unwrap_or(c0);
    let cxp = sad(r, f, fine.0 + 1, fine.1).unwrap_or(c0);
    let cym = sad(r, f, fine.0, fine.1 - 1).unwrap_or(c0);
    let cyp = sad(r, f, fine.0, fine.1 + 1).unwrap_or(c0);
    let dx = fine.0 as f32 + parabolic(cxm, c0, cxp);
    let dy = fine.1 as f32 + parabolic(cym, c0, cyp);
    let step = reference.step as f32;
    Some((dx * step, dy * step))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Imagen sintética con textura suave; el fotograma creado con `(shift_x, shift_y)`
    /// es la escena desplazada ese número de píxeles.
    fn make_rgb(w: usize, h: usize, shift_x: f32, shift_y: f32) -> Vec<u8> {
        let mut rgb = vec![0u8; w * h * 3];
        for y in 0..h {
            for x in 0..w {
                let fx = x as f32 - shift_x;
                let fy = y as f32 - shift_y;
                let r = 122.0
                    + 45.0 * (0.13 * fx + 0.17 * fy).sin()
                    + 25.0 * (0.21 * fy - 0.05 * fx).cos();
                let g = 112.0
                    + 40.0 * (0.19 * fx - 0.11 * fy + 0.8).sin()
                    + 30.0 * (0.07 * fx + 0.23 * fy).cos();
                let b = 104.0 + 35.0 * (0.09 * fx + 0.2 * fy + 2.0).cos();
                let i = (y * w + x) * 3;
                rgb[i] = r.round().clamp(0.0, 255.0) as u8;
                rgb[i + 1] = g.round().clamp(0.0, 255.0) as u8;
                rgb[i + 2] = b.round().clamp(0.0, 255.0) as u8;
            }
        }
        rgb
    }

    #[test]
    fn translation_is_recovered_with_subpixel_precision() {
        let (w, h) = (320usize, 240usize);
        let reference = LumaPyramid::from_rgb(&make_rgb(w, h, 0.0, 0.0), w, h, 768);
        let frame = LumaPyramid::from_rgb(&make_rgb(w, h, 7.25, -4.6), w, h, 768);
        let (dx, dy) = estimate_translation(&reference, &frame).expect("debería estimar el desplazamiento");
        println!("desplazamiento estimado: dx={dx:.3} dy={dy:.3} (esperado 7.25, -4.6)");
        assert!((dx - 7.25).abs() < 0.8, "dx={dx} esperado 7.25");
        assert!((dy + 4.6).abs() < 0.8, "dy={dy} esperado -4.6");
    }

    #[test]
    fn identical_frames_have_no_shift() {
        let (w, h) = (320usize, 240usize);
        let rgb = make_rgb(w, h, 0.0, 0.0);
        let reference = LumaPyramid::from_rgb(&rgb, w, h, 768);
        let frame = LumaPyramid::from_rgb(&rgb, w, h, 768);
        let (dx, dy) = estimate_translation(&reference, &frame).expect("debería estimar 0");
        assert!(dx.abs() < 0.05 && dy.abs() < 0.05, "dx={dx} dy={dy}");
    }
}
