#!/usr/bin/env python3
"""Bidirectional Kotlin <-> Python Wire Contract v1 cryptographic interop test.

Verifies byte-level compatibility between:
  1. Kotlin :wire-crypto (BouncyCastle X25519 + HKDF-SHA256 + GZIP + AES-256-GCM + HMAC-SHA256)
  2. Python `cryptography` library
  3. Track A's `personal_ledger.crypto_envelope` & `docs/wire_contract_v1.json` (when present)
"""

from __future__ import annotations

import base64
import gzip
import hashlib
import hmac
import json
import os
import secrets
import subprocess
import sys
import tempfile
from pathlib import Path

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

HKDF_INFO = b"personal-ledger-raw-ingest-v1"
REPO_ROOT = Path(__file__).resolve().parent.parent


def b64u_encode(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def b64u_decode(text: str) -> bytes:
    pad = "=" * ((4 - len(text) % 4) % 4)
    return base64.urlsafe_b64decode(text + pad)


def py_hmac_sign(hmac_secret: bytes, ts: int, nonce_hex: str, raw_body: bytes) -> str:
    body_sha = hashlib.sha256(raw_body).hexdigest()
    signing = f"{ts}\n{nonce_hex}\n{body_sha}".encode("utf-8")
    return hmac.new(hmac_secret, signing, hashlib.sha256).hexdigest()


def py_derive_aes_key(shared: bytes, epk_raw: bytes, server_pub_raw: bytes) -> bytes:
    hkdf = HKDF(
        algorithm=hashes.SHA256(),
        length=32,
        salt=epk_raw + server_pub_raw,
        info=HKDF_INFO,
    )
    return hkdf.derive(shared)


def py_encrypt(
    plaintext_utf8: str,
    kid: str,
    server_pub_raw: bytes,
    hmac_secret: bytes,
    ts: int,
    nonce_hex: str,
) -> tuple[str, str]:
    eph_priv = X25519PrivateKey.generate()
    epk_raw = eph_priv.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw
    )
    shared = eph_priv.exchange(X25519PublicKey.from_public_bytes(server_pub_raw))
    aes_key = py_derive_aes_key(shared, epk_raw, server_pub_raw)
    aes_nonce = secrets.token_bytes(12)
    aad = f"v1:{kid}:{ts}:{nonce_hex}".encode("utf-8")
    gz_bytes = gzip.compress(plaintext_utf8.encode("utf-8"))
    ct = AESGCM(aes_key).encrypt(aes_nonce, gz_bytes, aad)

    envelope = {
        "v": 1,
        "kid": kid,
        "epk": b64u_encode(epk_raw),
        "nonce": b64u_encode(aes_nonce),
        "ct": b64u_encode(ct),
    }
    raw_body = json.dumps(envelope, ensure_ascii=False, separators=(",", ":"))
    sig = py_hmac_sign(hmac_secret, ts, nonce_hex, raw_body.encode("utf-8"))
    return raw_body, sig


def py_decrypt(
    raw_body: str,
    sig_hex: str,
    server_priv_raw: bytes,
    hmac_secret: bytes,
    ts: int,
    nonce_hex: str,
) -> str:
    expected_sig = py_hmac_sign(hmac_secret, ts, nonce_hex, raw_body.encode("utf-8"))
    assert hmac.compare_digest(expected_sig, sig_hex), f"HMAC mismatch: {expected_sig} != {sig_hex}"

    env = json.loads(raw_body)
    assert env["v"] == 1
    epk_raw = b64u_decode(env["epk"])
    aes_nonce = b64u_decode(env["nonce"])
    ct = b64u_decode(env["ct"])

    server_priv = X25519PrivateKey.from_private_bytes(server_priv_raw)
    server_pub_raw = server_priv.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw
    )
    shared = server_priv.exchange(X25519PublicKey.from_public_bytes(epk_raw))
    aes_key = py_derive_aes_key(shared, epk_raw, server_pub_raw)
    aad = f"v1:{env['kid']}:{ts}:{nonce_hex}".encode("utf-8")
    gz_plain = AESGCM(aes_key).decrypt(aes_nonce, ct, aad)
    return gzip.decompress(gz_plain).decode("utf-8")


def resolve_kotlin_classpath() -> str:
    cp_file = REPO_ROOT / "wire-crypto" / "build" / "interop-classpath.txt"
    java_bin = os.environ.get("JAVA_HOME", "/usr/lib/jvm/java-21-openjdk-amd64")
    env = os.environ.copy()
    env["JAVA_HOME"] = java_bin
    subprocess.run(
        [
            str(REPO_ROOT / "gradlew"),
            ":wire-crypto:jar",
            ":wire-crypto:writeInteropClasspath",
            "--no-daemon",
            "-q",
        ],
        cwd=REPO_ROOT,
        env=env,
        check=True,
    )
    return cp_file.read_text(encoding="utf-8").strip()


def run_kotlin_cli(classpath: str, mode: str, payload: dict) -> dict:
    java_home = os.environ.get("JAVA_HOME", "/usr/lib/jvm/java-21-openjdk-amd64")
    java_exe = str(Path(java_home) / "bin" / "java")
    with tempfile.TemporaryDirectory() as tmp:
        in_path = Path(tmp) / "in.json"
        out_path = Path(tmp) / "out.json"
        in_path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        subprocess.run(
            [
                java_exe,
                "-cp",
                classpath,
                "top.jwyihao.ledgercapture.crypto.WireInteropCli",
                mode,
                str(in_path),
                str(out_path),
            ],
            check=True,
        )
        return json.loads(out_path.read_text(encoding="utf-8"))


def main() -> None:
    classpath = resolve_kotlin_classpath()

    server_priv_obj = X25519PrivateKey.generate()
    server_priv_raw = server_priv_obj.private_bytes(
        serialization.Encoding.Raw,
        serialization.PrivateFormat.Raw,
        serialization.NoEncryption(),
    )
    server_pub_raw = server_priv_obj.public_key().public_bytes(
        serialization.Encoding.Raw,
        serialization.PublicFormat.Raw,
    )
    hmac_secret = secrets.token_bytes(32)
    kid = "k20261208-interop"
    bearer = secrets.token_hex(24)

    sample_batch = {
        "device_id": "android-interop-test",
        "sent_at_ms": 1796707663000,
        "events": [
            {
                "event_hash": hashlib.sha256(b"wechat-order-1").hexdigest(),
                "source": "auto_hook",
                "app_pkg": "com.tencent.mm",
                "captured_at_ms": 1796707660000,
                "raw_payload": '{"money":38.50,"shop":"瑞幸咖啡","item":"生椰拿铁"}',
                "meta": {"upstream_data_type": "DATA"},
                "attachment_b64": None,
                "attachment_mime": None,
            },
            {
                "event_hash": hashlib.sha256(b"taobao-shot-2").hexdigest(),
                "source": "screenshot",
                "app_pkg": "com.taobao.taobao",
                "captured_at_ms": 1796707661000,
                "raw_payload": '{"mime":"image/webp"}',
                "meta": {"trigger": "qs_tile"},
                "attachment_b64": b64u_encode(b"RIFF\x00\x00\x00\x00WEBPVP8 "),
                "attachment_mime": "image/webp",
            },
        ],
    }
    plaintext = json.dumps(sample_batch, ensure_ascii=False, separators=(",", ":"))

    # 1. Kotlin encrypt -> Python cryptography decrypt
    ts1 = 1796707665
    nonce1 = secrets.token_hex(16)
    kt_enc = run_kotlin_cli(
        classpath,
        "encrypt",
        {
            "plaintext_utf8": plaintext,
            "kid": kid,
            "server_pub": b64u_encode(server_pub_raw),
            "hmac_secret": b64u_encode(hmac_secret),
            "bearer_token": bearer,
            "timestamp": ts1,
            "nonce": nonce1,
        },
    )
    py_plain = py_decrypt(
        raw_body=kt_enc["raw_http_body_utf8"],
        sig_hex=kt_enc["headers"]["X-Signature"],
        server_priv_raw=server_priv_raw,
        hmac_secret=hmac_secret,
        ts=ts1,
        nonce_hex=nonce1,
    )
    assert json.loads(py_plain) == sample_batch
    print("[PASS] 1/4 Kotlin encrypt -> Python cryptography decrypt & HMAC verify")

    # 2. Python cryptography encrypt -> Kotlin decrypt
    ts2 = 1796707669
    nonce2 = secrets.token_hex(16)
    py_body, py_sig = py_encrypt(plaintext, kid, server_pub_raw, hmac_secret, ts2, nonce2)
    kt_dec = run_kotlin_cli(
        classpath,
        "decrypt",
        {
            "raw_http_body_utf8": py_body,
            "server_priv": b64u_encode(server_priv_raw),
            "hmac_secret": b64u_encode(hmac_secret),
            "timestamp": ts2,
            "nonce": nonce2,
            "signature": py_sig,
        },
    )
    assert kt_dec["hmac_ok"] is True
    assert json.loads(kt_dec["plaintext_utf8"]) == sample_batch
    print("[PASS] 2/4 Python cryptography encrypt -> Kotlin decrypt & HMAC verify")

    # 3. Optional Track A wire_contract_v1.json vector (set TRACK_A_REPO env var locally)
    track_a_env = os.environ.get("TRACK_A_REPO", "").strip()
    track_a_repo = Path(track_a_env) if track_a_env else None
    track_a_vector = (track_a_repo / "docs" / "wire_contract_v1.json") if track_a_repo else None
    has_vector = False
    if track_a_vector is not None:
        try:
            has_vector = track_a_vector.exists()
        except OSError:
            has_vector = False
    if has_vector:
        vec = json.loads(track_a_vector.read_text(encoding="utf-8"))
        kt_vec = run_kotlin_cli(
            classpath,
            "decrypt",
            {
                "raw_http_body_utf8": vec["raw_http_body_utf8"],
                "server_priv": vec["test_keys"]["server_priv_b64u"],
                "hmac_secret": vec["test_keys"]["hmac_secret_b64u"],
                "timestamp": int(vec["headers"]["X-Timestamp"]),
                "nonce": vec["headers"]["X-Nonce"],
                "signature": vec["headers"]["X-Signature"],
            },
        )
        assert kt_vec["hmac_ok"] is True
        assert kt_vec["plaintext_utf8"] == vec["intermediates"]["plaintext_utf8"]
        print("[PASS] 3/4 Track A wire_contract_v1.json -> Kotlin decrypt & HMAC verify")
    else:
        print("[SKIP] 3/4 Track A wire_contract_v1.json (set TRACK_A_REPO to enable)")

    # 4. Optional live import of Track A's personal_ledger.crypto_envelope
    has_track_a_py = False
    if track_a_repo is not None:
        try:
            has_track_a_py = (track_a_repo / "personal_ledger" / "crypto_envelope.py").exists()
        except OSError:
            has_track_a_py = False
    if has_track_a_py:
        sys.path.insert(0, str(track_a_repo))
        from personal_ledger.crypto_envelope import decrypt_envelope, verify_http_signature

        raw_bytes = kt_enc["raw_http_body_utf8"].encode("utf-8")
        assert verify_http_signature(
            hmac_secret,
            str(ts1),
            nonce1,
            raw_bytes,
            kt_enc["headers"]["X-Signature"],
        )
        opened = decrypt_envelope(
            json.loads(kt_enc["raw_http_body_utf8"]),
            server_priv_raw=server_priv_raw,
            expected_kid=kid,
            x_timestamp=str(ts1),
            x_nonce=nonce1,
        )
        assert opened == sample_batch
        print("[PASS] 4/4 Kotlin encrypt -> Track A personal_ledger.crypto_envelope.decrypt_envelope")
    else:
        print("[SKIP] 4/4 Track A personal_ledger repo (set TRACK_A_REPO to enable)")

    print("ALL CRYPTO INTEROP CHECKS PASSED!")


if __name__ == "__main__":
    main()
