"""Frames the captures in raw/ as Google Play screenshots in free/ (1080x1920).

Needs Pillow and the Inter variable font (github.com/google/fonts, ofl/inter):

    python3 play_store_listing/screenshots/frame.py path/to/Inter.ttf
"""
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter, ImageFont

HERE = Path(__file__).parent
SIZE = (1080, 1920)
INK = (20, 12, 4)
STATUS_BAR = 132  # cut off in raw/, drawn here
PHONE = (140, 430, 940, 2100)
SCREEN_X, SCREEN_Y, SCREEN_W = 156, 446, 768
ALERT = (53, 493, 1027, 683)  # the alert on the lock screen, status bar included

# file, capture, title, subtitle, background from top to bottom
SHOTS = [
    ("1-know-which-card-to-use", "lock-screen", "Know which card to use", "The moment you walk into a store", "#ffc21a", "#ff6a00"),
    ("2-best-card-every-store", "stores", "Best card, every store", "See the top pick for places near you", "#ffb300", "#ff5a1f"),
    ("3-bank-offers-added-for-you", "offers", "Bank offers, added for you", "Chase and U.S. Bank. Free and optional.", "#ffa51f", "#f8501f"),
    ("4-every-card-ranked", "store-ranking", "Every card, ranked", "Compare all your cards for one place", "#ff9733", "#ef432a"),
    ("5-best-card-per-category", "categories", "Best card per category", "Dining, grocery, gas and more at a glance", "#ff8a3d", "#e8362a"),
    ("6-add-your-cards-in-seconds", "add-cards", "Add your cards in seconds", "Pick from 400+ cards. No bank login needed.", "#ff9733", "#ef432a"),
    ("7-canadian-cards-too", "store-ranking-canada", "Canadian cards too", "RBC, TD, BMO, Scotiabank, CIBC and more", "#ffa51f", "#f8501f"),
]


def font(path, size, weight):
    f = ImageFont.truetype(path, size)
    f.set_variation_by_axes([min(32, max(14, size)), weight])
    return f


def screen(name, path):
    """The capture with a plain status bar. The lock screen keeps its own top and shows no second clock."""
    raw = Image.open(HERE / "raw" / f"{name}.png").convert("RGB")
    lock = name == "lock-screen"
    if lock:
        im = raw
    else:
        im = Image.new("RGB", (raw.width, raw.height + STATUS_BAR), raw.getpixel((20, 8)))
        im.paste(raw, (0, STATUS_BAR))
    d = ImageDraw.Draw(im)
    if not lock:
        d.text((52, 68), "9:41", font=font(path, 36, 600), fill="white", anchor="lm")
    for i in range(4):
        d.rounded_rectangle((830 + i * 12, 72 - i * 7, 837 + i * 12, 82), 2, fill="white")
    for r in (10, 20, 30):
        d.arc((917 - r, 84 - r, 917 + r, 84 + r), 225, 315, fill="white", width=5)
    d.ellipse((913, 78, 921, 86), fill="white")
    d.rounded_rectangle((962, 54, 1012, 84), 8, outline="white", width=4)
    d.rounded_rectangle((969, 61, 1005, 77), 3, fill="white")
    d.rounded_rectangle((1015, 63, 1019, 75), 2, fill="white")
    return im


def shadow(canvas, box, radius, strength, blur, color):
    mask = Image.new("L", SIZE, 0)
    ImageDraw.Draw(mask).rounded_rectangle(box, radius, fill=strength)
    return Image.composite(Image.new("RGB", SIZE, color), canvas, mask.filter(ImageFilter.GaussianBlur(blur)))


def rounded(size, radius):
    mask = Image.new("L", (size[0] * 2, size[1] * 2), 0)
    ImageDraw.Draw(mask).rounded_rectangle((2, 2, size[0] * 2 - 3, size[1] * 2 - 3), radius * 2, fill=255)
    return mask.resize(size, Image.LANCZOS)


def frame(file, capture, title, subtitle, top, bottom, path):
    canvas = Image.composite(Image.new("RGB", SIZE, bottom), Image.new("RGB", SIZE, top), Image.linear_gradient("L").resize(SIZE))
    canvas = shadow(canvas, (140, 450, 940, 2100), 64, 120, 38, (70, 20, 0))
    d = ImageDraw.Draw(canvas)
    d.rounded_rectangle(PHONE, 64, fill=(17, 17, 17))
    for text, size, weight, y in ((title, 66, 800, 180), (subtitle, 40, 500, 266)):
        f = font(path, size, weight)
        if d.textlength(text, font=f) > 1000:
            sys.exit(f"too wide: {text}")
        d.text((540, y), text, font=f, fill=INK, anchor="mm")

    im = screen(capture, path)
    scale = SCREEN_W / im.width
    small = im.resize((SCREEN_W, round(im.height * scale)), Image.LANCZOS)
    canvas.paste(small, (SCREEN_X, SCREEN_Y), rounded(small.size, 50))
    if capture == "lock-screen":
        alert = im.crop(ALERT)
        alert = alert.resize((960, round(alert.height * 960 / alert.width)), Image.LANCZOS)
        y = SCREEN_Y + round((ALERT[1] + ALERT[3]) / 2 * scale) - alert.height // 2
        canvas = shadow(canvas, (60, y + 18, 1020, y + alert.height + 18), 75, 170, 26, (0, 0, 0))
        canvas.paste(alert, (60, y), rounded(alert.size, 75))
    canvas.save(HERE / "free" / f"{file}.png", optimize=True)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    for shot in SHOTS:
        frame(*shot, sys.argv[1])
