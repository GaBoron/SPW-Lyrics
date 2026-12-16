"""Summarize a LocalAlignmentBenchmark TSV. Missing splits count as misses."""
import argparse
import csv
import statistics
from itertools import zip_longest
from collections import defaultdict


def summarize(rows):
    errors = [int(r["pred"]) - int(r["ref"]) for r in rows if r["pred"]]
    absolute = sorted(map(abs, errors))
    if not errors:
        return "no shared boundaries"
    hits = sum(x <= 100 for x in absolute)
    large = sum(x > 500 for x in absolute)
    severe = sum(x > 2000 for x in absolute)
    return (f"{len(errors):6}/{len(rows):6}  bias {statistics.median(errors):5.0f}  "
            f"MAE {statistics.mean(absolute):6.1f}  p50 {statistics.median(absolute):5.0f}  "
            f"p90 {absolute[(9 * len(errors) - 1) // 10]:5}  "
            f"hit100 {100 * hits / len(rows):5.1f}%  >500 {large:5}  >2000 {severe:5}")


def read(paths):
    rows = []
    for path in paths:
        with open(path, encoding="utf8") as file:
            rows.extend(csv.DictReader(file, delimiter="\t"))
    if not rows:
        raise ValueError("No scored boundaries")
    return rows


def report(rows):
    groups = defaultdict(list)
    for row in rows:
        kind = row["kind"]
        groups[kind].append(row)
        groups[kind + (" estimated" if row["estimated"] == "true" else " selected")].append(row)
        if kind == "start":
            groups["song " + row["song"]].append(row)
            groups["gap >=6s" if int(row["gap"]) >= 6000 else "gap <6s"].append(row)
    for group, values in sorted(groups.items()):
        print(f"{group:16}", summarize(values))


def compare(before, after):
    # Reject different song slices, cue perturbations and changes to reference segmentation.
    keys = ("song", "row", "kind", "ref", "hint", "gap")
    differences = defaultdict(list)
    for old, new in zip_longest(before, after):
        if not old or not new or any(old[key] != new[key] for key in keys):
            raise ValueError("Unpaired references or line cues")
        if old["kind"] == "start" and old["pred"] and new["pred"]:
            ref = int(old["ref"])
            delta = abs(int(new["pred"]) - ref) - abs(int(old["pred"]) - ref)
            differences[old["song"]].append(delta)
    if differences:
        means = [statistics.mean(v) for v in differences.values()]
        print(f"Paired interior starts, equal song weight: MAE change {statistics.mean(means):+.1f} ms, "
              f"{sum(m < 0 for m in means)} improved, {sum(m > 0 for m in means)} worse, "
              f"{sum(m == 0 for m in means)} tied")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", nargs="+", help="Ordered, disjoint result TSV files")
    parser.add_argument("--baseline", nargs="+", help="Same cases, order and jitter as results")
    args = parser.parse_args()
    current = read(args.results)
    if args.baseline:
        baseline = read(args.baseline)
        compare(baseline, current)
        print("Baseline")
        report(baseline)
        print("Candidate")
    report(current)
