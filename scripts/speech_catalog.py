#!/usr/bin/env python3
"""The list of speech models (SpeechCatalog.kt), made from the files in a directory.

speech_catalog.py packs           names of the packs to download
speech_catalog.py engine          version of the engine the list is for
speech_catalog.py catalog DIR     the list, as JSON
speech_catalog.py uploads DIR     "local file<TAB>path under android/stt/" for each file in it
"""
import hashlib
import json
import pathlib
import sys

BASE = "https://dl.vynkor.win/android/stt/"
ENGINE = 10  # tinyasr_version() of speech/tinyasr
VAD = "silero_vad.onnx"

# Pack file -> languages offered from it, by the model's own codes that are also
# BCP 47 tags (the app shows their names). Several packs know English as well;
# it is offered from one of them.
PACKS = json.loads((pathlib.Path(__file__).parent / "speech_packs.json").read_text())


def entry(path, name):
    data = path.read_bytes()
    sha = hashlib.sha256(data).hexdigest()
    # the hash in the name: a published file never changes, a new model gets a new address
    folder = f"{name}-{sha[:8]}"
    file = VAD if path.name == VAD else "model.tzf"
    return folder, {"url": f"{BASE}{folder}/{file}", "size": len(data), "sha256": sha}


def build(directory):
    directory = pathlib.Path(directory)
    files = []
    vad_path = directory / VAD
    folder, vad = entry(vad_path, "vad")
    files.append((vad_path, f"{folder}/{VAD}"))
    packs = []
    for name, langs in PACKS.items():
        path = directory / f"{name}.tzf"
        folder, file = entry(path, name)
        packs.append({"id": folder, "engine": ENGINE, "langs": langs, **file})
        files.append((path, f"{folder}/model.tzf"))
    return {"license": "GPL-3.0-or-later", "source": "https://huggingface.co/TelegramMessenger/TinyASR",
            "vad": vad, "packs": packs}, files


def main():
    command = sys.argv[1] if len(sys.argv) > 1 else ""
    if command == "packs":
        print("\n".join(PACKS))
    elif command == "engine":
        print(ENGINE)
    elif command == "catalog" and len(sys.argv) == 3:
        catalog, _ = build(sys.argv[2])
        # one pack per line: a change of one is one line in a diff
        lines = ",\n".join("    " + json.dumps(p) for p in catalog.pop("packs"))
        head = json.dumps(catalog, indent=2)[:-2]
        print(f'{head},\n  "packs": [\n{lines}\n  ]\n}}')
    elif command == "uploads" and len(sys.argv) == 3:
        for local, remote in build(sys.argv[2])[1]:
            print(f"{local}\t{remote}")
    else:
        sys.exit(__doc__)


main()
