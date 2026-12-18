"""Optional offline batch baseline. Read a private WAV manifest and emit STT replay records."""
import argparse
import json
import os
from pathlib import Path
from time import perf_counter

os.environ["HF_HUB_OFFLINE"] = "1"
from faster_whisper import WhisperModel


def transcribe(model, path, lang):
    start = perf_counter()
    parts, info = model.transcribe(
        str(path), language=None if lang == "mixed" else lang,
        beam_size=1, temperature=0, condition_on_previous_text=False,
    )
    text = "".join(p.text for p in parts).strip()
    return text, info.duration * 1000, (perf_counter() - start) * 1000


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("models", nargs="+", help="distinct names of cached faster-whisper models")
    args = parser.parse_args()
    clips = json.loads(args.manifest.read_text(encoding="utf-8-sig"))
    if not clips or len(set(args.models)) != len(args.models):
        parser.error("Provide at least one clip and distinct models")
    models = {}
    for name in args.models:
        model = WhisperModel(name, device="cpu", compute_type="int8", cpu_threads=4, local_files_only=True)
        transcribe(model, args.manifest.parent / clips[0]["file"], clips[0]["lang"])
        models[name] = model

    rows = []
    for i, clip in enumerate(clips):
        path = args.manifest.parent / clip["file"]
        names = args.models[i % len(models):] + args.models[:i % len(models)]
        for name in names:
            text, duration, elapsed = transcribe(models[name], path, clip["lang"])
            # Clock origin is the start of the clip. Batch decoding only begins at EOF.
            rows.append(dict(
                id=clip["id"], kind="replay", group="stt", variant="batch-" + name,
                lang=clip["lang"], verified=clip.get("verified") is True, reference=clip["reference"],
                speech=dict(start=0, end=duration),
                hyps=[dict(at=duration + elapsed, text=text, final=True)],
            ))
    with args.output.open("x", encoding="utf-8") as out:
        json.dump(rows, out, ensure_ascii=False)


if __name__ == "__main__":
    main()
