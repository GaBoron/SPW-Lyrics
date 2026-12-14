"""A single local job, framed as UTF-8 JSON lines on private process pipes."""

import json
import sys

from .pipeline import AlignmentPipeline


def emit(**event):
    print(json.dumps(event, ensure_ascii=False, allow_nan=False), flush=True)


def main():
    request = json.load(sys.stdin)
    document = AlignmentPipeline().run(
        audio_path=request["audioPath"],
        document=request["document"],
        vocal_separation=request["vocalSeparation"],
        language_hint=request.get("languageHint"),
        on_progress=lambda stage, percent: emit(stage=stage, percent=percent),
    )
    emit(document=document)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        emit(error=str(error)[:500] or type(error).__name__)
        sys.exit(1)
