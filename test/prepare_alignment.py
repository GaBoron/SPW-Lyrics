"""Prepare private benchmark cases. Requires mutagen. Never writes to the library."""
import base64
import random
import sys
from pathlib import Path

from mutagen.flac import FLAC


def collect(folder):
    files = sorted(folder.rglob("*.flac"))
    random.Random(1612).shuffle(files)
    seen = set()
    for path in files:
        track = FLAC(path)
        for _, value in track.tags:
            if "<tt" not in value or value.count("<span") < 100:
                continue
            title = track.get("title", [path.stem])[0].strip().casefold()
            if title not in seen:
                seen.add(title)
                yield path, base64.b64encode(value.encode()).decode()
            break


if __name__ == "__main__":
    with Path(sys.argv[2]).open("x", encoding="utf8") as output:
        for path, xml in collect(Path(sys.argv[1])):
            print(path.absolute(), xml, sep="\t", file=output, flush=True)
