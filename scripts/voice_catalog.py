#!/usr/bin/env python3
"""Packs the voices the app reads aloud with (PhoneVoices.kt).

voice_catalog.py build FROM TO SAMPLES    FROM/<pack>/ -> TO/<pack>.zip, and the list as JSON
voice_catalog.py uploads TO SAMPLES       "local file<TAB>path under android/tts/" for each file
"""
import hashlib
import json
import pathlib
import sys
import zipfile

BASE = "https://dl.vynkor.win/android/tts/"
PACKS = ("engine-arm64-v8a", "engine-x86_64", "supertonic-3", "piper-dmitri")


def folder(path):
    return f"{path.stem}-{hashlib.sha256(path.read_bytes()).hexdigest()[:8]}"


def pack(source, target):
    files = sorted(p for p in source.rglob("*") if p.is_file())
    if not files:
        sys.exit(f"no files in {source}")
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as out:
        for path in files:
            # a fixed date: the same files always make the same archive
            info = zipfile.ZipInfo(path.relative_to(source).as_posix(), (2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            out.writestr(info, path.read_bytes())
    data = target.read_bytes()
    name = folder(target)
    # code: the app checks these again before it runs them
    libs = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in files if p.suffix == ".so"}
    return {"id": name, "name": target.stem, "url": f"{BASE}{name}/voice.zip", "size": len(data),
            "sha256": hashlib.sha256(data).hexdigest(), "unpacked": sum(p.stat().st_size for p in files),
            **({"libs": libs} if libs else {})}


def samples(source):
    files = sorted(source.glob("*.ogg"))
    if not files:
        sys.exit(f"no samples in {source}")
    return files


def sample(path):
    data = path.read_bytes()
    return {"name": path.stem, "url": f"{BASE}samples/{folder(path)}.ogg", "size": len(data),
            "sha256": hashlib.sha256(data).hexdigest()}


def main():
    if len(sys.argv) == 5 and sys.argv[1] == "build":
        source, target, sounds = map(pathlib.Path, sys.argv[2:])
        target.mkdir(parents=True, exist_ok=True)
        print(json.dumps({"packs": [pack(source / n, target / f"{n}.zip") for n in PACKS],
                          "samples": [sample(p) for p in samples(sounds)]}, indent=2))
    elif len(sys.argv) == 4 and sys.argv[1] == "uploads":
        for name in PACKS:
            path = pathlib.Path(sys.argv[2]) / f"{name}.zip"
            print(f"{path}\t{folder(path)}/voice.zip")
        for path in samples(pathlib.Path(sys.argv[3])):
            print(f"{path}\tsamples/{folder(path)}.ogg")
    else:
        sys.exit(__doc__)


main()
