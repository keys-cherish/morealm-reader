"""Create a deterministic, redistributable EPUB for release captures and reader checks."""
from pathlib import Path
import io
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile
from xml.sax.saxutils import escape

from PIL import Image, ImageDraw

PASSAGES = [
    ("江上", "清晨，渡船还没来。岸边的小店刚刚打开木门，露出一排白瓷杯。", "我把车停在老柳树下，看云在水里慢慢散开。"),
    ("潮声", "涨潮时有一条小路会消失。外婆说，从前人们沿着这条路去赶集。", "我在石阶上坐了一会儿。檐下的风铃响过三次，水就漫过了最下面一层。"),
    ("旧站", "旧车站改成了图书室。候车的长椅还在，只是椅背上多了几本杂志。", "借书卡上的名字已经褪色，最晚的一次归还，正是去年今日。"),
    ("夜航", "入夜以后，两岸的灯落在水面，船缓缓从那条光里穿过去。", "对岸有人提着灯来接我。隔着一条河，已经看得清他的笑。"),
]


def make_book(path, chapters, resources=None, nonce="", css=""):
    identifier = "urn:morealm:reader-lab:" + nonce
    items = ['<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>']
    spine, nav = [], []
    with ZipFile(path, "w", ZIP_DEFLATED) as z:
        z.writestr("mimetype", "application/epub+zip", compress_type=ZIP_STORED)
        z.writestr("META-INF/container.xml", '<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>')
        for i, (title, body) in enumerate(chapters):
            items.append(f'<item id="c{i}" href="c{i}.xhtml" media-type="application/xhtml+xml"/>')
            spine.append(f'<itemref idref="c{i}"/>')
            nav.append(f'<li><a href="c{i}.xhtml">{escape(title)}</a></li>')
            style = f'<style type="text/css">{escape(css)}</style>' if css else ''
            z.writestr(f"c{i}.xhtml", f'<html xmlns="http://www.w3.org/1999/xhtml"><head><title>{escape(title)}</title>{style}</head><body>{body}</body></html>')
        for i, (name, (mime, data)) in enumerate((resources or {}).items()):
            items.append(f'<item id="a{i}" href="{name}" media-type="{mime}"/>')
            z.writestr(name, data)
        z.writestr("nav.xhtml", '<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>目录</title></head><body><nav epub:type="toc"><ol>' + ''.join(nav) + '</ol></nav></body></html>')
        z.writestr("book.opf", f'<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">{identifier}</dc:identifier><dc:title>沿江手记</dc:title><dc:language>zh-CN</dc:language><dc:creator>墨境</dc:creator><meta property="dcterms:modified">2026-12-22T00:00:00Z</meta></metadata><manifest>{"".join(items)}</manifest><spine>{"".join(spine)}</spine></package>')
    return Path(path)


def short_book(path, nonce):
    # 每章一页，图中四条色带独立；可以直接检出裁掉的边缘和跨章错位。
    chapters = [(title, f"<h1>{title}</h1><p>{x}</p><p>{y}</p>") for title, x, y in PASSAGES]
    image = Image.new("RGB", (1000, 610), "#efe5d0")
    draw = ImageDraw.Draw(image)
    draw.rectangle((0, 0, 999, 23), fill="#da243e")
    draw.rectangle((0, 586, 999, 609), fill="#129050")
    draw.rectangle((0, 24, 23, 585), fill="#195fe5")
    draw.rectangle((976, 24, 999, 585), fill="#fc9900")
    buf = io.BytesIO()
    image.save(buf, format="PNG")
    chapters.insert(2, ("图版", '<svg xmlns="http://www.w3.org/2000/svg" width="100%" height="100%" viewBox="0 0 1000 610"><image href="edge.png" width="1000" height="610"/></svg>'))
    return make_book(path, chapters, {"edge.png": ("image/png", buf.getvalue())}, nonce)


def spacing_book(path, nonce):
    return make_book(path, [("江上", "<h1>江上</h1>" + "".join(
        f"<p>第{i:02}段　春水初生，岸柳如烟。</p>" for i in range(1, 60)))], nonce=nonce)
