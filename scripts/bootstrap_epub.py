#!/usr/bin/env python3
"""Fetch the separately maintained EPUB build for developers with repository access."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import re
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[1]


def git(*args: str, cwd: Path | None = None) -> str:
    result = subprocess.run(["git", *args], cwd=cwd, check=True,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            encoding="utf-8", errors="replace")
    return result.stdout.strip()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", default=os.environ.get("EPUB_LIB_REPOSITORY", ""),
                        help="Repository URL supplied by the maintainer; uses your Git credentials")
    parser.add_argument("--directory", type=Path, default=ROOT.parent / "epub-lib")
    parser.add_argument("--revision", default=(ROOT / "gradle/epub-lib.version").read_text(encoding="utf-8").strip())
    args = parser.parse_args()
    destination = args.directory.expanduser().resolve()
    if not re.fullmatch(r"[0-9a-fA-F]{40}", args.revision):
        parser.error("--revision must be a full 40-character Git commit")
    try:
        if destination.exists():
            if not (destination / ".git").exists():
                parser.error(f"Existing directory is not a Git checkout: {destination}")
            head = git("rev-parse", "HEAD", cwd=destination)
            dirty = bool(git("status", "--porcelain", cwd=destination))
            if head == args.revision:
                print(f"EPUB dependency is at the pinned revision: {destination}")
                if dirty:
                    print("Local changes are preserved; this is not a pristine pinned checkout.")
                return 0
            if dirty:
                parser.error("Commit or stash existing EPUB changes before changing its revision.")
        else:
            if not args.repository:
                parser.error("Supply --repository or EPUB_LIB_REPOSITORY with the maintainer-provided Git URL.")
            # Do not publish a private repository URL or source in the main checkout.
            git("clone", "--no-checkout", args.repository, str(destination))
        try:
            git("cat-file", "-e", f"{args.revision}^{{commit}}", cwd=destination)
        except subprocess.CalledProcessError:
            git("fetch", "origin", args.revision, cwd=destination)
        git("checkout", "--detach", args.revision, cwd=destination)
        for module in ("epub-core", "epub-compat", "epub-layout", "epub-render"):
            if not (destination / module / "build.gradle.kts").is_file():
                raise RuntimeError(f"Missing required EPUB module: {module}")
        print(f"EPUB dependency ready: {destination} @ {args.revision}")
        return 0
    except subprocess.CalledProcessError:
        # Git URLs may contain credentials; keep raw subprocess stderr out of CI logs.
        print("Git acquisition failed. Check repository access, Git/SSH credentials, and the pinned commit.", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
