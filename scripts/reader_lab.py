"""One emulator, one foreground lease, isolated MoRealm debug packages. Requires adb and Pillow."""
import argparse
import contextlib
import hashlib
import io
import json
from pathlib import Path
import re
import socket
import subprocess
import time
import uuid

from PIL import Image, ImageChops, ImageStat


@contextlib.contextmanager
def foreground(serial, timeout=600):
    # 同一模拟器只有一个真实触摸焦点。进程退出时系统自动释放端口，不留过期锁。
    port = 34000 + int(hashlib.sha256(serial.encode("utf-8")).hexdigest()[:8], 16) % 12000
    deadline = time.monotonic() + timeout
    with socket.socket() as lease:
        if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            lease.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        while True:
            try:
                lease.bind(("127.0.0.1", port))
                break
            except OSError as exc:
                if time.monotonic() >= deadline:
                    raise TimeoutError(f"{serial} 前台仍被占用") from exc
                time.sleep(.4)
        yield


class Device:
    def __init__(self, serial, slot):
        if slot and not re.fullmatch("[a-z][a-z0-9_]{0,23}", slot):
            raise ValueError("无效 readerSlot")
        self.serial = serial
        self.package = "com.morealm.app.debug" + ("." + slot if slot else "")

    def adb(self, *args, data=None, timeout=45):
        return subprocess.run(["adb", "-s", self.serial, *map(str, args)], input=data,
                              stdout=subprocess.PIPE, check=True, timeout=timeout).stdout

    def shell(self, *args):
        return self.adb("shell", *args).decode("utf-8", "replace").strip()

    def focus(self):
        return next((s for s in self.shell("dumpsys", "window").splitlines()
                     if "mCurrentFocus=" in s), "")

    def launch(self, scene, mode="cover", sample=None, night=False):
        if not self.shell("pm", "path", self.package).startswith("package:"):
            raise RuntimeError("尚未安装 " + self.package)
        if scene == "reader" and not sample:
            raise ValueError("reader 需要 --book")
        self.shell("am", "force-stop", self.package)
        if sample:
            # Windows 下 shell 标准输入可能在 0x1a 截断，使用 adb 的二进制传输后再交给目标包。
            remote = "/data/local/tmp/morealm-" + uuid.uuid4().hex + ".epub"
            try:
                self.adb("push", sample, remote, timeout=120)
                self.shell(f"run-as {self.package} sh -c 'mkdir -p files && cat > files/reader-lab.epub' < {remote}")
            finally:
                self.shell("rm", "-f", remote)
            size = self.shell("run-as", self.package, "stat", "-c", "%s", "files/reader-lab.epub")
            if size != str(Path(sample).stat().st_size):
                raise IOError("样书传输不完整")
        result = self.shell("am", "start", "-W", "-n", self.package + "/com.morealm.app.debug.ReaderLabActivity",
                            "--es", "mode", mode, "--es", "scene", scene, "--ez", "night", str(night).lower())
        if "Error" in result or "Exception" in result:
            raise RuntimeError(result)
        expected = "MainActivity" if scene == "reader" else "ReaderLabActivity"
        until = time.monotonic() + 45
        while time.monotonic() < until:
            focus = self.focus()
            if self.package + "/" in focus and expected in focus:
                time.sleep(1.5 if scene == "reader" else .45)
                return
            time.sleep(.35)
        raise RuntimeError("页面未就绪 " + self.focus())

    def frame(self):
        raw = self.adb("exec-out", "screencap", "-p")
        size = len(raw)
        if not size:
            raise ValueError("ADB 返回空截图")
        frame = Image.open(io.BytesIO(raw)).convert("RGB")
        if size >= 1_000_000:
            frame.thumbnail((1080, 1920))
        return frame

    def capture(self, path):
        # 只比较内容区，排除时钟与进度栏。两帧收敛后才记录，避免把翻页动画当成漏页。
        last = None
        until = time.monotonic() + 12
        while True:
            frame = self.frame()
            w, h = frame.size
            mid = frame.crop((w // 24, h // 9, w * 23 // 24, h * 8 // 9)).convert("L")
            thumb = mid.resize((180, 320))
            if last is not None and difference(thumb, last) < .6:
                break
            if time.monotonic() > until:
                raise TimeoutError("画面未稳定")
            last = thumb
            time.sleep(.2)
        if self.package + "/" not in self.focus():
            raise RuntimeError("前台已切换，放弃本帧")
        for quality in (92, 85, 75, 65):
            frame.save(path, quality=quality, optimize=True)
            if 0 < path.stat().st_size < 1_000_000:
                return thumb, (w, h)
        raise ValueError("截图超过 1 MB")

    def turn(self, mode, forward, width, height):
        if self.package + "/" not in self.focus():
            raise RuntimeError("前台已切换，停止手势")
        if mode == "scroll":
            # 用慢速短拖动，避免惯性把单次拖动变成不可重复的长距离 fling。
            start, end = (height * 3 // 4, height // 3)
            if not forward:
                start, end = end, start
            self.shell("input", "swipe", width // 2, start, width // 2, end, 850)
        else:
            start, end = width * 86 // 100, width * 14 // 100
            if not forward:
                start, end = end, start
            self.shell("input", "swipe", start, height * 3 // 5, end, height * 3 // 5, 300)
        time.sleep(.65)


def difference(left, right):
    return ImageStat.Stat(ImageChops.difference(left, right)).mean[0]


def exercise(device, args, out):
    device.launch(args.scene, args.mode, args.book, args.night)
    pid = device.shell("pidof", "-s", device.package)
    report = dict(package=device.package, serial=device.serial, mode=args.mode, scene=args.scene,
                  pid=pid, frames=[], failures=[])
    shots = []
    turns = args.turns
    for step in range(2 * turns + 1):
        forward = step <= turns
        index = step if forward else 2 * turns - step
        if step:
            device.turn(args.mode, forward, *dimensions)
        name = f"{step:03}.jpg"
        thumb, dimensions = device.capture(out / name)
        delta = difference(prev, thumb) if step else None
        back = difference(shots[index], thumb) if not forward else None
        deviation = ImageStat.Stat(thumb).stddev[0]
        if deviation < 1.5:
            report["failures"].append(f"{name} 内容区近似纯色")
        if step and delta < .8:
            report["failures"].append(f"{name} 手势未改变内容")
        if back is not None and args.mode != "scroll" and back > 3:
            report["failures"].append(f"{name} 回翻内容不一致")
        if forward:
            shots.append(thumb)
        prev = thumb
        report["frames"].append(dict(file=name, index=index, delta=delta, back=back, deviation=deviation))
        print(name, "delta", delta, "back", back, flush=True)
    if device.shell("pidof", "-s", device.package) != pid:
        report["failures"].append("进程已重启")
    logs = device.shell("logcat", "-d", "--pid=" + pid, "-v", "brief",
                        "ScrollPageFactory:I", "ReaderLab:I", "SwapDiag:I", "SimPageTransition:D",
                        "SlideTransition:I", "AndroidRuntime:E", "*:S")
    moves = [s for s in logs.splitlines() if re.search(r"moveTo(Next|Prev) (in-ch|cross-ch)", s)]
    report["moves"] = moves
    if turns and args.mode != "scroll":
        expected = ["Next"] * turns + ["Prev"] * turns
        actual = [re.search(r"moveTo(Next|Prev)", s)[1] for s in moves]
        if actual != expected:
            report["failures"].append(f"预期 {turns} 次前翻与回翻，实际 {actual}")
    if "FATAL EXCEPTION" in logs:
        report["failures"].append("运行时崩溃")
    (out / "result.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--slot", default="")
    parser.add_argument("--book", type=Path)
    parser.add_argument("--mode", choices=["cover", "slide", "simulation", "scroll"], default="cover")
    parser.add_argument("--scene", choices=["reader", "changelog", "appearance", "reading", "library",
                                            "sources", "backup"], default="reader")
    parser.add_argument("--night", action="store_true")
    parser.add_argument("--turns", type=int, default=0)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    if args.turns < 0 or (args.turns and args.scene != "reader"):
        parser.error("翻页仅适用于阅读场景，次数不可为负")
    device = Device(args.serial, args.slot)
    out = args.out / f"{args.slot or 'default'}-{args.scene}-{args.mode}-{uuid.uuid4().hex[:8]}"
    out.mkdir(parents=True)
    print(out, flush=True)
    with foreground(args.serial):
        result = exercise(device, args, out)
    if result["failures"]:
        raise SystemExit(" / ".join(result["failures"]))
