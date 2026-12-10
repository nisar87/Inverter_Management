#!/usr/bin/env python3
"""LAI-FINAL-07: summarise `dumpsys gfxinfo <pkg> framestats` into the app's own UI-thread time and the render thread's time.

UI thread  = HandleInputStart .. SyncQueued   (input, animation and composition, measure/layout, recording the drawing: app code)
Render     = SyncStart .. FrameCompleted      (sync, issuing draw commands, swapping buffers: on an emulator without a GPU this is
                                               software rendering, not app code)
Total      = IntendedVsync .. FrameCompleted
Only frames with Flags == 0 (normal frames) are counted, as Android's documentation advises.
Usage: framestats.py LABEL < framestats.txt
"""
import sys

label = sys.argv[1] if len(sys.argv) > 1 else "app"
header, rows = None, []
for line in sys.stdin:
    line = line.strip()
    if line.startswith("Flags,"):
        header = [h for h in line.split(",") if h]
        continue
    if header and line and line[0].isdigit() and "," in line:
        v = line.split(",")
        try:
            rows.append({h: int(v[i]) for i, h in enumerate(header) if i < len(v) and v[i].lstrip("-").isdigit()})
        except ValueError:
            pass

def pct(a, q):
    if not a: return float("nan")
    a = sorted(a); return a[min(len(a) - 1, int((len(a) - 1) * q))]

ok = [r for r in rows if r.get("Flags", 1) == 0 and r.get("FrameCompleted", 0) > 0 and r.get("IntendedVsync", 0) > 0]
ui = [(r["SyncQueued"] - r["HandleInputStart"]) / 1e6 for r in ok if r.get("SyncQueued", 0) > 0 and r.get("HandleInputStart", 0) > 0]
rt = [(r["FrameCompleted"] - r["SyncStart"]) / 1e6 for r in ok if r.get("SyncStart", 0) > 0]
tot = [(r["FrameCompleted"] - r["IntendedVsync"]) / 1e6 for r in ok]
print(f"PROFILE_FRAMESTATS build={label} frames={len(ok)} totalP50={pct(tot, .5):.1f}ms totalP90={pct(tot, .9):.1f}ms "
      f"uiThreadP50={pct(ui, .5):.1f}ms uiThreadP90={pct(ui, .9):.1f}ms renderThreadP50={pct(rt, .5):.1f}ms renderThreadP90={pct(rt, .9):.1f}ms")
