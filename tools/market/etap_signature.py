#!/usr/bin/env python3
"""Minimal Ed25519 verification + ETAP publisher proof payload (stdlib only)."""
from __future__ import annotations

import base64
import hashlib
import struct

P = 2**255 - 19
L = 2**252 + 27742317777372353535851937790883648493
D = (-121665 * pow(121666, P - 2, P)) % P
I = pow(2, (P - 1) // 4, P)
SPKI_PREFIX = bytes.fromhex("302a300506032b6570032100")


def _inv(value: int) -> int:
    return pow(value % P, P - 2, P)


def _recover_x(y: int, sign: int) -> int | None:
    if y >= P:
        return None
    x2 = (y * y - 1) * _inv(D * y * y + 1) % P
    if x2 == 0:
        return 0 if sign == 0 else None
    x = pow(x2, (P + 3) // 8, P)
    if (x * x - x2) % P != 0:
        x = x * I % P
    if (x * x - x2) % P != 0:
        return None
    if (x & 1) != sign:
        x = P - x
    return x


def _encode(point: tuple[int, int]) -> bytes:
    x, y = point
    return int.to_bytes(y | ((x & 1) << 255), 32, "little")


def _decode(data: bytes) -> tuple[int, int]:
    if len(data) != 32:
        raise ValueError("invalid Ed25519 point length")
    value = int.from_bytes(data, "little")
    sign = value >> 255
    y = value & ((1 << 255) - 1)
    x = _recover_x(y, sign)
    if x is None:
        raise ValueError("invalid Ed25519 point")
    return x, y


def _add(p: tuple[int, int], q: tuple[int, int]) -> tuple[int, int]:
    x1, y1 = p
    x2, y2 = q
    dxy = D * x1 * x2 * y1 * y2 % P
    return (
        (x1 * y2 + x2 * y1) * _inv(1 + dxy) % P,
        (y1 * y2 + x1 * x2) * _inv(1 - dxy) % P,
    )


def _scalar_mult(scalar: int, point: tuple[int, int]) -> tuple[int, int]:
    result = (0, 1)
    addend = point
    while scalar:
        if scalar & 1:
            result = _add(result, addend)
        addend = _add(addend, addend)
        scalar >>= 1
    return result


def _base() -> tuple[int, int]:
    y = 4 * _inv(5) % P
    x = _recover_x(y, 0)
    if x is None:
        raise ValueError("invalid Ed25519 base point")
    return x, y


BASE = _base()


def verify(public_key: bytes, message: bytes, signature: bytes) -> bool:
    if len(public_key) != 32 or len(signature) != 64:
        return False
    try:
        r_point = _decode(signature[:32])
        public_point = _decode(public_key)
        s = int.from_bytes(signature[32:], "little")
        if s >= L:
            return False
        k = int.from_bytes(hashlib.sha512(signature[:32] + public_key + message).digest(), "little") % L
        left = _scalar_mult(s, BASE)
        right = _add(r_point, _scalar_mult(k, public_point))
        return _encode(left) == _encode(right)
    except ValueError:
        return False


def payload(plugin_id: str, version: str, archive_digest: str, publisher: str) -> bytes:
    fields = ["ETA-ETAP-PUBLISHER-PROOF", "2", plugin_id, version, archive_digest, publisher]
    output = bytearray()
    for field in fields:
        encoded = field.encode("utf-8")
        output.extend(struct.pack(">I", len(encoded)))
        output.extend(encoded)
    return bytes(output)


def verify_proof(proof: dict, *, plugin_id: str, version: str, archive_digest: str, publisher: str,
                 public_key_base64: str) -> bool:
    try:
        spki = base64.b64decode(str(public_key_base64), validate=True)
        if len(spki) != len(SPKI_PREFIX) + 32 or not spki.startswith(SPKI_PREFIX):
            return False
        signature = base64.b64decode(str(proof.get("signatureBase64") or ""), validate=True)
    except Exception:  # noqa: BLE001
        return False
    message = payload(plugin_id, version, archive_digest, publisher)
    return verify(spki[len(SPKI_PREFIX):], message, signature)
