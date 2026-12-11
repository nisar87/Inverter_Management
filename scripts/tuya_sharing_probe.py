#!/usr/bin/env python3
"""Read-only feasibility probe for the Tuya Device Sharing SDK (Smart Life QR login).

Not part of the app. Never sends a command to a device. Never prints tokens, local keys
or the user code. State (token) is kept in a 0600 file inside a temporary folder.

  probe.py login   <user_code>        show a QR code, wait for the owner to scan it
  probe.py inspect                    list devices and the data points of the breaker
  probe.py watch   <seconds> [poll]   listen to MQTT pushes, optionally compare with REST polls
"""
import json, os, sys, time, statistics, logging

# Home Assistant's registered public client. Feasibility test only; a product needs its own.
CLIENT_ID = "HA_3y9q4ak7g4ephrvke"
SCHEMA = "haauthorize"
BREAKER_PRODUCT = "u0cxoxtfelys3ufx"
STATE_DIR = os.environ.get("TUYA_PROBE_DIR", "/tmp/tuyaprobe")
STATE = os.path.join(STATE_DIR, "state.json")


def save_state(d):
    os.makedirs(STATE_DIR, mode=0o700, exist_ok=True)
    fd = os.open(STATE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(d, f)


def load_state():
    with open(STATE) as f:
        return json.load(f)


def cmd_login(user_code):
    from tuya_sharing import LoginControl
    import qrcode
    lc = LoginControl()
    r = lc.qr_code(CLIENT_ID, SCHEMA, user_code)
    if not r.get("success"):
        print("QR request failed: code=%s msg=%s" % (r.get("code"), r.get("msg")))
        return 2
    token = r["result"]["qrcode"]
    q = qrcode.QRCode(border=2, error_correction=qrcode.constants.ERROR_CORRECT_L)
    q.add_data("tuyaSmart--qrLogin?token=" + token)
    q.make()
    q.print_ascii(invert=True)
    print("SCAN_NOW: open Smart Life > scan this code. Waiting up to 180 s ...", flush=True)
    end = time.time() + 180
    while time.time() < end:
        ok, info = lc.login_result(token, CLIENT_ID, user_code)
        if ok:
            save_state({"user_code": user_code, "terminal_id": info["terminal_id"],
                        "endpoint": info["endpoint"],
                        "token_info": {k: info[k] for k in ("t", "uid", "expire_time", "access_token", "refresh_token")}})
            print("LOGIN_OK endpoint=%s expire_in_s=%s" % (info["endpoint"], info.get("expire_time")))
            return 0
        time.sleep(3)
    print("LOGIN_TIMEOUT (nothing was scanned)")
    return 3


def make_manager(listener=None):
    from tuya_sharing import Manager, SharingTokenListener
    st = load_state()

    class TL(SharingTokenListener):
        def update_token(self, token_info):
            st["token_info"] = {k: token_info[k] for k in ("t", "uid", "expire_time", "access_token", "refresh_token")}
            save_state(st)
            print("TOKEN_RENEWED at %s expire_time=%s" % (time.strftime("%H:%M:%S"), token_info.get("expire_time")), flush=True)

    m = Manager(CLIENT_ID, st["user_code"], st["terminal_id"], st["endpoint"], st["token_info"], TL())
    m.update_device_cache()
    return m


def short(d):
    return "..." + str(d)[-4:]


def breaker_devices(m):
    return [d for d in m.device_map.values() if getattr(d, "product_id", "") == BREAKER_PRODUCT]


def cmd_inspect():
    m = make_manager()
    print("DEVICES_ON_ACCOUNT:", len(m.device_map))
    for d in m.device_map.values():
        print("  id=%s product=%s category=%s online=%s" % (short(d.id), d.product_id, d.category, d.online))
    for d in breaker_devices(m):
        print("BREAKER id=%s category=%s online=%s" % (short(d.id), d.category, d.online))
        print(" STATUS (code: value):")
        for k, v in sorted(d.status.items()):
            print("   %s: %r" % (k, v))
        print(" FUNCTIONS (writable codes, NOT USED):", sorted(d.function.keys()))
        print(" STATUS_RANGE (code: spec):")
        for k, v in sorted(d.status_range.items()):
            print("   %s: type=%s values=%s" % (k, getattr(v, "type", "?"), getattr(v, "values", "?")))
    if not breaker_devices(m):
        print("NO_BREAKER_FOUND for product", BREAKER_PRODUCT)
    return 0


def cmd_watch(seconds, poll=0):
    from tuya_sharing import SharingDeviceListener
    events = []          # (t, code, value)
    last_vals = {}
    t0 = time.time()

    class L(SharingDeviceListener):
        def update_device(self, device, updated_status_properties=None, *a, **k):
            if getattr(device, "product_id", "") != BREAKER_PRODUCT:
                return
            now = time.time()
            changed = updated_status_properties or list(device.status.keys())
            for c in changed:
                v = device.status.get(c)
                events.append((now, c, v))
                print("PUSH %s +%ds %s=%r" % (time.strftime("%H:%M:%S"), now - t0, c, v), flush=True)
                last_vals[c] = v

        def add_device(self, device, *a, **k):
            pass

        def remove_device(self, device_id, *a, **k):
            pass

    if os.environ.get("TP_DEBUG"):
        logging.basicConfig(level=logging.DEBUG, format="DBG %(asctime)s %(name)s %(message)s")
        logging.getLogger("urllib3").setLevel(logging.WARNING)
    m = make_manager()
    m.add_device_listener(L())
    m.refresh_mq()
    mq = getattr(m, "mq", None)
    print("MQ_OBJECT:", type(mq).__name__, [a for a in dir(mq) if not a.startswith("__")][:25] if mq else None, flush=True)
    cl = getattr(mq, "mq_client", None) or getattr(mq, "client", None)
    if cl is not None:
        time.sleep(3)
        try:
            print("MQ_CONNECTED:", cl.is_connected(), flush=True)
        except Exception as e:
            print("MQ_CONNECTED_CHECK_ERROR", type(e).__name__, flush=True)
    for d in breaker_devices(m):
        last_vals.update(d.status)
    print("WATCHING %ds (poll=%ss). Breaker status at start: %d codes" % (seconds, poll, len(last_vals)), flush=True)
    next_poll = t0 + poll if poll else None
    mismatches = 0
    polls = 0
    while time.time() - t0 < seconds:
        time.sleep(1)
        if next_poll and time.time() >= next_poll:
            next_poll += poll
            try:
                m.update_device_cache()
                polls += 1
                for d in breaker_devices(m):
                    for c, v in d.status.items():
                        if c in last_vals and last_vals[c] != v:
                            mismatches += 1
                            print("REST_DIFFERS %s push=%r rest=%r" % (c, last_vals[c], v), flush=True)
                    last_vals.update(d.status)
            except Exception as e:
                print("REST_POLL_ERROR", type(e).__name__, flush=True)
    # summary
    print("SUMMARY events=%d rest_polls=%d rest_vs_push_mismatches=%d" % (len(events), polls, mismatches))
    by = {}
    for t, c, v in events:
        by.setdefault(c, []).append((t, v))
    for c, lst in sorted(by.items()):
        gaps = [b[0] - a[0] for a, b in zip(lst, lst[1:])]
        line = "  %s: n=%d" % (c, len(lst))
        if gaps:
            line += " gap_s min=%.0f med=%.0f max=%.0f" % (min(gaps), statistics.median(gaps), max(gaps))
        nums = [v for _, v in lst if isinstance(v, (int, float)) and not isinstance(v, bool)]
        drops = sum(1 for a, b in zip(nums, nums[1:]) if b < a)
        if any(w in c for w in ("energy", "ele", "total")):
            line += " counter_decreases=%d first=%s last=%s" % (drops, nums[0] if nums else None, nums[-1] if nums else None)
        print(line)
    return 0


if __name__ == "__main__":
    a = sys.argv[1:]
    if not a:
        print(__doc__)
        sys.exit(1)
    if a[0] == "login" and len(a) == 2:
        sys.exit(cmd_login(a[1]))
    if a[0] == "inspect":
        sys.exit(cmd_inspect())
    if a[0] == "watch" and len(a) >= 2:
        sys.exit(cmd_watch(int(a[1]), int(a[2]) if len(a) > 2 else 0))
    print(__doc__)
    sys.exit(1)
