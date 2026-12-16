"""Summarize a LocalAlignmentBenchmark TSV. Missing splits count as misses."""
import csv
import statistics
import sys
from collections import defaultdict


def summarize(rows):
    errors = sorted(int(r["pred"]) - int(r["ref"]) for r in rows if r["pred"])
    absolute = sorted(map(abs, errors))
    if not errors:
        return "no shared boundaries"
    hits = sum(x <= 100 for x in absolute)
    large = sum(x > 500 for x in absolute)
    return (f"{len(errors):6}/{len(rows):6}  bias {statistics.median(errors):5.0f}  "
            f"MAE {statistics.mean(absolute):6.1f}  p50 {statistics.median(absolute):5.0f}  "
            f"p90 {absolute[(9 * len(errors) - 1) // 10]:5}  "
            f"hit100 {100 * hits / len(rows):5.1f}%  >500 {large:5}")


def report(path):
    groups = defaultdict(list)
    with open(path, encoding="utf8") as file:
        for row in csv.DictReader(file, delimiter="\t"):
            kind = row["kind"]
            groups[kind].append(row)
            groups[kind + (" estimated" if row["estimated"] == "true" else " selected")].append(row)
            if kind == "start":
                groups["song " + row["song"]].append(row)
    print(path)
    for group, rows in sorted(groups.items()):
        print(f"{group:16}", summarize(rows))


if __name__ == "__main__":
    for filename in sys.argv[1:]:
        report(filename)
