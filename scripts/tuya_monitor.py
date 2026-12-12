#!/usr/bin/env python3
"""Read-only Tuya Device Sharing monitor (feasibility). Not part of the app. Sends no commands.

  tuya_monitor.py run [poll_seconds]   REST-poll the breaker; log metrics; keep MQTT on the side
  tuya_monitor.py report               summarise the metrics log

Safety rules built in:
  * one instance only: an exclusive lock on STATE_DIR/lock (a second start exits at once)
  * this is the only process that may refresh the Tuya token; renewed tokens are saved
    atomically (temp file, fsync, rename) with mode 0600
  * state and logs live outside /tmp (default ~/tuyaprobe)
  * never prints tokens, local keys or the user code
"""
import fcntl, json, os, signal, sys, time, random, threading, statistics

CLIENT_ID = "HA_3y9q4ak7g4ephrvke"
BREAKER_PRODUCT = "u0cxoxtfelys3ufx"
STATE_DIR = os.environ.get("TUYA_PROBE_DIR", os.path.expanduser("~/tuyaprobe"))
STATE = os.path.join(STATE_DIR, "state.json")
METRICS = os.path.join(STATE_DIR, "metrics.jsonl")
LOCK = os.path.join(STATE_DIR, "lock")
KEYS = ("total_forward_energy", "balance_energy", "supply_frequency", "leakage_current", "switch", "fault", "phase_a")
COUNTERS = ("total_forward_energy", "charge_energy")  # balance_energy is a prepaid balance: it falls by design
STOP = False


def now_ms():
    return int(time.time() * 1000)


def save_state_atomic(d):
    os.makedirs(STATE_DIR, mode=0o700, exist_ok=True)
    tmp = STATE + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(d, f)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, STATE)
    dfd = os.open(STATE_DIR, os.O_RDONLY)
    try:
        os.fsync(dfd)
    finally:
        os.close(dfd)


def log(rec):
    rec["ts"] = now_ms()
    with open(METRICS, "a") as f:
        f.write(json.dumps(rec, separators=(",", ":")) + "\n")


def take_lock():
    os.makedirs(STATE_DIR, mode=0o700, exist_ok=True)
    fd = os.open(LOCK, os.O_RDWR | os.O_CREAT, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        print("ALREADY_RUNNING: another monitor holds the lock; exiting", flush=True)
        sys.exit(0)
    os.ftruncate(fd, 0)
    os.write(fd, str(os.getpid()).encode())
    return fd  # keep open for the life of the process


def cmd_run(poll):
    global STOP
    lock_fd = take_lock()
    from tuya_sharing import Manager, SharingTokenListener, SharingDeviceListener
    st = json.load(open(STATE))
    stats = {"mq_msgs": 0, "mq_dev_reports": 0, "renewals": 0}

    class TL(SharingTokenListener):
        def update_token(self, ti):
            old = st["token_info"]
            st["token_info"] = {k: ti[k] for k in ("t", "uid", "expire_time", "access_token", "refresh_token")}
            save_state_atomic(st)  # persisted before anything else uses it
            stats["renewals"] += 1
            log({"ev": "token_renewed", "old_exp_ms": old["t"] + old["expire_time"] * 1000,
                 "new_exp_ms": ti["t"] + ti["expire_time"] * 1000, "n": stats["renewals"]})
            print("TOKEN_RENEWED #%d %s" % (stats["renewals"], time.strftime("%H:%M:%S")), flush=True)

    class DL(SharingDeviceListener):
        def update_device(self, device, props=None, ts=None, *a, **k):
            if getattr(device, "product_id", "") == BREAKER_PRODUCT:
                stats["mq_dev_reports"] += 1
                pl = list(props or [])
                log({"ev": "mq_push", "props": pl, "v": {c: device.status.get(c) for c in pl if c in KEYS or c in COUNTERS}})

        def add_device(self, *a, **k): pass
        def remove_device(self, *a, **k): pass

    m = Manager(CLIENT_ID, st["user_code"], st["terminal_id"], st["endpoint"], st["token_info"], TL())
    ti = st["token_info"]
    log({"ev": "start", "pid": os.getpid(), "token_exp_ms": ti["t"] + ti["expire_time"] * 1000})
    m.update_device_cache()
    m.add_device_listener(DL())
    br = [d for d in m.device_map.values() if getattr(d, "product_id", "") == BREAKER_PRODUCT]
    for d in br:
        log({"ev": "device_flags", "set_up": getattr(d, "set_up", None), "support_local": getattr(d, "support_local", None),
             "online": d.online, "n_status": len(d.status)})
    for d in br:  # the SDK subscribes only devices flagged set_up; this breaker is not flagged (F5 finding)
        if not getattr(d, "set_up", False) and os.environ.get("TUYA_NO_FORCE_SUBSCRIBE") != "1":
            d.set_up = True
            log({"ev": "forced_subscribe", "support_local": getattr(d, "support_local", None)})
    m.refresh_mq()
    if m.mq is not None:  # count every raw MQTT message without storing payloads
        orig = m.on_message
        m.mq.message_listeners.discard(orig)

        def counting(msg, _o=orig):
            stats["mq_msgs"] += 1
            d = msg.get("data", {}) if isinstance(msg, dict) else {}
            log({"ev": "mq_raw", "protocol": msg.get("protocol") if isinstance(msg, dict) else None,
                 "biz": d.get("bizCode") if isinstance(d, dict) else None})
            _o(msg)
        m.mq.add_message_listener(counting)

    def stop(*_):
        global STOP
        STOP = True
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)

    prev = {}
    last_change = {}
    fails = 0
    print("MONITOR_RUNNING pid=%d poll=%ds log=%s" % (os.getpid(), poll, METRICS), flush=True)
    nxt = time.time()
    while not STOP:
        if time.time() >= nxt:
            t0 = time.time()
            try:
                m.update_device_cache()
                lat = int((time.time() - t0) * 1000)
                rec = {"ev": "rest", "ok": 1, "ms": lat, "chg": {}, "v": {}}
                found = False
                for d in m.device_map.values():
                    if getattr(d, "product_id", "") != BREAKER_PRODUCT:
                        continue
                    found = True
                    rec["online"] = d.online
                    for k in KEYS:
                        if k in d.status:
                            rec["v"][k] = d.status[k]
                    for k, v in d.status.items():
                        if k in prev and prev[k] != v:
                            rec["chg"][k] = 1
                            last_change[k] = time.time()
                        last_change.setdefault(k, time.time())
                        if k in COUNTERS and isinstance(v, (int, float)) and k in prev and isinstance(prev[k], (int, float)):
                            if v < prev[k]:
                                rec["anomaly"] = rec.get("anomaly", []) + [["decrease", k, prev[k], v]]
                            if v == 0 and prev[k] > 0:
                                rec["anomaly"] = rec.get("anomaly", []) + [["reset_to_zero", k, prev[k], v]]
                            if v - prev[k] > 500:
                                rec["anomaly"] = rec.get("anomaly", []) + [["jump", k, prev[k], v]]
                        prev[k] = v
                if not found:
                    rec["ok"] = 0
                    rec["err"] = "breaker_missing"
                rec["stale_s"] = {k: int(time.time() - last_change[k]) for k in ("total_forward_energy",) if k in last_change}
                log(rec)
                fails = 0 if rec["ok"] else fails + 1
            except Exception as e:
                fails += 1
                log({"ev": "rest", "ok": 0, "ms": int((time.time() - t0) * 1000), "err": type(e).__name__})
            back = min(poll * (2 ** min(fails, 4)), 900) if fails else poll
            nxt = time.time() + back * random.uniform(0.9, 1.1)
        time.sleep(1)
    log({"ev": "stop", "renewals": stats["renewals"], "mq_msgs": stats["mq_msgs"]})
    if m.mq:
        m.mq.stop()
    print("MONITOR_STOPPED", flush=True)
    return 0


def cmd_report():
    rows = [json.loads(l) for l in open(METRICS) if l.strip()]
    rest = [r for r in rows if r.get("ev") == "rest"]
    ok = [r for r in rest if r.get("ok")]
    print("window_h=%.2f" % ((rows[-1]["ts"] - rows[0]["ts"]) / 3.6e6 if rows else 0))
    print("rest_polls=%d ok=%d fail=%d success=%.2f%%" % (len(rest), len(ok), len(rest) - len(ok), 100.0 * len(ok) / max(1, len(rest))))
    if ok:
        ms = sorted(r["ms"] for r in ok)
        print("latency_ms median=%d p95=%d max=%d" % (statistics.median(ms), ms[int(len(ms) * .95) - 1], ms[-1]))
        keys = {}
        for r in ok:
            for k in r["chg"]:
                keys[k] = keys.get(k, 0) + 1
        print("changed_polls_by_code:", keys)
        print("max_stale_s_total_forward_energy:", max((r.get("stale_s", {}).get("total_forward_energy", 0) for r in ok), default=0))
    an = [(r["ts"], a) for r in rest for a in r.get("anomaly", [])]
    print("counter_anomalies=%d" % len(an), an[:5])
    ren = [r for r in rows if r.get("ev") == "token_renewed"]
    print("token_renewals=%d" % len(ren), [(r["n"], r["old_exp_ms"], r["new_exp_ms"]) for r in ren][:5])
    print("starts=%d stops=%d" % (sum(r.get("ev") == "start" for r in rows), sum(r.get("ev") == "stop" for r in rows)))
    print("mq_raw=%d mq_push=%d" % (sum(r.get("ev") == "mq_raw" for r in rows), sum(r.get("ev") == "mq_push" for r in rows)))
    gaps = [(b["ts"] - a["ts"]) / 1000 for a, b in zip(rest, rest[1:])]
    if gaps:
        print("poll_gap_s median=%d max=%d" % (statistics.median(gaps), max(gaps)))
    fl = [r for r in rows if r.get("ev") == "device_flags"]
    print("device_flags:", fl[-1] if fl else None)
    return 0


if __name__ == "__main__":
    a = sys.argv[1:]
    if a[:1] == ["run"]:
        sys.exit(cmd_run(int(a[1]) if len(a) > 1 else 120))
    if a[:1] == ["report"]:
        sys.exit(cmd_report())
    print(__doc__)
    sys.exit(1)
