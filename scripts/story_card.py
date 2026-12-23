"""Render publication cards from verified captures, never from a simulated reader UI."""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont, ImageOps
from math import ceil


def resolve_font(explicit, device, tmp):
    if explicit:
        if not explicit.is_file():
            raise FileNotFoundError(explicit)
        return explicit
    for path in (Path.home()/'.local/share/fonts/NotoSansCJKsc-Regular.otf',
                 Path('/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc'),
                 Path('/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc'),
                 Path('C:/Windows/Fonts/msyh.ttc'), Path('/System/Library/Fonts/PingFang.ttc')):
        if path.is_file():
            return path
    # Android usually ships a CJK face. Only pull a system font, never a user's files.
    for name in ('NotoSansCJK-Regular.ttc', 'NotoSansCJK-VF.otf.ttc'):
        if device.shell('test -f /system/fonts/' + name + ' && echo yes || echo no') == 'yes':
            local = Path(tmp)/name
            device.adb('pull', '/system/fonts/' + name, local)
            return local
    raise RuntimeError('未找到中文字体。请指定 --font 中文字体路径，或用 --raw-only 只导出截图。')


def render_card(source, target, subject, font, index, total, night=False):
    """Keep the full aspect ratio and the original pixel content, including edge cases."""
    paper, ink, accent, shade = (('#172328', '#f2eddd', '#92d1c5', '#24383b') if night else
                                 ('#eff3ee', '#132e32', '#126960', '#dfeae5'))
    poster = Image.new('RGB', (1200, 1500), paper)
    draw = ImageDraw.Draw(poster)

    def text(x, y, value, size, color=ink, anchor='lt'):
        face = ImageFont.truetype(str(font), size)
        draw.text((x, y), value, font=face, fill=color, anchor=anchor)

    text(76, 66, '墨境    /    MoRealm', 34, accent)
    text(1124, 66, f'{index:02}    /    {total:02}', 30, accent, 'rt')
    draw.line((76, 138, 1124, 138), fill=accent, width=2)
    with Image.open(source) as img:
        screen = ImageOps.contain(img.convert('RGB'), (640, 1180), Image.Resampling.LANCZOS)
    if screen.width < 440:
        # Tall phones keep their original proportions; center them in the right column.
        width = 560
    else:
        width = screen.width
    x = 1124 - width + (width - screen.width)//2
    y = 790 - screen.height//2
    draw.rounded_rectangle((x - 12, y - 12, x + screen.width + 12, y + screen.height + 12), radius=14, fill=shade)
    poster.paste(screen, (x, y))
    text(76, 400, '更新一览', 32, accent)
    text(72, 486, subject.title, 68)
    draw.line((78, 612, 151, 612), fill=accent, width=6)
    # Balance short two-line captions instead of leaving one Chinese character on its own.
    step = ceil(len(subject.caption) / ceil(len(subject.caption) / 10))
    for i in range(0, len(subject.caption), step):
        text(76, 670 + i//step*59, subject.caption[i:i+step], 34)
    text(76, 1366, 'Android  ·  实际页面', 26, accent)
    for quality in (94, 88, 80, 70):
        poster.save(target, quality=quality, optimize=True, subsampling=0)
        if target.stat().st_size < 1_000_000:
            return
    raise ValueError('效果图超过 1 MB')


def contact_sheet(cards, out):
    columns = min(3, len(cards))
    preview = Image.new('RGB', (columns*480, ceil(len(cards)/columns)*600), '#e2e9e6')
    for i, card in enumerate(cards):
        with Image.open(card) as image:
            preview.paste(image.resize((480, 600), Image.Resampling.LANCZOS), (i%columns*480, i//columns*600))
    preview.save(out, quality=92, optimize=True)
