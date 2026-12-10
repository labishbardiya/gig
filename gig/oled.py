"""Render a route cue on the GIG 128 × 64 I²C OLED."""
import fcntl
import json
import sys


def show(label, distance):
    from PIL import Image, ImageDraw, ImageFont

    image = Image.new('1', (128, 64))
    draw = ImageDraw.Draw(image)
    font_path = '/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf'
    headline = ImageFont.truetype(font_path, 13)
    large = ImageFont.truetype(font_path, 21)
    draw.text((64, 18 if distance else 32), label, font=headline, fill=1, anchor='mm')
    if distance:
        draw.text((64, 46), distance, font=large, fill=1, anchor='mm')

    with open('/dev/i2c-1', 'wb', buffering=0) as bus:
        fcntl.ioctl(bus, 0x0703, 0x3C)
        bus.write(bytes.fromhex('00 ae d5 80 a8 3f d3 00 40 8d 14 20 02 a1 c8 da 12 81 7f d9 f1 db 40 a4 a6'))
        pixels = image.load()
        for page in range(8):
            bus.write(bytes((0, 0xB0 + page, 0, 0x10)))
            bus.write(b'\x40' + bytes(
                sum(bool(pixels[x, page * 8 + bit]) << bit for bit in range(8))
                for x in range(128)
            ))
        bus.write(b'\x00\xaf')


if __name__ == '__main__':
    label, distance = json.loads(sys.argv[1])
    show(label, distance)
    print(f'OLED: {label} {distance}'.rstrip(), flush=True)
