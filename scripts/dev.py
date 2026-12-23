"""Fast local builds. Run from the repository with Python 3.10+."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
WRAPPER = "gradlew.bat" if os.name == "nt" else "gradlew"
parser = argparse.ArgumentParser(description="MoRealm Android 开发构建")
parser.add_argument("target", choices=["epub", "compile", "apk", "install"])
parser.add_argument("--serial", help="ADB serial，例如 127.0.0.1:16416")
parser.add_argument("--slot", default="", help="调试包后缀，同机并存多个实例")
parser.add_argument("--abi", choices=["x86_64", "arm64-v8a", "armeabi-v7a"])
parser.add_argument("--offline", action="store_true")
parser.add_argument("--story-out", type=Path, help="安装成功后自动拍摄更新效果图并输出至此目录")
parser.add_argument("--notes", type=Path, help="出片场景来自本次更新说明；默认读取 update.json")
args = parser.parse_args()
if args.story_out and args.target != 'install':
    parser.error('--story-out 需要 install 和 --serial')
if args.notes and not args.story_out:
    parser.error('--notes 需要 --story-out')
if args.slot and not re.fullmatch("[a-z][a-z0-9_]{0,23}", args.slot):
    parser.error("无效的 readerSlot")
if args.target == "install" and not args.serial:
    parser.error("安装需明确 --serial，避免误操作其他设备")
adb = ["adb", "-s", args.serial] if args.serial else None
flags = ["--console=plain"]
if args.offline:
    flags.append("--offline")
if args.target == "epub":
    root = Path(os.environ.get("EPUB_LIB_DIR", ROOT.parent / "epub-lib")).resolve()
    if not (root / WRAPPER).is_file() and "EPUB_LIB_DIR" not in os.environ:
        root = ROOT / "temp/epub-lib"
    tasks = [":epub-compat:jvmTest", "--tests", "*TableCellBoxDecorScopeTest",
             ":epub-render:jvmTest", "--tests", "*PageBreakLayoutTest", "--tests", "*FullPageImagePaginationTest",
             "--tests", "*PageImageGeometryTest", "--tests", "*OverrideAuthoredSpacingTest"]
else:
    root = ROOT
    tasks = [":app:compileDebugKotlin" if args.target == "compile" else ":app:assembleDebug"]
    flags.append("--configuration-cache")
    if args.slot:
        flags.append("-PreaderSlot=" + args.slot)
    # 不改变 release 支持范围。没有指定设备的 apk 命令保留全部架构。
    abi = args.abi
    if not abi and adb:
        abi = subprocess.check_output(adb + ["shell", "getprop", "ro.product.cpu.abi"], encoding="utf-8").strip()
    if abi:
        flags.append("-PreaderAbi=" + abi)
start = time.monotonic()
subprocess.run([str(root / WRAPPER), *tasks, *flags], cwd=root, check=True)
if args.target == "install":
    subprocess.run(adb + ["install", "-r", str(ROOT / "app/build/outputs/apk/debug/app-debug.apk")], check=True)
    if args.story_out:
        story = [sys.executable, str(ROOT / 'scripts/release_story.py'), '--serial', args.serial,
                 '--slot', args.slot, '--out', str(args.story_out)]
        if args.notes:
            story.extend(['--notes', str(args.notes)])
        subprocess.run(story, check=True)
print(f"{args.target} {time.monotonic()-start:.1f}s")
