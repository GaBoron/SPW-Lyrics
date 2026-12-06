"""Build the offline English lyric syllable table from pinned pronunciation and spelling data."""

from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.request import urlopen
import gzip
import re


CMU = "https://raw.githubusercontent.com/cmusphinx/cmudict/74790861f652b15e4ac49015a90074ad62a27690/"
MOBY = "https://raw.githubusercontent.com/Hyneman/moby-project/672f6bdca054c42d375f065ffee87e8ceba0c242/moby/mhyph/mhyph.txt"
OUTPUT = Path(__file__).resolve().parents[1] / "src/main/resources/syllables/en-us.txt.gz"

# Spoken forms where the written divisions are absent or split silent letters into an extra unit.
SPOKEN_DIVISIONS = (
    "ba-na-na", "beau-ti-fully", "choco-late", "eve-ry", "rhy-thm", "to-ge-ther",
)
WORD = re.compile(r"[a-z]+\Z")


def read(url, encoding):
    with urlopen(url, timeout=90) as response:
        return response.read().decode(encoding)


def pronunciation_counts(text):
    counts = defaultdict(set)
    primary = {}
    for line in text.splitlines():
        head, _, pronunciation = line.partition(" ")
        word = head.partition("(")[0]
        if WORD.fullmatch(word):
            phones = pronunciation.partition(" #")[0].split()
            # ARPABET marks each vowel nucleus (including unstressed ones) with a stress digit.
            count = sum(phone[-1].isdigit() for phone in phones)
            counts[word].add(count)
            primary.setdefault(word, count)
    return counts, primary


def spelling_candidates(text):
    candidates = defaultdict(set)
    for line in text.splitlines():
        pieces = tuple(line.lower().split("•"))
        if len(pieces) > 1 and all(WORD.fullmatch(piece) for piece in pieces):
            candidates["".join(pieces)].add(pieces)
    return candidates


def inflected_candidates(word, divisions):
    # Only reuse a known word's boundaries. The inflected pronunciation still has to agree.
    for suffix in ("s", "es", "d", "ed", "ing", "ly"):
        if not word.endswith(suffix):
            continue
        stem = word[:-len(suffix)]
        parts = divisions.get(stem)
        if parts:
            yield (*parts[:-1], parts[-1] + suffix)
            yield (*parts, suffix)


def verified(candidates, counts):
    if counts == {1}:
        return None
    matches = {parts for parts in candidates if len(parts) in counts}
    return next(iter(matches)) if len(matches) == 1 else None


def main():
    with ThreadPoolExecutor() as pool:
        cmu = pool.submit(read, CMU + "cmudict.dict", "utf-8")
        moby = pool.submit(read, MOBY, "mac_roman")
        counts, primary = pronunciation_counts(cmu.result())
        candidates = spelling_candidates(moby.result())

    divisions = {}
    for word, syllable_counts in counts.items():
        parts = verified(candidates.get(word, ()), syllable_counts)
        if parts:
            divisions[word] = parts
    for spelling in SPOKEN_DIVISIONS:
        parts = tuple(spelling.split("-"))
        word = "".join(parts)
        if len(parts) not in counts[word]:
            raise ValueError(f"Pronunciation does not support {spelling}")
        divisions[word] = parts

    stems = divisions.copy()
    stems.update({word: (word,) for word, syllable_counts in counts.items() if syllable_counts == {1}})
    for word, syllable_counts in counts.items():
        if word not in divisions and min(syllable_counts) > 1:
            parts = verified(inflected_candidates(word, stems), {primary[word]})
            if parts and len(parts) > 1:
                divisions[word] = parts

    data = "".join("-".join(divisions[word]) + "\n" for word in sorted(divisions)).encode("ascii")
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    with OUTPUT.open("wb") as output, gzip.GzipFile(filename="", fileobj=output, mode="wb", mtime=0) as archive:
        archive.write(data)
    print(f"{len(divisions):,} pronunciation-checked entries, {OUTPUT.stat().st_size:,} bytes")


if __name__ == "__main__":
    main()
