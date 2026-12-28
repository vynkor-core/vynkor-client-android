#!/usr/bin/env python3
"""Records what the voices sound like, for the choice in Settings: voice_samples.py FILES TO

FILES is models/tts/files. Needs ffmpeg and: pip install sherpa-onnx==1.13.5 numpy (2.x cannot run Piper)
Voices, their numbers and names are those of PhoneVoice in PhoneVoices.kt.
"""
import pathlib
import subprocess
import sys

import numpy as np
import sherpa_onnx as so

RU = "Привет! Меня зовут %s. Сегодня у вас две встречи, а после обеда обещают дождь."
EN = "Hi! My name is %s. You have two meetings today, and rain is expected after lunch."
VOICES = (("anna", 0, "Анна", "Anna"), ("maria", 1, "Мария", "Maria"), ("mark", 5, "Марк", "Mark"), ("leo", 6, "Лев", "Leo"))


def save(audio, path):
    samples = np.asarray(audio.samples, dtype="<f4")
    if not len(samples):
        sys.exit(f"no sound for {path.name}")
    subprocess.run(
        ["ffmpeg", "-v", "error", "-y", "-f", "f32le", "-ar", str(audio.sample_rate), "-ac", "1", "-i", "-",
         "-af", "loudnorm=I=-18:TP=-2", "-ar", "48000", "-c:a", "libopus", "-b:a", "32k", "-bitexact", str(path)],
        input=samples.tobytes(), check=True)
    print(f"{path.name}: {len(samples) / audio.sample_rate:.1f} s, {path.stat().st_size} bytes")


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    files, to = map(pathlib.Path, sys.argv[1:])
    to.mkdir(parents=True, exist_ok=True)
    d = files / "supertonic-3"
    supertonic = so.OfflineTts(so.OfflineTtsConfig(model=so.OfflineTtsModelConfig(
        supertonic=so.OfflineTtsSupertonicModelConfig(
            duration_predictor=str(d / "duration_predictor.int8.onnx"), text_encoder=str(d / "text_encoder.int8.onnx"),
            vector_estimator=str(d / "vector_estimator.int8.onnx"), vocoder=str(d / "vocoder.int8.onnx"),
            tts_json=str(d / "tts.json"), unicode_indexer=str(d / "unicode_indexer.bin"), voice_style=str(d / "voice.bin")),
        num_threads=2)))
    for name, speaker, ru, en in VOICES:
        for lang, text in (("ru", RU % ru), ("en", EN % en)):
            how = so.GenerationConfig()
            how.sid, how.num_steps, how.extra = speaker, 8, {"lang": lang}
            save(supertonic.generate(text, how), to / f"{name}-{lang}.ogg")
    d = files / "piper-dmitri"
    piper = so.OfflineTts(so.OfflineTtsConfig(model=so.OfflineTtsModelConfig(
        vits=so.OfflineTtsVitsModelConfig(
            model=str(d / "model.onnx"), tokens=str(d / "tokens.txt"), data_dir=str(d / "espeak-ng-data")),
        num_threads=2)))
    save(piper.generate(RU % "Дмитрий", sid=0, speed=1.0), to / "dmitri-ru.ogg")


main()
