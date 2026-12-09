"""Summarize actual profile logs. No inferred missing timing or memory values."""
import csv
from pathlib import Path
import re
import statistics
import sys

root = Path(sys.argv[1])
order_file = root / "measurement-order.txt"
expected = {"baseline", "candidate"} | ({"pre_optimization"} if (root / "pre_optimization").exists() else set())
order = order_file.read_text().splitlines() if order_file.exists() else (
    ["baseline"] + (["pre_optimization"] if "pre_optimization" in expected else []) + ["candidate"])
if len(order) != len(expected) or set(order) != expected:
    raise ValueError("Missing, repeated or unexpected profiling variant")
lines = ["# Android quality profile", "",
         "Debug builds, same emulator, instrumented active/idle workload. Actual execution order: " + " -> ".join(order) + ".",
         "Process CPU is one-core-equivalent, includes test overhead; emulator data are not phone battery measurements.",
         "Launch state is the state reported by am start, not an assumed cold/warm classification.", ""]

def stats(values):
    if not values:
        return "unavailable"
    return f"{statistics.median(values):.1f} [{min(values):.1f}, {max(values):.1f}] (n={len(values)})"

for name in order:
    path = root / name
    commit = (path / "commit.txt").read_text().strip()
    lines.extend([f"## {name}: {commit}", "", "| Measure | Median [min, max] |", "|---|---|"])
    for kind in ("cold", "resume"):
        groups = {}
        for log in sorted(path.glob(f"{kind}-[123].txt")):
            text = log.read_text()
            state = re.search(r"LaunchState:\s*(\w+)", text)
            total = re.search(r"TotalTime:\s*(\d+)", text)
            wait = re.search(r"WaitTime:\s*(\d+)", text)
            key = state.group(1) if state else "unreported"
            row = groups.setdefault(key, {"TotalTime": [], "WaitTime": []})
            if total:
                row["TotalTime"].append(int(total.group(1)))
            if wait:
                row["WaitTime"].append(int(wait.group(1)))
        if not groups:
            lines.append(f"| {kind} launches | unavailable |")
        for state, measures in groups.items():
            for key, values in measures.items():
                lines.append(f"| {kind} {state} {key}, ms | {stats(values)} |")
    with (path / "fixture" / "metrics.tsv").open(newline="") as source:
        data = list(csv.DictReader(source, delimiter="\t"))
    for state in ("idle", "active"):
        rows = [x for x in data if x["state"] == state]
        if len(rows) != 3 or {x["repetition"] for x in rows} != {"1", "2", "3"}:
            raise ValueError(f"{name} {state}: incomplete repetitions")
        cpu = [100.0 * int(x["process_cpu_ms"]) / int(x["wall_ms"]) for x in rows]
        lines.append(f"| {state} process CPU, one-core-equivalent % | {stats(cpu)} |")
        lines.append(f"| {state} wall time, ms | {stats([int(x['wall_ms']) for x in rows])} |")
        lines.append(f"| {state} PSS, KiB | {stats([int(x['pss_kib']) for x in rows])} |")
        lines.append(f"| {state} private dirty, KiB | {stats([int(x['private_dirty_kib']) for x in rows])} |")
    # Preserve full gfxinfo outputs for frame-level inspection. Avoid comparing
    # unreported or zero-frame percentages; runner/device timing may differ.
    for metric, pattern in [
        ("rendered frames", r"Total frames rendered:\s*(\d+)"),
        ("janky frames (legacy percentage)", r"Janky frames:\s*\d+\s*\(([0-9.]+)%\)"),
        ("95th percentile frame time, ms", r"95th percentile:\s*(\d+)ms")
    ]:
        values = []
        for log in sorted((path / "fixture").glob("active-*-framestats.txt")):
            match = re.search(pattern, log.read_text())
            if match:
                values.append(float(match.group(1)))
        lines.append(f"| {metric} | {stats(values)} |")
    lines.extend(["", "Raw meminfo includes process PSS/RSS where Android reports them; raw framestats retained.", ""])

(root / "SUMMARY.md").write_text("\n".join(lines) + "\n")
print("\n".join(lines))
