"""Genera los iconos de Nitid a partir de branding/nitid-logo.png.

- Extrae el simbolo del logo (anillo turquesa + destello) con fondo transparente.
- Genera la capa foreground del icono adaptativo en todas las densidades (mdpi..xxxhdpi),
  con el simbolo centrado y dentro de la zona segura de 66 dp para que ningun recorte
  lo corte (circulo, cuadrado redondeado, etc.).
- Genera la capa monocroma (iconos tematicos de Android 13+) y el simbolo suelto para la bienvenida.

Uso: python branding/make_icons.py   (desde la raiz del proyecto)
"""
from pathlib import Path
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
BRANDING = ROOT / "branding"
RES = ROOT / "app" / "src" / "main" / "res"
LOGO = BRANDING / "nitid-logo.png"

BG = (12, 15, 19)          # color de fondo muestreado del logo
TURQUOISE = (61, 223, 214)  # color del anillo
WHITE = (251, 251, 251)     # color del destello

DENSITIES = {"mdpi": 1.0, "hdpi": 1.5, "xhdpi": 2.0, "xxhdpi": 3.0, "xxxhdpi": 4.0}
SAFE_RADIUS_DP = 33.0       # radio de la zona segura del icono adaptativo (66 dp de diametro)
USE_FRACTION = 0.92         # margen extra para que ningun recorte toque el simbolo


def extract_symbol(img: Image.Image) -> Image.Image:
    """Convierte el logo (fondo oscuro) en RGBA con el simbolo limpio y fondo transparente."""
    rgb = img.convert("RGB")
    w, h = rgb.size
    src = rgb.load()
    out = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    dst = out.load()
    bg_g = BG[1]
    d_t = TURQUOISE[1] - bg_g
    d_w = WHITE[1] - bg_g
    for y in range(h):
        for x in range(w):
            r, g, b = src[x, y]
            dg = g - bg_g
            if dg <= 6:
                continue
            ratio_r = (r - BG[0]) / dg
            if ratio_r < 0.45:
                color = TURQUOISE
                a = dg / d_t
            else:
                color = WHITE
                a = dg / d_w
            a = max(0.0, min(1.0, a))
            dst[x, y] = (color[0], color[1], color[2], int(round(a * 255)))
    return out


def content_metrics(alpha_img: Image.Image):
    w, h = alpha_img.size
    px = alpha_img.load()
    minx, miny, maxx, maxy = w, h, -1, -1
    for y in range(h):
        for x in range(w):
            if px[x, y][3] > 40:
                if x < minx: minx = x
                if y < miny: miny = y
                if x > maxx: maxx = x
                if y > maxy: maxy = y
    cx, cy = (minx + maxx) / 2.0, (miny + maxy) / 2.0
    maxr = 0.0
    for y in range(miny, maxy + 1):
        for x in range(minx, maxx + 1):
            if px[x, y][3] > 40:
                r = ((x - cx) ** 2 + (y - cy) ** 2) ** 0.5
                if r > maxr:
                    maxr = r
    return cx, cy, maxr


def place_symbol(symbol: Image.Image, cx: float, cy: float, maxr: float, canvas_px: int, radius_dp: float) -> Image.Image:
    """Coloca el simbolo centrado en un lienzo cuadrado de canvas_px, con radio maximo radius_dp."""
    density = canvas_px / 108.0
    allowed_px = radius_dp * density
    k = allowed_px / maxr
    new_size = (max(1, round(symbol.width * k)), max(1, round(symbol.height * k)))
    resized = symbol.resize(new_size, Image.LANCZOS)
    canvas = Image.new("RGBA", (canvas_px, canvas_px), (0, 0, 0, 0))
    ox = round(canvas_px / 2.0 - cx * k)
    oy = round(canvas_px / 2.0 - cy * k)
    canvas.alpha_composite(resized, (ox, oy))
    return canvas


def mono_from(canvas: Image.Image) -> Image.Image:
    r, g, b, a = canvas.split()
    white = Image.new("L", canvas.size, 255)
    return Image.merge("RGBA", (white, white, white, a))


def main():
    logo = Image.open(LOGO)
    symbol = extract_symbol(logo)
    cx, cy, maxr = content_metrics(symbol)
    print(f"simbolo: centro=({cx:.1f},{cy:.1f}) radio_max={maxr:.1f}px")

    safe_radius = SAFE_RADIUS_DP * USE_FRACTION
    for name, density in DENSITIES.items():
        canvas_px = round(108 * density)
        folder = RES / f"mipmap-{name}"
        folder.mkdir(parents=True, exist_ok=True)
        fg = place_symbol(symbol, cx, cy, maxr, canvas_px, safe_radius)
        fg.save(folder / "ic_launcher_foreground.png", optimize=True)
        mono_from(fg).save(folder / "ic_launcher_monochrome.png", optimize=True)
        print(f"  {folder.name}: foreground {canvas_px}x{canvas_px}")

    # Simbolo suelto (fondo transparente) para la bienvenida.
    nodpi = RES / "drawable-nodpi"
    nodpi.mkdir(parents=True, exist_ok=True)
    side = round(2 * maxr * 1.12)
    crop = symbol.crop((round(cx - side / 2), round(cy - side / 2), round(cx + side / 2), round(cy + side / 2)))
    crop = crop.resize((512, 512), Image.LANCZOS)
    crop.save(nodpi / "ic_logo_symbol.png", optimize=True)
    print("  drawable-nodpi/ic_logo_symbol.png 512x512")

    # Vista previa para revisar el recorte con mascara circular y cuadrada redondeada.
    preview = Image.new("RGBA", (432 * 3, 432), BG + (255,))
    fg = Image.open(RES / "mipmap-xxxhdpi" / "ic_launcher_foreground.png").convert("RGBA")
    base = Image.new("RGBA", (432, 432), BG + (255,))
    base.alpha_composite(fg)
    preview.alpha_composite(base, (0, 0))
    # mascara circular (peor caso: icono circular)
    from PIL import ImageDraw
    circle = Image.new("L", (432, 432), 0)
    ImageDraw.Draw(circle).ellipse((0, 0, 431, 431), fill=255)
    base2 = base.copy()
    preview.paste(base2, (432, 0), circle)
    # mascara cuadrado redondeado (launcher tipico)
    rounded = Image.new("L", (432, 432), 0)
    ImageDraw.Draw(rounded).rounded_rectangle((0, 0, 431, 431), radius=96, fill=255)
    preview.paste(base.copy(), (864, 0), rounded)
    out = Path(__file__).resolve().parent / "preview_iconos.png"
    preview.save(out, optimize=True)
    print("vista previa:", out)


if __name__ == "__main__":
    main()
