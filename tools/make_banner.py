#!/usr/bin/env python3
"""Draw the 320x180 leanback banner. No third-party assets."""

from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

OUT = Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "res" / "drawable-xhdpi" / "tv_banner.png"
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
FONT_REG = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"


def main():
    image = Image.new("RGB", (320, 180), "#12141A")
    draw = ImageDraw.Draw(image)
    draw.rectangle((0, 0, 8, 180), fill="#7EB6FF")
    draw.rounded_rectangle((22, 52, 74, 104), radius=12, fill="#7EB6FF")
    draw.polygon([(36, 64), (36, 92), (62, 78)], fill="#12141A")
    title_size = 36
    title = ImageFont.truetype(FONT, title_size)
    while title.getlength("voiceBot") > 210 and title_size > 24:
        title_size -= 1
        title = ImageFont.truetype(FONT, title_size)
    subtitle = ImageFont.truetype(FONT_REG, 18)
    draw.text((88, 46), "voiceBot", font=title, fill="#F4F6FB")
    draw.text((88, 96), "чат на телевизоре", font=subtitle, fill="#B7C0CE")
    draw.rectangle((88, 136, 188, 142), fill="#FFC14D")
    print(
        "title_px",
        round(title.getlength("voiceBot")),
        "subtitle_px",
        round(subtitle.getlength("чат на телевизоре")),
    )
    OUT.parent.mkdir(parents=True, exist_ok=True)
    image.save(OUT, "PNG")
    print(OUT, OUT.stat().st_size)


if __name__ == "__main__":
    main()
