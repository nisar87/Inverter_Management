"""M02/M03 setup: makes the diagnostics key pair once, on the owner's computer.

  python3 -m maint.keygen diag-private.pem

Writes the PRIVATE key to the given file (mode 600) — paste it into the private diagnostics repository's secret DIAG_PRIVATE_KEY,
then delete the file. Prints the PUBLIC key for the public repository's variable DIAG_PUBLIC_KEY. Nothing else is written.
"""
import base64, os, sys
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa


def main(path):
    if os.path.exists(path):
        sys.exit(f"{path} exists; choose a new file name")
    k = rsa.generate_private_key(public_exponent=65537, key_size=3072)
    pem = k.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(pem)
    pub = k.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    print(f"Private key written to {path} (keep it secret; store it as DIAG_PRIVATE_KEY in the PRIVATE repository, then delete the file).")
    print("Public key for the public repository variable DIAG_PUBLIC_KEY:")
    print(base64.b64encode(pub).decode())


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "diag-private.pem")
