"""Capture selected MoRealm screens from release notes without private library content."""
import argparse
from contextlib import contextmanager
import subprocess
from pathlib import Path
import json
import re
import time
import tempfile
import uuid

from PIL import Image, ImageChops, ImageDraw, ImageStat
from reader_lab import Device, foreground, difference
from story_card import contact_sheet, render_card, resolve_font
from story_samples import NOTE_TEXT, sample_book, select_subjects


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


def reader_ready(log, size, mode):
    # Reused PIDs can have stale logs. Only consider the portion after this exact launch.
    launch = re.compile(rf'open mode={re.escape(mode)} bytes={size}\b')
    starts = list(launch.finditer(log))
    if not starts:
        return False
    current = log[starts[-1].end():]
    imported = re.search(r'Imported & inserted: reader-lab \(EPUB\)', current)
    if not imported:
        return False
    return bool(re.search(r'cur READY pages=[1-9]|moveToPage\(0\) ch=0|chapter=0 .*READY', current[imported.end():]))


@contextmanager
def launch_events(serial, tmp):
    # The small on-device ring can roll over before MainActivity settles. Subscribe first,
    # keep only relevant tags in the temporary directory and match the newly launched PID.
    events = Path(tmp) / 'reader-events.txt'
    with events.open('wb') as stream:
        command = ['adb', '-s', serial, 'logcat', '-T', '1', '-v', 'brief',
                   'ReaderLab:I', 'ExtOpen:I', 'PageLevelCore:I', 'ScrollPageFactory:I', '*:S']
        proc = subprocess.Popen(command, stdout=stream)
        try:
            yield events
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def pid_events(events, pid):
    tag = re.compile(rf'^[A-Z]/\w+\s*\(\s*{re.escape(pid)}\):')
    return '\n'.join(line for line in events.read_text(encoding='utf-8', errors='replace').splitlines()
                     if tag.match(line))


def note_center(frame):
    # The original sample contains exactly one blue superscript, so its tap target
    # follows font size, padding, and viewport rather than one device's coordinates.
    r, g, b = frame.convert('RGB').split()
    blue = ImageChops.multiply(ImageChops.subtract(b, r).point(lambda v: 255 if v > 45 else 0),
                               ImageChops.subtract(b, g).point(lambda v: 255 if v > 15 else 0))
    bounds = blue.getbbox()
    if not bounds:
        raise RuntimeError('未找到蓝色脚注号')
    x0, y0, x1, y1 = bounds
    if x1-x0 > frame.width*.15 or y1-y0 > frame.height*.1:
        raise RuntimeError('无法唯一定位脚注号')
    return (x0+x1)//2, (y0+y1)//2


def open_note(device):
    # Use the unscaled ADB frame: Device.frame may thumbnail very large displays.
    import io
    with Image.open(io.BytesIO(device.adb('exec-out', 'screencap', '-p'))) as screen:
        x, y = note_center(screen)
    if device.package + '/' not in device.focus():
        raise RuntimeError('脚注场景已失去焦点')
    device.shell('input', 'tap', x, y)
    time.sleep(.55)
    remote = '/data/local/tmp/morealm-story-' + uuid.uuid4().hex + '.xml'
    try:
        device.shell('uiautomator', 'dump', remote)
        if NOTE_TEXT not in device.shell('cat', remote):
            raise RuntimeError('未确认样书脚注弹窗，停止出片')
    finally:
        device.shell('rm', '-f', remote)


def capture_subject(device, subject, path, tmp, nonce, mode, night, events):
    sample = None
    if subject.scene == 'reader':
        sample = sample_book(Path(tmp) / (subject.key + '.epub'), subject.key, nonce)
    device.launch(subject.scene, mode, sample, night=night)
    pid = device.shell('pidof', '-s', device.package)
    if not pid.isdigit():
        raise RuntimeError('未找到出片进程')
    if sample:
        deadline = time.monotonic() + 16
        while True:
            log = pid_events(events, pid)
            if reader_ready(log, sample.stat().st_size, mode):
                break
            if time.monotonic() > deadline:
                raise RuntimeError(f'{subject.key}: 未确认样书排版完成，已停止出片')
            time.sleep(.35)
    expected = 'MainActivity' if sample else 'ReaderLabActivity'
    thumb, _ = device.capture(path)
    if subject.key == 'footnote':
        open_note(device)
        thumb, _ = device.capture(path)
    focus = device.focus()
    if (device.package + '/' not in focus or expected not in focus or
            device.shell('pidof', '-s', device.package) != pid or ImageStat.Stat(thumb).stddev[0] < 1.5):
        raise RuntimeError(f'{subject.key}: 截图为空或页面已切换')
    return thumb


def main():
    parser = argparse.ArgumentParser(description='按更新说明拍摄真实页面并生成 4:5 更新效果图')
    parser.add_argument("--serial")
    parser.add_argument("--slot", default="")
    parser.add_argument("--notes", type=Path)
    parser.add_argument("--out", type=Path, default=Path('temp/release-story'))
    parser.add_argument("--font", type=Path, help="出片所用的中文字体")
    parser.add_argument("--plan", action="store_true", help="只预览场景，不连接设备")
    parser.add_argument("--raw-only", action="store_true", help="只输出原始截图")
    parser.add_argument("--detail", nargs=4, type=float)
    parser.add_argument("--night", action="store_true", help="使用夜间设置页面")
    args = parser.parse_args()
    if args.notes:
        notes = args.notes.read_text(encoding='utf-8-sig')
    else:
        update = json.loads((Path(__file__).resolve().parents[1] / 'update.json').read_text(encoding='utf-8'))
        notes = update['body']
    subjects = select_subjects(notes)
    if args.plan:
        print('\n'.join(f'{s.key}\t{s.title}\t{s.caption}' for s in subjects))
        return
    if not args.serial:
        parser.error('出片必须指定 --serial')
    device = Device(args.serial, args.slot)
    run_id = uuid.uuid4().hex
    args.out.mkdir(parents=True, exist_ok=True)
    destination = args.out / ('story-' + run_id[:8])
    sequence, accepted, records = [], [], []
    # Do not publish partial runs or unconfirmed frames to the output directory.
    with tempfile.TemporaryDirectory(dir=args.out) as tmp:
        staging = Path(tmp) / 'export'
        staging.mkdir()
        font = None if args.raw_only else resolve_font(args.font, device, tmp)
        with foreground(device.serial), launch_events(device.serial, tmp) as events:
            for subject in subjects:
                path = staging / f'{len(records)+1:02}-{subject.key}.jpg'
                mode = 'scroll' if '滚动' in notes and subject.key == 'reader' else 'cover'
                thumb = capture_subject(device, subject, path, tmp, run_id + subject.key, mode, args.night, events)
                if any(difference(thumb, old) < 2 for old in accepted):
                    raise RuntimeError(f'{subject.key}: 与前一个场景重复，请核实样书是否成功切换')
                accepted.append(thumb)
                records.append((subject, path))
        pages = []
        for index, (subject, path) in enumerate(records, 1):
            sequence.append(path.name)
            entry = dict(subject=subject.key, title=subject.title, caption=subject.caption, raw=path.name)
            if font:
                card = staging / (path.stem + '-card.jpg')
                render_card(path, card, subject, font, index, len(records), args.night)
                entry['card'] = card.name
            if subject.scene == 'reader' and args.detail:
                detail = staging / ('detail.jpg' if subject.key == 'reader' else path.stem + '-detail.jpg')
                crop_detail(path, detail, args.detail)
                sequence.append(detail.name)
            pages.append(entry)
        (staging / 'sequence.json').write_text(json.dumps(sequence, ensure_ascii=False, indent=2), encoding='utf-8')
        (staging / 'story.json').write_text(json.dumps(pages, ensure_ascii=False, indent=2), encoding='utf-8')
        if font:
            contact_sheet([staging / page['card'] for page in pages], staging / 'overview.jpg')
        staging.rename(destination)
    print(destination, *[s.get('card', s['raw']) for s in pages], sep='\n')


if __name__ == "__main__":
    main()
