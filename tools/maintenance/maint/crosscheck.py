"""CI: a batch sealed and signed by the phone code (Kotlin, JVM unit test) must open in the intake (Python). Ephemeral key in build/."""
import sys
from cryptography.hazmat.primitives import serialization
from maint.intake import open_batch

blob = open(sys.argv[1], "rb").read()
key = serialization.load_der_private_key(open(sys.argv[2], "rb").read(), password=None)
header, text, dkid, _ = open_batch(blob, key)
assert header.get("alg") == "RSA-OAEP-256+A256GCM+ES256", header
assert header.get("dkid") == dkid, "device key id"
assert b"cross-check-line" in text, "content"
altered = bytearray(blob); altered[-5] ^= 1
try:
    open_batch(bytes(altered), key); raise SystemExit("a forged signature was accepted")
except ValueError:
    pass
print("DIAG_CROSSCHECK ok signed-by=%s" % dkid)
