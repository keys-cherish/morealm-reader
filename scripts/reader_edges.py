"""Exercise the first/last page, cross-chapter return and flicker on one emulator."""
import argparse
import contextlib
import json
from pathlib import Path
import re
import subprocess
import time
import uuid
from PIL import Image, ImageStat
from reader_lab import Device, difference, foreground
from reader_samples import short_book, make_book


@contextlib.contextmanager
def recording(device, path):
    remote = "/data/local/tmp/" + uuid.uuid4().hex + ".mp4"
    process = subprocess.Popen(["adb", "-s", device.serial, "shell",
        f"echo $$; exec screenrecord --size 360x640 --bit-rate 3000000 --time-limit 150 {remote}"],
        stdout=subprocess.PIPE)
    pid = int(process.stdout.readline())
    time.sleep(.6)
    try:
        yield
    finally:
        if process.poll() is None:
            device.shell("kill", "-2", str(pid))
        process.wait(timeout=10)
        device.adb("pull", remote, path)
        device.shell("rm", "-f", remote)


def inspect_movie(path):
    # 录屏转为 180×320 单通道，逐帧 57,600 字节。只记录异常帧号，不导出整段画面。
    cmd = ["ffmpeg", "-v", "error", "-i", str(path), "-vf", "scale=180:320", "-fps_mode",
           "passthrough", "-pix_fmt", "gray", "-f", "rawvideo", "pipe:1"]
    blank = []
    frames = 0
    with subprocess.Popen(cmd, stdout=subprocess.PIPE) as proc:
        while data := proc.stdout.read(180 * 320):
            if len(data) != 57600:
                raise ValueError("视频帧不完整")
            thumb = Image.frombytes("L", (180, 320), data).crop((10, 28, 170, 294))
            if ImageStat.Stat(thumb).stddev[0] < 1.5:
                blank.append(frames)
            frames += 1
        if proc.wait() != 0 or frames < 2:
            raise RuntimeError("录屏无效")
    return frames, blank


def check_borders(path):
    if not 0 < path.stat().st_size < 1_000_000:
        raise ValueError("截图大小异常")
    # 在图像中部横纵两条轴上验证四色边；只在一个位置检测颜色会漏掉整条边被遮挡的情况。
    with Image.open(path) as im:
        w, h = im.size
        top, bottom = ((w // 2, 0, w // 2 + 1, h // 2), (w // 2, h // 2, w // 2 + 1, h))
        left, right = ((0, h // 2, w // 2, h // 2 + 1), (w // 2, h // 2, w, h // 2 + 1))
        checks = ((top, (218, 36, 62)), (bottom, (18, 144, 80)),
                  (left, (25, 95, 229)), (right, (252, 153, 0)))
        return [any(sum(abs(a - b) for a, b in zip(px, rgb)) < 75
                    for px in list(im.crop(rect).getdata())) for rect, rgb in checks]


def check(device, mode, root):
    nonce = uuid.uuid4().hex
    out = root / (mode + "-" + nonce[:7])
    out.mkdir(parents=True)
    path = out / "case.epub"
    print(out, flush=True)
    if mode == "scroll":
        make_book(path, [(f"第{i}章", f"<h1>第{i}章</h1>" + "".join(
            f"<p>第{i}章　{n:02}　山色空濛，江水无声。</p>" for n in range(1, 24)))
            for i in range(1, 7)], nonce=nonce)
    else:
        short_book(path, nonce)
    failures = []
    result = {"mode": mode, "failures": failures}
    movie = out / "turns.mp4"
    with foreground(device.serial):
        device.launch("reader", mode, path)
        time.sleep(1.5)
        pid = device.shell("pidof", "-s", device.package)
        start, (w, h) = device.capture(out / "start.jpg")
        with recording(device, movie):
            if mode == "scroll":
                for k, (a, b) in enumerate([(80, 23), (23, 80)]):
                    # 一批快速滑动由设备执行，避免主机进程启动间隔影响惯性。
                    swipe = f"input swipe {w//2} {h*a//100} {w//2} {h*b//100} 130"
                    device.shell("; ".join([swipe] * 9))
                    time.sleep(2)
                    device.capture(out / f"stop{k}.jpg")
            else:
                # 起点靠近上下角和中央，两种对角线。首尾多划一次不应触发反向点击。
                seen = [start]
                for step, (i, forward) in enumerate([(0, False)] + [(i, True) for i in range(1, 5)]
                                                     + [(4, True)] + [(i, False) for i in range(3, -1, -1)]):
                    x1, x2 = (85, 14) if forward else (14, 85)
                    y1, y2 = [(50, 50), (12, 40), (50, 50), (89, 60), (25, 75)][step % 5]
                    device.shell("input", "swipe", w*x1//100, h*y1//100, w*x2//100, h*y2//100, 340)
                    time.sleep(.85)
                    shot = out / f"step{step}.jpg"
                    frame, _ = device.capture(shot)
                    if step in (0, 5) or not forward:
                        if difference(frame, seen[i]) > 3:
                            failures.append(f"第{step}步与目标第{i}章画面不符")
                    else:
                        if difference(frame, seen[-1]) < 1:
                            failures.append(f"第{step}步没有前进")
                        seen.append(frame)
                    if step == 2:
                        result["image_edges"] = check_borders(shot)
                        if not all(result["image_edges"]):
                            failures.append("插图四边未全部显示")
        logs = device.shell("logcat", "-d", "--pid=" + pid, "-v", "brief",
                            "ScrollPageFactory:I", "SwapDiag:I", "Simulation:D", "AndroidRuntime:E", "*:S")
        if device.shell("pidof", "-s", device.package) != pid or "FATAL EXCEPTION" in logs:
            failures.append("阅读进程崩溃或重启")
    moves = re.findall(r"moveTo(Next|Prev) cross-ch", logs)
    result["moves"] = moves
    if mode != "scroll" and moves != ["Next"] * 4 + ["Prev"] * 4:
        failures.append("首尾或跨章提交次数异常")
    if mode == "scroll":
        swaps = [(int(a), int(b)) for a, b in re.findall(r"\[SWAP\].*?idx=(\d+)→(\d+)", logs)]
        result["swaps"] = swaps
        if not swaps or any(abs(a-b) != 1 for a,b in swaps) or any(
                prev[1] != nxt[0] for prev, nxt in zip(swaps, swaps[1:])):
            failures.append("滚动切章链缺失或不连续")
        if not moves or moves != sorted(moves) or "Prev" not in moves:
            failures.append("快速滚动未往返跨章或出现反向跳动")
    result["frames"], result["blank"] = inspect_movie(movie)
    if result["blank"]:
        failures.append("检测到纯色帧")
    text = json.dumps(result, indent=2, ensure_ascii=False)
    (out / "result.json").write_text(text, encoding="utf-8")
    print(text, flush=True)
    return not failures


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--slot", default="")
    parser.add_argument("--modes", nargs="+", choices=["cover", "slide", "simulation", "scroll"],
                        default=["simulation", "scroll", "slide", "cover"])
    args = parser.parse_args()
    device = Device(args.serial, args.slot)
    results = [check(device, mode, args.out) for mode in args.modes]
    raise SystemExit(0 if all(results) else 1)
