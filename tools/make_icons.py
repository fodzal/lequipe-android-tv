"""Génère la bannière TV (320x180) et l'icône de lancement de l'app.

Usage : python tools/make_icons.py app/src/main/res
Logo : tools/assets/lequipe_wordmark.png (Wikimedia Commons, « L'Équipe wordmark.svg »).
"""
import sys
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

res = Path(sys.argv[1])
RED, WHITE, DARK, YELLOW = (226, 35, 26), (255, 255, 255), (14, 14, 16), (255, 210, 0)
WORDMARK = Image.open(Path(__file__).parent / "assets" / "lequipe_wordmark.png").convert("RGBA")
SS = 4  # suréchantillonnage pour des bords nets


def font(size):
    for name in ("arialbd.ttf", "segoeuib.ttf", "DejaVuSans-Bold.ttf"):
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            pass
    return ImageFont.load_default()


def wordmark(width, color=WHITE):
    """Logo recoloré (on garde seulement sa forme) à la largeur demandée."""
    alpha = WORDMARK.getchannel("A")
    h = round(width * WORDMARK.height / WORDMARK.width)
    alpha = alpha.resize((width, h), Image.LANCZOS)
    img = Image.new("RGBA", (width, h), color + (0,))
    img.putalpha(alpha)
    return img




def banner(w, h):
    W, H = w * SS, h * SS
    img = Image.new("RGBA", (W, H), RED + (255,))
    d = ImageDraw.Draw(img)
    logo = wordmark(int(W * 0.80))
    img.alpha_composite(logo, ((W - logo.width) // 2, int(H * 0.22)))
    # Ligne du bas : ● TV EN DIRECT
    f = font(int(H * 0.11))
    y = int(H * 0.66)
    text = "TV EN DIRECT"
    tw = d.textlength(text, font=f)
    dot = H * 0.08
    x0 = (W - (dot + H * 0.04 + tw)) / 2
    d.ellipse([x0, y - dot / 2, x0 + dot, y + dot / 2], fill=WHITE)
    d.text((x0 + dot + H * 0.04, y), text, font=f, fill=WHITE, anchor="lm")
    # Pastille « NON OFFICIEL » en bas à droite
    f2 = font(int(H * 0.075))
    label = "NON OFFICIEL"
    lw = d.textlength(label, font=f2)
    pad = H * 0.03
    bx1, by1 = W - H * 0.04, H - H * 0.04
    bx0, by0 = bx1 - lw - 2 * pad, by1 - H * 0.075 - 2 * pad
    d.rounded_rectangle([bx0, by0, bx1, by1], radius=H * 0.02, fill=DARK)
    d.text(((bx0 + bx1) / 2, (by0 + by1) / 2), label, font=f2, fill=YELLOW, anchor="mm")
    return img.resize((w, h), Image.LANCZOS).convert("RGB")


def icon(s):
    S = s * SS
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([0, 0, S - 1, S - 1], radius=S * 0.2, fill=RED)
    logo = wordmark(int(S * 0.84))
    img.alpha_composite(logo, ((S - logo.width) // 2, int(S * 0.30)))
    # ● TV
    f = font(int(S * 0.20))
    y = S * 0.62
    tw = d.textlength("TV", font=f)
    dot = S * 0.11
    x0 = (S - (dot + S * 0.04 + tw)) / 2
    d.ellipse([x0, y - dot / 2, x0 + dot, y + dot / 2], fill=WHITE)
    d.text((x0 + dot + S * 0.04, y), "TV", font=f, fill=WHITE, anchor="lm")
    # Bandeau bas « NON OFFICIEL »
    mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, S - 1, S - 1], radius=S * 0.2, fill=255)
    strip = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    sd = ImageDraw.Draw(strip)
    sd.rectangle([0, S * 0.80, S, S], fill=DARK)
    sd.text((S / 2, S * 0.895), "NON OFFICIEL", font=font(int(S * 0.095)), fill=YELLOW, anchor="mm")
    strip.putalpha(Image.composite(strip.getchannel("A"), Image.new("L", (S, S), 0), mask))
    img.alpha_composite(strip)
    return img.resize((s, s), Image.LANCZOS)


banner(320, 180).save(res / "drawable-xhdpi" / "banner.png")
icon(96).save(res / "mipmap-xhdpi" / "ic_launcher.png")
icon(144).save(res / "mipmap-xxhdpi" / "ic_launcher.png")
print("ok")
