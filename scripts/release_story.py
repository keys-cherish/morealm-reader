"""Capture selected MoRealm screens from release notes without private library content."""
import argparse
from pathlib import Path
import json
import re
import tempfile
import uuid

from PIL import Image, ImageDraw
from reader_lab import Device, foreground, difference
from reader_samples import PASSAGES, make_book


def scenes(notes):
    # 先呈现操作路径，再用干净的正文收尾；同一张页面只取一次。
    routes = [
        ("library", "书架|分组|书签|缓存"),
        ("sources", "书源|搜索"),
        ("backup", "导入|导出|备份|同步|WebDAV"),
        ("appearance", "主题|配色|外观|日夜|背景"),
        ("reading", "阅读|翻页|朗读|听书|净化|排版|EPUB"),
    ]
    selected = [key for key, pattern in routes if re.search(pattern, notes, re.I)]
    return (selected or ["reading"])[:3] + ["reader"]


def crop_detail(source, target, region):
    # 保留原图，在独立副本上用引导线连接真实局部，避免覆盖正文。
    if not 0 < source.stat().st_size < 1_000_000:
        raise ValueError("原图超限")
    x, y, w, h = region
    if not (0 <= x < x+w <= 1 and 0 <= y < y+h <= 1):
        raise ValueError("detail 应为归一化的 x y width height")
    with Image.open(source) as src:
        page = src.convert("RGB")
    width, height = page.size
    page.thumbnail((600, 1200))
    sw, sh = page.size
    box = tuple(round(v) for v in (x*sw, y*sh, (x+w)*sw, (y+h)*sh))
    if min(box[2]-box[0], box[3]-box[1]) < 3:
        raise ValueError("放大区域太小")
    with Image.open(source) as src:
        part = src.crop((int(x*width), int(y*height), round((x+w)*width), round((y+h)*height)))
        scale = min(700/part.width, sh*.75/part.height, 2)
        part = part.resize((round(part.width*scale), round(part.height*scale)), Image.Resampling.LANCZOS)
    paper = page.getpixel((0, sh//2))
    result = Image.new("RGB", (sw + part.width + 216, sh+120), paper)
    result.paste(page, (48, 60))
    line = ImageDraw.Draw(result)
    right, center = box[2]+48, 60+(box[1]+box[3])//2
    top = max(60, min(center-part.height//2, sh+60-part.height))
    ink = tuple(round(c*.5+96) for c in paper)
    line.rectangle((box[0]+48, box[1]+60, right, box[3]+60), outline=ink, width=1)
    line.line((right, center, sw+112, center, sw+160, top+part.height//2), fill=ink, width=1)
    result.paste(part, (sw+160, top))
    result.save(target, quality=92, optimize=True)
    if target.stat().st_size >= 1_000_000:
        result.save(target, quality=75, optimize=True)
    if target.stat().st_size >= 1_000_000:
        raise ValueError("细节图超限")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--slot", default="")
    parser.add_argument("--notes", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--detail", nargs=4, type=float)
    parser.add_argument("--night", action="store_true", help="使用夜间设置页面")
    args = parser.parse_args()
    update = json.loads((Path(__file__).resolve().parents[1] / "update.json").read_text(encoding="utf-8"))
    notes = args.notes.read_text(encoding="utf-8") if args.notes else update["body"]
    device = Device(args.serial, args.slot)
    run_id = uuid.uuid4().hex
    destination = args.out / ("story-" + run_id[:8])
    destination.mkdir(parents=True)
    sequence, accepted = [], []
    with tempfile.TemporaryDirectory() as tmp, foreground(device.serial):
        chapter = PASSAGES[-1]
        body = "<h1>夜航</h1>" + "".join(f"<p>{p}</p>" for p in (
            chapter[1], "白天从这里经过，只看见水，偶尔也有贴着水面飞的白鸟。",
            "这时，船舱里很静。有人把读到一半的书倒扣在膝上，抬头看了一眼窗外。",
            "我也合上书。", "岸越来越近了。风从开着的窗户里吹进来，翻动了几页纸。", chapter[2]))
        sample = make_book(Path(tmp) / "night.epub", [("夜航", body)], nonce=run_id)
        for scene in scenes(notes):
            path = destination / f"{len(sequence)+1:02}-{scene}.jpg"
            device.launch(scene, "scroll" if "滚动" in notes else "cover",
                          sample if scene == "reader" else None, night=args.night)
            thumb, _ = device.capture(path)
            if scene == "reader":
                # 外部导入必须落在样书上，不能截到启动期间路过的私人书架。
                pid = device.shell("pidof", "-s", device.package)
                log = device.shell("logcat", "-d", "--pid=" + pid, "-v", "brief",
                                   "ReaderLab:I", "ExtOpen:I", "PageLevelCore:I", "ScrollPageFactory:I", "*:S")
                if "open mode=" not in log or "Imported & inserted" not in log or not ("cur READY" in log or "moveToPage(0) ch=0" in log):
                    path.unlink()
                    raise RuntimeError("未确认样书排版完成，已停止出片")
            if any(difference(thumb, old) < 2 for old in accepted):
                path.unlink()
                continue
            sequence.append(path.name)
            accepted.append(thumb)
            if scene == "reader" and args.detail:
                detail = destination / "detail.jpg"
                crop_detail(path, detail, args.detail)
                sequence.append(detail.name)
    (destination / "sequence.json").write_text(json.dumps(sequence, ensure_ascii=False, indent=2), encoding="utf-8")
    print(destination, *sequence, sep="\n")


if __name__ == "__main__":
    main()
