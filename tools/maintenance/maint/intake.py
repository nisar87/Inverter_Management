"""M03 intake (audit item 5): fetch new sealed diagnostic batches from the shared Drive folder, verify and open them, validate every
line, and keep them OUTSIDE Git.

Access model (nothing here uses the owner's Google sign-in):
  * The owner shares ONLY the "SolarMaster-diagnostics" folder with a dedicated Google service account, as Viewer.
  * The service-account key and the batch private key live only in the private repository's GitHub Secrets, and are given to
    this code only after the workflow has checked that the code is the commit and tree the owner pinned.
  * Raw lines are kept in a rolling 30-day store that is NOT in Git (an expiring workflow artifact). Git holds only sanitized
    aggregates (ledger/observations.json, ledger/days.json), the device registry and the index of processed batches.

Trust: every batch must carry a valid signature by its phone's key; a phone's key is pinned the first time it appears and a batch
signed by another key for the same phone is refused. Names, identities, timestamps and every line's schema are checked. Diagnostic
content is DATA: free text is length-limited and never rendered into the maintenance queue.
"""
import base64, datetime, gzip, hashlib, io, json, os, re, struct, sys, time, urllib.parse, urllib.request

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, padding
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = b"SMD2"
NAME = re.compile(r"^diag-(\d{8}T\d{6})-([0-9a-f]{12})(-c)?\.smd$")
MAX_BATCH = 16 * 1024 * 1024
DAY_MS = 86_400_000
RAW_DAYS = 30            # raw lines kept outside Git
INDEX_DAYS = 45          # processed-batch index (Drive keeps batches 30 days)
LEVELS = {"INFO", "WARN", "ERROR", "CRITICAL"}
CATS = {"CRASH", "EXCEPTION", "PERF", "NET", "DB", "SYNC", "INVERTER", "TUYA", "AI", "BACKUP", "DECISION", "UPDATE", "APP"}
HEX = re.compile(r"^[0-9a-f]+$")
CODE = re.compile(r"^[A-Za-z0-9._\[\]-]{1,60}$")
FRAME = re.compile(r"^[A-Za-z0-9_.$<>-]{1,200}:-?\d{1,7}$")
TYPE = re.compile(r"^[A-Za-z0-9_.$]{1,200}$")

# Defence in depth: a line that still looks like it carries a credential is dropped (only counted), never stored.
CREDENTIAL_SHAPES = re.compile(
    r"-----BEGIN [A-Z ]*PRIVATE KEY-----|\b(?:ghp|gho|ghs|ghu)_[A-Za-z0-9]{30,}|\bgithub_pat_[A-Za-z0-9_]{40,}|\bsk-(?:proj-)?[A-Za-z0-9_-]{20,}"
    r"|\bAIza[0-9A-Za-z_-]{35}|\bya29\.[0-9A-Za-z_-]{20,}|(?i:bearer\s+[A-Za-z0-9._~+/=-]{20,})")


class Rejected(ValueError):
    pass


def open_batch(blob, private_key):
    """(header, text, device key id, device public key DER). Raises Rejected for anything unsigned, damaged, altered or foreign."""
    if len(blob) > MAX_BATCH or blob[:4] != MAGIC:
        raise Rejected("format")
    try:
        pos = 4
        (hl,) = struct.unpack(">H", blob[pos:pos + 2]); pos += 2
        header = blob[pos:pos + hl]; pos += hl
        (wl,) = struct.unpack(">H", blob[pos:pos + 2]); pos += 2
        wrapped = blob[pos:pos + wl]; pos += wl
        nonce = blob[pos:pos + 12]; pos += 12
        (bl,) = struct.unpack(">I", blob[pos:pos + 4]); pos += 4
        if not 16 <= bl <= MAX_BATCH:
            raise Rejected("length")
        body = blob[pos:pos + bl]; pos += bl
        signed = pos
        (sl,) = struct.unpack(">H", blob[pos:pos + 2]); pos += 2
        sig = blob[pos:pos + sl]; pos += sl
        if pos != len(blob) or len(body) != bl:
            raise Rejected("length")
        h = json.loads(header)
        pub_der = base64.b64decode(h["devicePub"], validate=True)
        pub = serialization.load_der_public_key(pub_der)
        if not isinstance(pub, ec.EllipticCurvePublicKey) or pub.curve.name != "secp256r1":
            raise Rejected("device key")
        pub.verify(sig, blob[:signed], ec.ECDSA(hashes.SHA256()))
    except Rejected:
        raise
    except (InvalidSignature, KeyError, ValueError, TypeError, struct.error) as e:
        raise Rejected("signature") from e
    try:
        key = private_key.decrypt(wrapped, padding.OAEP(mgf=padding.MGF1(hashes.SHA256()), algorithm=hashes.SHA256(), label=None))
        plain = AESGCM(key).decrypt(nonce, body, header)
        with gzip.GzipFile(fileobj=io.BytesIO(plain)) as g:
            text = g.read(64 * 1024 * 1024 + 1)
    except Exception as e:
        raise Rejected("decrypt") from e
    if len(text) > 64 * 1024 * 1024:
        raise Rejected("size")
    dkid = hashlib.sha256(base64.b64encode(pub_der)).hexdigest()[:12]
    return h, text, dkid, pub_der


def check_identity(name, header, text, now_ms):
    """The batch's name, header, content digest and time must all agree."""
    m = NAME.match(name)
    if not m:
        raise Rejected("name")
    if header.get("v") != 2 or header.get("name") != name:
        raise Rejected("header")
    diag = str(header.get("diag", ""))
    if not (len(diag) == 16 and HEX.match(diag)):
        raise Rejected("phone id")
    created = header.get("created")
    if not isinstance(created, int):
        raise Rejected("created")
    stamp = datetime.datetime.fromtimestamp(created / 1000, datetime.timezone.utc).strftime("%Y%m%dT%H%M%S")
    if stamp != m.group(1):
        raise Rejected("timestamp")
    if not (now_ms - 60 * DAY_MS <= created <= now_ms + DAY_MS):
        raise Rejected("time window")
    if hashlib.sha256(text).hexdigest()[:12] != m.group(2):
        raise Rejected("digest")
    if bool(m.group(3)) != bool(header.get("critical")):
        raise Rejected("critical flag")
    try:
        lines = text.decode("utf-8", "strict").splitlines()
        head = json.loads(lines[0])["batch"]
    except (IndexError, KeyError, ValueError, UnicodeDecodeError) as e:
        raise Rejected("batch head") from e
    if head.get("diag") != diag or head.get("created") != created or head.get("lines") != len(lines) - 1:
        raise Rejected("batch head")
    return diag, created, head, lines[1:]


def clean_line(raw, created, diag):
    """A validated copy of one line, or None. Unknown fields are dropped; text is bounded; nothing is interpreted."""
    if len(raw) > 32 * 1024 or CREDENTIAL_SHAPES.search(raw):
        return None
    try:
        o = json.loads(raw)
    except ValueError:
        return None
    if not isinstance(o, dict):
        return None
    ts, seq = o.get("ts"), o.get("seq")
    if not (isinstance(ts, int) and not isinstance(ts, bool) and isinstance(seq, int) and not isinstance(seq, bool) and seq >= 0):
        return None
    if not (created - 40 * DAY_MS <= ts <= created + 10 * 60_000):
        return None
    if o.get("level") not in LEVELS or o.get("cat") not in CATS:
        return None
    code, fp, session = o.get("code"), o.get("fp"), o.get("session")
    if not (isinstance(code, str) and CODE.match(code) and isinstance(fp, str) and len(fp) == 12 and HEX.match(fp)
            and isinstance(session, str) and len(session) == 12 and HEX.match(session)):
        return None
    b = o.get("build")
    out = {"v": 1, "ts": ts, "seq": seq, "level": o["level"], "cat": o["cat"], "code": code, "fp": fp, "session": session, "diag": diag,
           "build": b if isinstance(b, int) and not isinstance(b, bool) and 0 <= b < 10_000_000 else 0, "msg": str(o.get("msg", ""))[:300]}
    if isinstance(o.get("corr"), str) and re.match(r"^[a-z]{1,12}-[0-9a-f]{10}$", o["corr"]):
        out["corr"] = o["corr"]
    ctx = o.get("ctx")
    if isinstance(ctx, dict):
        out["ctx"] = {str(k)[:40]: (v if isinstance(v, (int, float, bool)) or v is None else str(v)[:200]) for k, v in list(ctx.items())[:24]}
    err = o.get("error")
    if isinstance(err, dict):
        e = {}
        if isinstance(err.get("type"), str) and TYPE.match(err["type"]):
            e["type"] = err["type"]
        if isinstance(err.get("at"), str) and FRAME.match(err["at"]):
            e["at"] = err["at"]
        if isinstance(err.get("stack"), list):
            e["stack"] = [f for f in err["stack"][:12] if isinstance(f, str) and FRAME.match(f)]
        if isinstance(err.get("chain"), list):
            e["chain"] = [{"type": c.get("type"), "msg": str(c.get("msg", ""))[:200]} for c in err["chain"][:4]
                          if isinstance(c, dict) and isinstance(c.get("type"), str) and TYPE.match(c["type"])]
        out["error"] = e
    return out


def load_json(path, default):
    if not os.path.exists(path):
        return default
    with open(path) as f:
        return json.load(f)


def save_json(path, obj):
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(obj, f, indent=1, sort_keys=True)
        f.flush(); os.fsync(f.fileno())
    os.replace(tmp, path)


class Store:
    """[ledger_root] is the Git working tree of the private repository; [raw] is the rolling store kept outside Git."""

    def __init__(self, ledger_root, raw_root):
        self.ledger = os.path.join(ledger_root, "ledger")
        self.raw = raw_root
        os.makedirs(self.ledger, exist_ok=True); os.makedirs(self.raw, exist_ok=True)
        self.index = load_json(os.path.join(self.ledger, "batches.json"), {})
        self.devices = load_json(os.path.join(self.ledger, "devices.json"), {})

    def seen_keys(self, day):
        path = os.path.join(self.raw, f"{day}.jsonl")
        keys = set()
        if os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                for line in f:
                    try:
                        o = json.loads(line)
                        keys.add((o.get("diag"), o.get("session"), o.get("seq")))
                    except ValueError:
                        pass
        return keys

    def known(self, name, md5):
        e = self.index.get(name)
        return e is not None and (md5 is None or e.get("md5") in (None, md5))

    def save(self, now_ms):
        cut = now_ms - INDEX_DAYS * DAY_MS
        self.index = {k: v for k, v in self.index.items() if v.get("at", now_ms) >= cut}
        save_json(os.path.join(self.ledger, "batches.json"), self.index)
        save_json(os.path.join(self.ledger, "devices.json"), self.devices)

    def prune_raw(self, now_ms):
        cut = datetime.datetime.fromtimestamp((now_ms - RAW_DAYS * DAY_MS) / 1000, datetime.timezone.utc).strftime("%Y-%m-%d")
        for f in os.listdir(self.raw):
            if f.endswith(".jsonl") and f[:10] < cut:
                os.remove(os.path.join(self.raw, f))


def ingest(store, items, private_key, now_ms=None):
    """items: iterable of (name, md5 or None, fetch()) — fetch() is only called for a batch not processed before.
    Returns (stats, new_lines). New lines are appended to the raw store, de-duplicated by phone, session and sequence."""
    now_ms = now_ms or int(time.time() * 1000)
    stats = {"batches": 0, "skipped_batches": 0, "rejected_batches": 0, "lines": 0, "duplicate_lines": 0, "invalid_lines": 0,
             "critical": 0, "new_devices": 0, "reasons": {}}
    new_lines, pending = [], {}
    for name, md5, fetch in items:
        if store.known(name, md5):
            stats["skipped_batches"] += 1
            continue
        pinned = None
        try:
            if not NAME.match(name):
                raise Rejected("name")
            header, text, dkid, _ = open_batch(fetch(), private_key)
            diag, created, head, lines = check_identity(name, header, text, now_ms)
            pinned = store.devices.get(diag)
            if pinned and pinned["dkid"] != dkid:
                raise Rejected("device key changed")
        except Rejected as r:
            stats["rejected_batches"] += 1
            stats["reasons"][str(r)] = stats["reasons"].get(str(r), 0) + 1
            if NAME.match(name):
                store.index[name] = {"md5": md5, "status": f"rejected:{r}", "at": now_ms}
            continue
        if not pinned:
            store.devices[diag] = {"dkid": dkid, "firstSeen": created}
            stats["new_devices"] += 1
        if header.get("critical"):
            stats["critical"] += 1
        for raw in lines:
            o = clean_line(raw, created, diag)
            if o is None:
                stats["invalid_lines"] += 1
                continue
            day = datetime.datetime.fromtimestamp(o["ts"] / 1000, datetime.timezone.utc).strftime("%Y-%m-%d")
            seen = pending.setdefault(day, (store.seen_keys(day), []))
            key = (diag, o["session"], o["seq"])
            if key in seen[0]:
                stats["duplicate_lines"] += 1
                continue
            seen[0].add(key); seen[1].append(o); new_lines.append(o)
            stats["lines"] += 1
        lost = {k: int(head.get(k) or 0) for k in ("droppedSegments", "droppedCritical", "droppedBatches")}
        if any(lost.values()):
            new_lines.append({"v": 1, "ts": created, "seq": -1, "level": "WARN", "cat": "APP", "code": "diagnostics-lost", "fp": "000000000000",
                              "session": "000000000000", "diag": diag, "build": 0, "msg": "", "ctx": lost})
        store.index[name] = {"md5": md5, "status": "ok", "at": now_ms}
        stats["batches"] += 1
    for day, (_, rows) in pending.items():
        if rows:
            rows.sort(key=lambda o: (o["ts"], o["seq"]))
            with open(os.path.join(store.raw, f"{day}.jsonl"), "a", encoding="utf-8") as f:
                for o in rows:
                    f.write(json.dumps(o, sort_keys=True) + "\n")
    store.prune_raw(now_ms)
    store.save(now_ms)
    return stats, new_lines


# ---- Google Drive, read-only, with the service account (no third-party Google library)

def _b64url(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def access_token(sa, now=None):
    now = int(now or time.time())
    claim = {"iss": sa["client_email"], "scope": "https://www.googleapis.com/auth/drive.readonly", "aud": "https://oauth2.googleapis.com/token",
             "iat": now, "exp": now + 3000}
    head = _b64url(json.dumps({"alg": "RS256", "typ": "JWT"}).encode()) + "." + _b64url(json.dumps(claim).encode())
    key = serialization.load_pem_private_key(sa["private_key"].encode(), password=None)
    sig = key.sign(head.encode(), padding.PKCS1v15(), hashes.SHA256())
    body = urllib.parse.urlencode({"grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion": head + "." + _b64url(sig)}).encode()
    with urllib.request.urlopen(urllib.request.Request("https://oauth2.googleapis.com/token", data=body), timeout=60) as r:
        return json.load(r)["access_token"]


def drive_items(token, folder_name="SolarMaster-diagnostics"):
    """(name, md5, fetch) for each batch visible to the service account. The listing carries each file's checksum, so a batch already
    processed is never downloaded again."""
    api = "https://www.googleapis.com/drive/v3/files"

    def get(url, params=None, raw=False):
        if params:
            url += "?" + urllib.parse.urlencode(params)
        req = urllib.request.Request(url, headers={"Authorization": f"Bearer {token}"})
        with urllib.request.urlopen(req, timeout=120) as r:
            data = r.read(MAX_BATCH + 1)
        if len(data) > MAX_BATCH:
            raise Rejected("size")
        return data if raw else json.loads(data)

    def q(query):
        page = None
        while True:
            p = {"q": query, "fields": "nextPageToken,files(id,name,size,md5Checksum)", "pageSize": 1000}
            if page:
                p["pageToken"] = page
            j = get(api, p)
            yield from j.get("files", [])
            page = j.get("nextPageToken")
            if not page:
                break

    for root in q(f"name = '{folder_name}' and mimeType = 'application/vnd.google-apps.folder' and trashed = false"):
        for phone in q(f"'{root['id']}' in parents and mimeType = 'application/vnd.google-apps.folder' and trashed = false"):
            for f in q(f"'{phone['id']}' in parents and trashed = false"):
                if int(f.get("size", 0)) > MAX_BATCH:
                    continue
                yield f["name"], f.get("md5Checksum"), (lambda fid=f["id"]: get(f"{api}/{fid}", {"alt": "media"}, raw=True))


def main():
    ledger_root, raw_root = sys.argv[1], sys.argv[2]
    key = serialization.load_pem_private_key(os.environ["DIAG_PRIVATE_KEY"].encode(), password=None)
    token = access_token(json.loads(os.environ["GDRIVE_SA_JSON"]))
    stats, new_lines = ingest(Store(ledger_root, raw_root), drive_items(token), key)
    from maint import triage
    triage.observe(ledger_root, new_lines)
    print("INTAKE " + json.dumps(stats, sort_keys=True))


if __name__ == "__main__":
    main()
