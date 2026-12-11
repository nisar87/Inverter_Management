#!/usr/bin/env python3
"""One-shot, owner-authorized remote switch TEST for the Tuya breaker (feasibility only, not production code).

  tuya_switch_test.py precheck off|on     read-only checks, prints what it sees
  tuya_switch_test.py send off            send ONE switch=false command, then watch the state
  tuya_switch_test.py send on --owner-confirmed-off-and-authorized

Safety rules in this script:
  * It never renews the Tuya login. It loads the saved token read-only; if the token expires within 15 minutes it
    stops (the monitor, the only process allowed to renew, will renew it first).
  * Each direction can be sent once. A marker file blocks a second send; remove it only by a deliberate decision.
  * It refuses to send if the breaker is offline, in an unexpected state, or reports any fault or leakage test.
  * No retry. If the command or the confirmation is not clean, it stops and reports.
Never prints tokens or the user code.
"""
import json, os, sys, time, fcntl

CLIENT_ID = "HA_3y9q4ak7g4ephrvke"
BREAKER_PRODUCT = "u0cxoxtfelys3ufx"
D = os.environ.get("TUYA_PROBE_DIR", os.path.expanduser("~/tuyaprobe"))
OUT = os.path.join(D, "switch_test.jsonl")
WATCH_S = 90


def log(rec):
    rec["ts"] = int(time.time() * 1000)
    with open(OUT, "a") as f:
        f.write(json.dumps(rec, separators=(",", ":")) + "\n")
    print(json.dumps(rec), flush=True)


def build():
    from tuya_sharing import Manager, SharingTokenListener
    st = json.load(open(os.path.join(D, "state.json")))
    ti = dict(st["token_info"])
    left = (ti["t"] + ti["expire_time"] * 1000 - time.time() * 1000) / 1000.0
    if left < 900:
        print("STOP: login token expires in %d s; let the monitor renew it first." % left)
        sys.exit(3)
    ti["expire_time"] = 10 ** 7  # in this copy only: the SDK can never decide to renew

    class NoSave(SharingTokenListener):
        def update_token(self, t):
            raise SystemExit("STOP: SDK tried to renew the token; refusing.")
    m = Manager(CLIENT_ID, st["user_code"], st["terminal_id"], st["endpoint"], ti, NoSave())
    m.update_device_cache()
    br = [d for d in m.device_map.values() if getattr(d, "product_id", "") == BREAKER_PRODUCT]
    if len(br) != 1:
        print("STOP: expected exactly one breaker, found %d" % len(br))
        sys.exit(3)
    return m, br[0], left


def state(m, dev_id):
    d = m.device_repository.query_devices_by_ids([dev_id])
    return d[0] if d else None


def snapshot(d):
    s = d.status
    return {"online": d.online, "switch": s.get("switch"), "fault": s.get("fault"), "leakage_test": s.get("leakagecurr_test"),
            "leakage_mA": s.get("leakage_current"), "freq": s.get("supply_frequency"), "phase_a": s.get("phase_a"),
            "balance": s.get("balance_energy"), "total": s.get("total_forward_energy")}


def checks(snap, want_from):
    bad = []
    if not snap["online"]:
        bad.append("offline")
    if snap["switch"] is not want_from:
        bad.append("switch is %r, expected %r before this step" % (snap["switch"], want_from))
    if snap["fault"] not in (0, None):
        bad.append("fault code %r" % snap["fault"])
    if snap["leakage_test"]:
        bad.append("leakage test active")
    return bad


def main():
    a = sys.argv[1:]
    if len(a) < 2 or a[0] not in ("precheck", "send") or a[1] not in ("off", "on"):
        print(__doc__); sys.exit(1)
    mode, direction = a[0], a[1]
    os.makedirs(D, mode=0o700, exist_ok=True)
    lk = os.open(os.path.join(D, "cmd.lock"), os.O_RDWR | os.O_CREAT, 0o600)
    try:
        fcntl.flock(lk, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        print("STOP: another switch test process is running"); sys.exit(3)
    m, dev, left = build()
    want_from = True if direction == "off" else False
    snap = snapshot(state(m, dev.id) or dev)
    log({"ev": "precheck", "dir": direction, "token_left_s": int(left), **snap})
    bad = checks(snap, want_from)
    if mode == "precheck":
        print("PRECHECK_OK" if not bad else "PRECHECK_BLOCKED: " + "; ".join(bad))
        return 0 if not bad else 2
    marker = os.path.join(D, "SENT_" + direction)
    if os.path.exists(marker):
        print("STOP: a %s command was already sent once; no automatic retry." % direction); return 4
    if direction == "on" and "--owner-confirmed-off-and-authorized" not in a:
        print("STOP: ON needs the owner's confirmation flag."); return 4
    if bad:
        print("STOP: not safe to send: " + "; ".join(bad)); return 2
    open(marker, "w").write(str(time.time()))  # blocks any second send, even after a crash
    value = (direction == "on")
    t0m = time.monotonic()
    log({"ev": "sending", "dir": direction})
    try:
        resp = m.customer_api.post("/v1.1/m/thing/%s/commands" % dev.id, None,
                                   {"commands": [{"code": "switch", "value": value}]})
        api_ms = int((time.monotonic() - t0m) * 1000)
        log({"ev": "api_response", "dir": direction, "ms": api_ms, "success": (resp or {}).get("success"),
             "result": (resp or {}).get("result"), "code": (resp or {}).get("code"), "msg": (resp or {}).get("msg")})
    except Exception as e:
        log({"ev": "api_error", "dir": direction, "err": type(e).__name__, "ms": int((time.monotonic() - t0m) * 1000)})
        print("STOP: command error; NOT retrying. State unknown until checked."); return 5
    confirmed = None
    last = None
    while time.monotonic() - t0m < WATCH_S:
        time.sleep(1.0)
        try:
            d = state(m, dev.id)
        except Exception as e:
            log({"ev": "poll_error", "err": type(e).__name__}); continue
        if d is None:
            continue
        sw = d.status.get("switch")
        el = int((time.monotonic() - t0m) * 1000)
        if sw != last:
            log({"ev": "state_seen", "switch": sw, "online": d.online, "fault": d.status.get("fault"), "elapsed_ms": el})
            last = sw
        if sw is value:
            confirmed = el
            break
    log({"ev": "result", "dir": direction, "rest_confirmed_ms": confirmed})
    print("RESULT %s: REST confirmed after %s ms" % (direction, confirmed) if confirmed is not None
          else "RESULT %s: NOT confirmed by REST within %d s; do not resend, investigate" % (direction, WATCH_S))
    return 0 if confirmed is not None else 6


if __name__ == "__main__":
    sys.exit(main())
