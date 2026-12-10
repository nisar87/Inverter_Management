"""CI: opens a batch sealed by the phone code (Kotlin, JVM unit test) with the intake (Python). Ephemeral test key from the build dir."""
import sys
from cryptography.hazmat.primitives import serialization
from maint.intake import open_batch

blob = open(sys.argv[1], "rb").read()
key = serialization.load_der_private_key(open(sys.argv[2], "rb").read(), password=None)
header, text = open_batch(blob, key)
assert header.get("alg") == "RSA-OAEP-256+A256GCM", header
assert "cross-check-line" in text, "content"
print("DIAG_CROSSCHECK ok lines=%d" % len(text.splitlines()))
