"""M03 intake: fetch sealed diagnostic batches from the shared Drive folder, open them with the intake's private key, re-check
redaction, de-duplicate, and store them as daily JSONL files in the PRIVATE diagnostics repository.

Access model (nothing here uses the owner's Google sign-in):
  * The owner shares ONLY the "SolarMaster-diagnostics" folder with a dedicated Google service account, as Viewer.
    The archive folder and the credential-vault folder are never shared, so this account cannot read them.
  * The service-account key and the batch private key live only in the private repository's GitHub Secrets.
  * The maintenance agent reads the decrypted, redacted lines in that private repository; it never holds the private key,
    the service-account key, any installation credential or any vault/archive key.
"""
import base64, gzip, hashlib, io, json, os, re, struct, sys, time

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = b"SMD1"
NAME = re.compile(r"^diag-(\d{8}T\d{6})-([0-9a-f]{12})(-c)?\.smd$")
MAX_BATCH = 16 * 1024 * 1024

# Defence in depth: a line that still looks like it carries a credential is dropped (only counted), never stored.
CREDENTIAL_SHAPES = re.compile(
    r"-----BEGIN [A-Z ]*PRIVATE KEY-----|\b(?:ghp|gho|ghs|ghu)_[A-Za-z0-9]{30,}|\bgithub_pat_[A-Za-z0-9_]{40,}|\bsk-(?:proj-)?[A-Za-z0-9_-]{20,}"
    r"|\bAIza[0-9A-Za-z_-]{35}|\bya29\.[0-9A-Za-z_-]{20,}|(?i:bearer\s+[A-Za-z0-9._~+/=-]{20,})")


def open_batch(blob, private_key):
    """(header dict, text) or raises ValueError for anything damaged, altered or sealed for another key."""
    if len(blob) > MAX_BATCH or blob[:4] != MAGIC:
        raise ValueError("not a diagnostic batch")
    pos = 4
    (hl,) = struct.unpack(">H", blob[pos:pos + 2]); pos += 2
    header = blob[pos:pos + hl]; pos += hl
    (wl,) = struct.unpack(">H", blob[pos:pos + 2]); pos += 2
    wrapped = blob[pos:pos + wl]; pos += wl
    nonce = blob[pos:pos + 12]; pos += 12
    body = blob[pos:]
    try:
        key = private_key.decrypt(wrapped, padding.OAEP(mgf=padding.MGF1(hashes.SHA256()), algorithm=hashes.SHA256(), label=None))
        plain = AESGCM(key).decrypt(nonce, body, header)
    except Exception as e:  # wrong key or altered
        raise ValueError("batch does not open") from e
    with gzip.GzipFile(fileobj=io.BytesIO(plain)) as g:
        text = g.read(64 * 1024 * 1024 + 1)
    if len(text) > 64 * 1024 * 1024:
        raise ValueError("batch too large")
    return json.loads(header), text.decode("utf-8", "replace")


def load_private_key(pem_text):
    return serialization.load_pem_private_key(pem_text.encode(), password=None)


class Store:
    """The private repository's working tree: diagnostics/<day>.jsonl, ledger/batches.json (processed batch names)."""

    def __init__(self, root):
        self.root = root
        os.makedirs(os.path.join(root, "diagnostics"), exist_ok=True)
        os.makedirs(os.path.join(root, "ledger"), exist_ok=True)
        self.batches_file = os.path.join(root, "ledger", "batches.json")
        self.batches = {}
        if os.path.exists(self.batches_file):
            with open(self.batches_file) as f:
                self.batches = json.load(f)

    def save(self):
        tmp = self.batches_file + ".tmp"
        with open(tmp, "w") as f:
            json.dump(self.batches, f, indent=1, sort_keys=True)
        os.replace(tmp, self.batches_file)

    def seen_keys(self, day):
        path = os.path.join(self.root, "diagnostics", f"{day}.jsonl")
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


def ingest(store, items, private_key, now=None):
    """items: iterable of (name, bytes). Returns counts. A batch already processed is skipped; a line already stored is skipped."""
    stats = {"batches": 0, "skipped_batches": 0, "rejected_batches": 0, "lines": 0, "duplicate_lines": 0, "dropped_lines": 0, "critical": 0}
    pending = {}
    for name, blob in items:
        if not NAME.match(name):
            stats["rejected_batches"] += 1
            continue
        digest = hashlib.sha256(blob).hexdigest()
        if store.batches.get(name) in (digest, "rejected:" + digest):
            stats["skipped_batches"] += 1
            continue
        try:
            header, text = open_batch(blob, private_key)
        except ValueError:
            stats["rejected_batches"] += 1
            store.batches[name] = "rejected:" + digest
            continue
        lines = [l for l in text.splitlines() if l.strip()]
        head = json.loads(lines[0]).get("batch", {}) if lines else {}
        diag = re.sub(r"[^0-9a-f]", "", str(head.get("diag", "")))[:16]
        if head.get("critical"):
            stats["critical"] += 1
        meta = {"diag": diag, "batch": name, "app": head.get("app"), "droppedSegments": head.get("droppedSegments", 0), "droppedBatches": head.get("droppedBatches", 0)}
        for raw in lines[1:]:
            if CREDENTIAL_SHAPES.search(raw):
                stats["dropped_lines"] += 1
                continue
            try:
                o = json.loads(raw)
            except ValueError:
                stats["dropped_lines"] += 1
                continue
            o["diag"] = diag
            day = time.strftime("%Y-%m-%d", time.gmtime(int(o.get("ts", 0)) / 1000))
            key = (diag, o.get("session"), o.get("seq"))
            seen = pending.setdefault(day, (store.seen_keys(day), []))
            if key in seen[0]:
                stats["duplicate_lines"] += 1
                continue
            seen[0].add(key)
            seen[1].append(o)
            stats["lines"] += 1
        if meta["droppedSegments"] or meta["droppedBatches"]:
            day = time.strftime("%Y-%m-%d", time.gmtime((now or time.time())))
            pending.setdefault(day, (store.seen_keys(day), []))[1].append({"ts": int((now or time.time()) * 1000), "level": "WARN", "cat": "APP",
                "code": "diagnostics-lost", "fp": "diagnostics-lost", "diag": diag, "ctx": {"segments": meta["droppedSegments"], "batches": meta["droppedBatches"]}})
        store.batches[name] = digest
        stats["batches"] += 1
    for day, (_, rows) in pending.items():
        if not rows:
            continue
        rows.sort(key=lambda o: (o.get("ts", 0), o.get("seq", 0)))
        with open(os.path.join(store.root, "diagnostics", f"{day}.jsonl"), "a", encoding="utf-8") as f:
            for o in rows:
                f.write(json.dumps(o, sort_keys=True) + "\n")
    store.save()
    return stats


def drive_items(service_account_json, folder_name="SolarMaster-diagnostics", since_days=35):
    """Lists and downloads batches visible to the service account (read-only scope). Network: used only in the intake workflow."""
    from google.oauth2 import service_account  # installed only in the intake workflow
    from google.auth.transport.requests import AuthorizedSession
    creds = service_account.Credentials.from_service_account_info(json.loads(service_account_json),
                                                                 scopes=["https://www.googleapis.com/auth/drive.readonly"])
    s = AuthorizedSession(creds)
    api = "https://www.googleapis.com/drive/v3/files"

    def q(query, fields="nextPageToken,files(id,name,size,mimeType)"):
        token = None
        while True:
            r = s.get(api, params={"q": query, "fields": fields, "pageSize": 1000, "pageToken": token, "supportsAllDrives": "true",
                                   "includeItemsFromAllDrives": "true"}, timeout=60)
            r.raise_for_status()
            j = r.json()
            yield from j.get("files", [])
            token = j.get("nextPageToken")
            if not token:
                break

    roots = list(q(f"name = '{folder_name}' and mimeType = 'application/vnd.google-apps.folder' and trashed = false"))
    for root in roots:
        for phone in q(f"'{root['id']}' in parents and mimeType = 'application/vnd.google-apps.folder' and trashed = false"):
            for f in q(f"'{phone['id']}' in parents and trashed = false"):
                if not NAME.match(f["name"]) or int(f.get("size", 0)) > MAX_BATCH:
                    continue
                r = s.get(f"{api}/{f['id']}", params={"alt": "media"}, timeout=120)
                r.raise_for_status()
                yield f["name"], r.content


def main():
    root = sys.argv[1] if len(sys.argv) > 1 else "."
    key = load_private_key(os.environ["DIAG_PRIVATE_KEY"])
    stats = ingest(Store(root), drive_items(os.environ["GDRIVE_SA_JSON"]), key)
    print("INTAKE " + json.dumps(stats, sort_keys=True))


if __name__ == "__main__":
    main()
