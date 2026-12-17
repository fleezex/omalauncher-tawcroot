#!/usr/bin/env python3
"""Builds the vendored tawcroot (tawcroot/src, tawcroot/include) for arm64-v8a with the Android NDK
and places it in app/src/main/jniLibs/arm64-v8a/libtawcroot.so, where Android extracts it into
nativeLibraryDir, the only place an app targeting API 29+ may exec from.

The NDK version below is the one CI installs and wlbridge is built with (app/build.gradle.kts).
Needs python3 only; the binary is freestanding C, built exactly like tawcroot/Makefile does.
"""
from __future__ import annotations

import hashlib
import os
import re
import shutil
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

NDK_VERSION = "30.0.16248370"

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "tawcroot"
OUT_DIR = ROOT / "app/src/main/jniLibs/arm64-v8a"
OBJ_DIR = ROOT / "build/tawcroot-obj"
OUTPUT = OUT_DIR / "libtawcroot.so"
TARGET = "aarch64-linux-android29"
IMAGE_BASE = "0x2000000000"

CFLAGS = [
    "-O2",
    "-fno-strict-aliasing",
    "-fno-stack-protector",
    "-fvisibility=hidden",
    "-fno-exceptions",
    "-fno-asynchronous-unwind-tables",
    "-ffreestanding",
    "-Wall",
    "-Wextra",
    "-Werror",
    "-Wframe-larger-than=1024",
    "-D_GNU_SOURCE",
    "-mno-outline-atomics",
]
LDFLAGS = [
    "-static",
    "-nostdlib",
    "-nostartfiles",
    "-Wl,--build-id=none",
    "-Wl,-z,noexecstack",
    "-Wl,-z,relro",
    "-Wl,-z,max-page-size=16384",
    f"-Wl,--image-base={IMAGE_BASE}",
    "-Wl,-soname,libtawcroot.so",
]


def ndk_home() -> Path:
    candidates = []
    if os.environ.get("ANDROID_NDK_HOME"):
        candidates.append(Path(os.environ["ANDROID_NDK_HOME"]))
    sdk = os.environ.get("ANDROID_HOME")
    if not sdk:
        props = ROOT / "local.properties"
        if props.is_file():
            m = re.search(r"^sdk\.dir=(.+)$", props.read_text(), re.M)
            if m:
                sdk = m.group(1).strip()
    if sdk:
        candidates.append(Path(sdk) / "ndk" / NDK_VERSION)
        ndk = Path(sdk) / "ndk"
        if ndk.is_dir():
            versions = sorted(ndk.iterdir(), key=lambda p: [int(x) if x.isdigit() else 0 for x in re.split(r"[.\-]", p.name)])
            candidates.extend(reversed(versions))
    for c in candidates:
        if (c / "toolchains/llvm/prebuilt").is_dir():
            return c
    sys.exit(f"Android NDK {NDK_VERSION} not found; set ANDROID_NDK_HOME or ANDROID_HOME")


def host_tag(prebuilt: Path) -> str:
    tags = [p.name for p in prebuilt.iterdir() if p.is_dir()]
    for want in ("windows-x86_64", "linux-x86_64", "darwin-x86_64"):
        if want in tags:
            return want
    sys.exit(f"no supported NDK prebuilt in {prebuilt}: {tags}")


def run(cmd: list[str]) -> None:
    res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if res.returncode != 0:
        sys.stderr.write(" ".join(cmd) + "\n" + res.stdout)
        sys.exit(res.returncode)


def main() -> None:
    ndk = ndk_home()
    prebuilt = ndk / "toolchains/llvm/prebuilt"
    tag = host_tag(prebuilt)
    bindir = prebuilt / tag / "bin"
    exe = ".exe" if os.name == "nt" else ""
    clang = bindir / f"clang{exe}"
    strip = bindir / f"llvm-strip{exe}"
    sysroot = prebuilt / tag / "sysroot"

    sources = sorted((SRC / "src").glob("*.c")) + [
        SRC / "src/arch/aarch64_stub.S",
        SRC / "src/arch/aarch64_loader_jump.S",
    ]
    if not sources[0].is_file():
        sys.exit(f"tawcroot sources missing under {SRC}")

    OBJ_DIR.mkdir(parents=True, exist_ok=True)
    common = [str(clang), f"--target={TARGET}", f"--sysroot={sysroot}", f"-I{SRC / 'include'}"]

    def compile_one(src: Path) -> tuple[Path, Path]:
        rel = src.relative_to(SRC)
        obj = OBJ_DIR / rel.with_suffix(rel.suffix + ".o")
        obj.parent.mkdir(parents=True, exist_ok=True)
        run(common + CFLAGS + ["-c", str(src), "-o", str(obj)])
        return src, obj

    with ThreadPoolExecutor(max_workers=os.cpu_count() or 4) as pool:
        objs = [obj for _, obj in pool.map(compile_one, sources)]

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    tmp = OUTPUT.with_suffix(".so.tmp")
    run(common + LDFLAGS + [str(o) for o in objs] + ["-o", str(tmp)])
    run([str(strip), str(tmp)])
    data = tmp.read_bytes()
    if data[:4] != b"\x7fELF" or int.from_bytes(data[16:18], "little") != 2:
        sys.exit("built file is not a static ET_EXEC")
    tmp.replace(OUTPUT)
    os.chmod(OUTPUT, 0o755)

    digest = hashlib.sha256()
    files = [f for f in list((SRC / "src").rglob("*")) + list((SRC / "include").rglob("*")) if f.is_file()]
    for f in sorted(files, key=lambda p: str(p.relative_to(ROOT)).replace("\\", "/")):
        digest.update(str(f.relative_to(ROOT)).replace("\\", "/").encode() + b"\0" + f.read_bytes())
    digest.update(Path(__file__).read_bytes())
    (OUT_DIR / ".source").write_text(digest.hexdigest() + "\n")
    print(f"built {OUTPUT.relative_to(ROOT)} ({len(data)} bytes)")


if __name__ == "__main__":
    main()
