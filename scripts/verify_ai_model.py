#!/usr/bin/env python3
"""Verifica el modelo de IA local que se incluye en el APK.

- Comprueba el SHA-256 del archivo (debe ser exactamente el modelo auditado).
- Carga el modelo con LiteRT (ai-edge-litert) y comprueba entrada/salida [1,512,512,3].
- Reproduce el mismo algoritmo adaptativo que AiEnhancer.kt sobre imagenes sinteticas
  oscuras, normales y claras, y exige un cambio visible y razonable en todas.
"""
import hashlib
import pathlib
import sys

import numpy as np
from PIL import Image
from ai_edge_litert.interpreter import Interpreter

ROOT = pathlib.Path(__file__).resolve().parent.parent
MODEL = ROOT / "app" / "src" / "main" / "assets" / "models" / "zerodce_512.tflite"
EXPECTED_SHA256 = "5DF29EA762D9A287C80D83365D55F32B6435738F04DE1FEF2E17510990AE63D1"
SIZE = 512


def smoothstep(edge0, edge1, x):
    t = np.clip((x - edge0) / (edge1 - edge0), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def make_scene(kind):
    w, h = 640, 480
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    base = 0.10 + 0.15 * xx / w + 0.05 * yy / h
    scene = np.stack([base * 0.9, base * 0.95, base * 1.1], axis=-1)
    scene[100:300, 150:400] = [0.05, 0.07, 0.08]
    scene[320:420, 100:200] = [0.25, 0.18, 0.08]
    scene[60:160, 430:590] = [0.22, 0.20, 0.18]
    if kind == "oscura":
        scale = 1.0
    elif kind == "normal":
        scale = 2.2
    else:
        scale = 4.0
    img = np.clip(scene * scale, 0.0, 1.0)
    rng = np.random.default_rng(1234)
    img = np.clip(img + rng.normal(0.0, 0.012, img.shape), 0.0, 1.0)
    return (img * 255.0 + 0.5).astype(np.uint8)


def luma_of(rgb):
    return 0.2126 * rgb[..., 0] + 0.7152 * rgb[..., 1] + 0.0722 * rgb[..., 2]


def enhance(interpreter, image_u8):
    h, w = image_u8.shape[:2]
    small = Image.fromarray(image_u8, "RGB").resize((SIZE, SIZE), Image.BILINEAR)
    small_u8 = np.asarray(small, dtype=np.uint8)
    small_f = small_u8.astype(np.float32) / 255.0
    inp = small_f[None, ...].astype(np.float32)
    interpreter.set_tensor(interpreter.get_input_details()[0]["index"], inp)
    interpreter.invoke()
    ai = interpreter.get_tensor(interpreter.get_output_details()[0]["index"])[0]
    ai = np.clip(ai, 0.0, 1.0)

    mean_luma = float(luma_of(small_f).mean() * 255.0)
    if mean_luma <= 85.0:
        weight = 1.0
    elif mean_luma <= 165.0:
        weight = 1.0 - (mean_luma - 85.0) / 80.0 * 0.45
    else:
        weight = max(0.55 - (mean_luma - 165.0) / 90.0 * 0.25, 0.30)

    highlight = smoothstep(0.72, 0.98, luma_of(small_f))
    local_w = (weight * (1.0 - 0.65 * highlight))[..., None]
    delta = np.clip(local_w * (ai - small_f), -1.0, 1.0)
    enc = np.clip(np.rint((delta * 0.5 + 0.5) * 255.0), 0, 255).astype(np.uint8)
    delta_up = np.asarray(Image.fromarray(enc, "RGB").resize((w, h), Image.BILINEAR), dtype=np.float32)
    dr = (delta_up - 127.5) * 2.0
    out = np.clip(image_u8.astype(np.float32) + dr, 0.0, 255.0)
    return out, mean_luma, weight, ai


def main():
    if not MODEL.exists():
        print(f"ERROR: falta el modelo {MODEL}", file=sys.stderr)
        return 1
    digest = hashlib.sha256(MODEL.read_bytes()).hexdigest().upper()
    if digest != EXPECTED_SHA256:
        print(f"ERROR: SHA-256 del modelo no coincide: {digest}", file=sys.stderr)
        return 1
    print(f"Modelo OK: {MODEL.relative_to(ROOT)} ({MODEL.stat().st_size} bytes) SHA-256 {digest}")

    interpreter = Interpreter(model_path=str(MODEL))
    interpreter.allocate_tensors()
    inp = interpreter.get_input_details()[0]
    out = interpreter.get_output_details()[0]
    print("Entrada:", inp["shape"].tolist(), inp["dtype"].__name__)
    print("Salida:", out["shape"].tolist(), out["dtype"].__name__)
    expected_shape = [1, SIZE, SIZE, 3]
    if inp["shape"].tolist() != expected_shape or out["shape"].tolist() != expected_shape:
        print("ERROR: forma del modelo inesperada", file=sys.stderr)
        return 1
    if inp["dtype"] != np.float32 or out["dtype"] != np.float32:
        print("ERROR: el modelo debe usar float32", file=sys.stderr)
        return 1

    checks = []
    for kind in ("oscura", "normal", "clara"):
        src = make_scene(kind)
        result_f, mean_luma, weight, _ = enhance(interpreter, src)
        result_u8 = np.clip(np.rint(result_f), 0, 255).astype(np.uint8)
        before = luma_of(src.astype(np.float32)).mean()
        after = luma_of(result_u8.astype(np.float32)).mean()
        diff = float(np.abs(result_u8.astype(np.float32) - src.astype(np.float32)).mean())
        clipped_before = float((src.min(axis=-1) >= 250).mean())
        clipped_after = float((result_u8.min(axis=-1) >= 250).mean())
        print(
            f"{kind}: luma {mean_luma:.1f} (peso {weight:.2f}) -> {after:.1f}, "
            f"cambio medio {diff:.2f}, saturados {clipped_before*100:.1f}% -> {clipped_after*100:.1f}%"
        )
        checks.append((kind, before, after, diff, clipped_before, clipped_after, result_u8))

    oscura, normal, clara = checks
    errors = []
    if not (oscura[2] > oscura[1] + 18.0 and oscura[3] > 14.0):
        errors.append("la imagen oscura apenas cambia o no se ilumina")
    if not (oscura[1] < 75.0):
        errors.append("la escena oscura de prueba no es oscura")
    if not (oscura[2] < 235.0):
        errors.append("la imagen oscura queda sobreexpuesta")
    if not (normal[3] > 8.0 and normal[2] > normal[1] + 5.0):
        errors.append("la imagen normal no mejora de forma visible")
    if not (clara[3] > 3.0 and clara[2] > clara[1] + 1.0):
        errors.append("la imagen clara no cambia de forma visible")
    if not (clara[2] < 235.0):
        errors.append("la imagen clara queda sobreexpuesta")
    if clara[5] > clara[4] + 0.05:
        errors.append("la proteccion de altas luces no evita saturar la imagen clara")
    if errors:
        for e in errors:
            print("ERROR:", e, file=sys.stderr)
        return 1
    print("OK: el modelo de IA local funciona y produce un cambio visible en imagenes oscuras, normales y claras.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
