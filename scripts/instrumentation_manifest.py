#!/usr/bin/env python3
"""Turns raw `am instrument -r` output into a per-test manifest and a pass/fail verdict.

Usage: instrumentation_manifest.py RAW_OUTPUT MANIFEST_TSV LABEL

Appends one row per test (label, class, method, result) to MANIFEST_TSV and prints a summary.
Exits 1 when any test failed or errored, when no test ran, when the run crashed, or when the
runner's own count disagrees with the per-test results. Skipped (ignored/assumption) tests are
reported as such and never counted as passes.
"""
import sys

stacks = {}
CODES = {"0": "PASSED", "-1": "ERROR", "-2": "FAILED", "-3": "IGNORED", "-4": "ASSUMPTION_FAILED"}


def parse(text):
    results = {}
    order = []
    current = {}
    last_key = None
    finished = False
    crashed = False
    declared = None
    global stacks
    for raw in text.splitlines():
        if raw.startswith("INSTRUMENTATION_STATUS: "):
            body = raw[len("INSTRUMENTATION_STATUS: "):]
            key, _, value = body.partition("=")
            current[key] = value
            last_key = key
        elif raw.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = raw.split(":", 1)[1].strip()
            name = (current.get("class", "?"), current.get("test", "?"))
            if current.get("numtests", "").isdigit():
                declared = int(current["numtests"])
            if code == "1":
                if name not in results:
                    order.append(name)
                results.setdefault(name, "STARTED")
            else:
                if name not in results:
                    order.append(name)
                results[name] = CODES.get(code, "UNKNOWN_" + code)
                if code in ("-1", "-2") and current.get("stack"):
                    stacks[name] = current["stack"]
            current = {}
            last_key = None
        elif raw.startswith("INSTRUMENTATION_RESULT: "):
            last_key = None
            if "shortMsg=Process crashed" in raw:
                crashed = True
        elif raw.startswith("INSTRUMENTATION_CODE: "):
            finished = raw.split(":", 1)[1].strip() == "-1"
        elif raw.startswith("INSTRUMENTATION_FAILED") or "Process crashed" in raw:
            crashed = True
        elif last_key is not None:
            current[last_key] += "\n" + raw
    return order, results, finished, crashed, declared


def main():
    raw_path, manifest_path, label = sys.argv[1:4]
    with open(raw_path, encoding="utf-8", errors="replace") as f:
        order, results, finished, crashed, declared = parse(f.read())
    counts = {}
    with open(manifest_path, "a", encoding="utf-8") as out:
        for cls, test in order:
            r = results[(cls, test)]
            counts[r] = counts.get(r, 0) + 1
            out.write(f"{label}\t{cls}\t{test}\t{r}\n")
    total = len(order)
    summary = ", ".join(f"{k}={v}" for k, v in sorted(counts.items()))
    print(f"[{label}] tests={total} declared={declared} finished={finished} crashed={crashed} {summary}")
    bad = sum(v for k, v in counts.items() if k not in ("PASSED", "IGNORED", "ASSUMPTION_FAILED"))
    ok = (total > 0 and bad == 0 and finished and not crashed
          and counts.get("PASSED", 0) > 0 and (declared is None or declared == total))
    for (cls, test) in order:
        if results[(cls, test)] not in ("PASSED",):
            print(f"[{label}] {results[(cls, test)]}: {cls}#{test}")
            # The first lines of the failure, so the reason is in the job log without downloading artifacts.
            for line in stacks.get((cls, test), "").splitlines()[:12]:
                print(f"[{label}]     {line}")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
