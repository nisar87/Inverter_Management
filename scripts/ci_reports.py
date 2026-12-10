#!/usr/bin/env python3
"""CI evidence reports that do not depend on downloading artifacts.

  ci_reports.py lint  LINT_XML  [MAX_ERRORS]   prints every lint issue with severity, id and location;
                                                exits 1 if Error+Fatal exceeds MAX_ERRORS (default: report only)
  ci_reports.py junit RESULTS_DIR  MANIFEST_TSV  writes a per-test manifest of the JVM unit tests and prints totals;
                                                exits 1 on any failure/error or when no test ran

Both append a Markdown section to $GITHUB_STEP_SUMMARY when it is set.
"""
import glob
import os
import sys
import xml.etree.ElementTree as ET
from collections import Counter


def summary(text):
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a", encoding="utf-8") as f:
            f.write(text + "\n")


def lint(xml_path, max_errors=None, baseline=None):
    if not os.path.exists(xml_path):
        print(f"Lint report missing: {xml_path}")
        summary(f"### Lint\nReport missing: `{xml_path}`")
        sys.exit(1)
    root = ET.parse(xml_path).getroot()
    rows = []
    for issue in root.iter("issue"):
        loc = issue.find("location")
        where = ""
        if loc is not None:
            f = loc.get("file", "")
            marker = "/app/"
            f = f[f.find(marker) + 1:] if marker in f else os.path.basename(f)
            where = f + (":" + loc.get("line") if loc.get("line") else "")
        rows.append((issue.get("severity", "?"), issue.get("id", "?"), where, (issue.get("message") or "").replace("\n", " ")))
    sev = Counter(r[0] for r in rows)
    order = {"Fatal": 0, "Error": 1, "Warning": 2, "Information": 3}
    rows.sort(key=lambda r: (order.get(r[0], 9), r[1], r[2]))
    print("LINT_SEVERITY " + " ".join(f"{k}={v}" for k, v in sorted(sev.items())))
    for r in rows:
        print("LINT_ISSUE\t" + "\t".join(r))
    by_id = Counter((r[0], r[1]) for r in rows)
    md = ["### Lint (debug)", "", "| Severity | Count |", "|---|---|"]
    md += [f"| {k} | {v} |" for k, v in sorted(sev.items(), key=lambda kv: order.get(kv[0], 9))]
    md += ["", "| Severity | Issue id | Count |", "|---|---|---|"]
    md += [f"| {s} | {i} | {n} |" for (s, i), n in sorted(by_id.items(), key=lambda kv: (order.get(kv[0][0], 9), -kv[1]))]
    errors = [r for r in rows if r[0] in ("Error", "Fatal")]
    if errors:
        md += ["", "Errors and fatal issues:", ""] + [f"- `{r[1]}` {r[2]}: {r[3][:200]}" for r in errors]
    summary("\n".join(md))
    failed = False
    if max_errors is not None and len(errors) > max_errors:
        print(f"Lint Error/Fatal count {len(errors)} exceeds allowed {max_errors}")
        failed = True
    if baseline:
        allowed = []
        for line in open(baseline):
            if line.strip() and not line.startswith("#"):
                parts = line.rstrip("\n").split("\t")
                allowed.append((parts[0], parts[1]))
        new = [r for r in rows if r[0] == "Warning" and not any(r[1] == i and r[2].split(":")[0].endswith(f) for i, f in allowed)]
        for r in new:
            print("LINT_NEW_WARNING\t" + "\t".join(r))
        if new:
            print(f"{len(new)} lint warning(s) not in the triaged baseline {baseline}")
            failed = True
    if failed:
        sys.exit(1)


def junit(results_dir, manifest):
    files = sorted(glob.glob(os.path.join(results_dir, "*.xml")))
    totals = Counter()
    lines = ["suite\ttest\tresult\ttime_s"]
    for f in files:
        root = ET.parse(f).getroot()
        for case in root.iter("testcase"):
            if case.find("failure") is not None:
                res = "FAILED"
            elif case.find("error") is not None:
                res = "ERROR"
            elif case.find("skipped") is not None:
                res = "SKIPPED"
            else:
                res = "PASSED"
            totals[res] += 1
            lines.append(f"{case.get('classname')}\t{case.get('name')}\t{res}\t{case.get('time', '')}")
    with open(manifest, "w", encoding="utf-8") as out:
        out.write("\n".join(lines) + "\n")
    total = sum(totals.values())
    line = f"JVM_TESTS suites={len(files)} total={total} " + " ".join(f"{k}={v}" for k, v in sorted(totals.items()))
    print(line)
    for l in lines[1:]:
        if not l.endswith("\tPASSED") and "\tPASSED\t" not in l:
            print("JVM_NOT_PASSED\t" + l)
    summary(f"### JVM unit tests\n\n`{line}`")
    if total == 0 or totals["FAILED"] or totals["ERROR"]:
        sys.exit(1)


if __name__ == "__main__":
    kind = sys.argv[1]
    if kind == "lint":
        lint(sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 else None, sys.argv[4] if len(sys.argv) > 4 else None)
    elif kind == "junit":
        junit(sys.argv[2], sys.argv[3])
    else:
        sys.exit("unknown report " + kind)
