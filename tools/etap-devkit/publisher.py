#!/usr/bin/env python3
"""Ed25519 publisher signing for ETAP packages (zero third-party dependencies).

The proof format matches Eta's ``EtapPublisherProof`` verifier:
payload fields are length-prefixed UTF-8 strings (big-endian uint32 length):

    ETA-ETAP-PUBLISHER-PROOF
    2
    <manifest id>
    <manifest version>
    <sha256 of .etap archive>
    <publisher name>

Keys are stored as standard base64. The public key uses X.509 SubjectPublicKeyInfo
DER encoding (the same form imported by Eta's publisher trust key dialog).
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import secrets
import struct
import sys
import zipfile
from pathlib import Path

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


def _encode_point(point: tuple[int, int]) -> bytes:
    x, y = point
    return int.to_bytes(y | ((x & 1) << 255), 32, "little")


def _decode_point(data: bytes) -> tuple[int, int]:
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
    x3 = (x1 * y2 + x2 * y1) * _inv(1 + dxy) % P
    y3 = (y1 * y2 + x1 * x2) * _inv(1 - dxy) % P
    return x3, y3


def _scalar_mult(scalar: int, point: tuple[int, int]) -> tuple[int, int]:
    result = (0, 1)
    addend = point
    while scalar:
        if scalar & 1:
            result = _add(result, addend)
        addend = _add(addend, addend)
        scalar >>= 1
    return result


def _base_point() -> tuple[int, int]:
    y = 4 * _inv(5) % P
    x = _recover_x(y, 0)
    if x is None:
        raise ValueError("invalid Ed25519 base point")
    return x, y


BASE = _base_point()


def _clamp(seed: bytes) -> tuple[int, bytes]:
    digest = hashlib.sha512(seed).digest()
    scalar = int.from_bytes(digest[:32], "little")
    scalar &= (1 << 254) - 8
    scalar |= 1 << 254
    return scalar, digest[32:]


def public_key_from_seed(seed: bytes) -> bytes:
    if len(seed) != 32:
        raise ValueError("Ed25519 private seed must be 32 bytes")
    scalar, _ = _clamp(seed)
    return _encode_point(_scalar_mult(scalar, BASE))


def spki_from_public(public_key: bytes) -> bytes:
    if len(public_key) != 32:
        raise ValueError("Ed25519 public key must be 32 bytes")
    return SPKI_PREFIX + public_key


def public_from_spki(spki: bytes) -> bytes:
    if len(spki) != len(SPKI_PREFIX) + 32 or not spki.startswith(SPKI_PREFIX):
        raise ValueError("publicKeyBase64 must be an Ed25519 X.509 SPKI key")
    return spki[len(SPKI_PREFIX):]


def sign(seed: bytes, message: bytes) -> bytes:
    scalar, prefix = _clamp(seed)
    public = _encode_point(_scalar_mult(scalar, BASE))
    r = int.from_bytes(hashlib.sha512(prefix + message).digest(), "little") % L
    r_encoded = _encode_point(_scalar_mult(r, BASE))
    k = int.from_bytes(hashlib.sha512(r_encoded + public + message).digest(), "little") % L
    s = (r + k * scalar) % L
    return r_encoded + int.to_bytes(s, 32, "little")


def verify(public_key: bytes, message: bytes, signature: bytes) -> bool:
    if len(public_key) != 32 or len(signature) != 64:
        return False
    try:
        r_point = _decode_point(signature[:32])
        public_point = _decode_point(public_key)
        s = int.from_bytes(signature[32:], "little")
        if s >= L:
            return False
        k = int.from_bytes(hashlib.sha512(signature[:32] + public_key + message).digest(), "little") % L
        left = _scalar_mult(s, BASE)
        right = _add(r_point, _scalar_mult(k, public_point))
        return _encode_point(left) == _encode_point(right)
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


def read_etap(path: Path) -> tuple[str, str]:
    with zipfile.ZipFile(path) as archive:
        root = json.loads(archive.read("manifest.json").decode("utf-8"))
    manifest = root.get("manifest") if isinstance(root, dict) else None
    if not isinstance(manifest, dict):
        raise ValueError("manifest.json 缺少 manifest 对象")
    plugin_id = str(manifest.get("id") or "").strip()
    version = str(manifest.get("version") or "").strip()
    if not plugin_id or not version:
        raise ValueError("manifest 缺少 id 或 version")
    return plugin_id, version


def default_key_id(public_key_base64: str) -> str:
    return "ed25519-" + hashlib.sha256(public_key_base64.encode("utf-8")).hexdigest()[:16]


def _require_name(value: str) -> str:
    name = value.strip()
    if not name or len(name) > 120:
        raise ValueError("publisher 名称不能为空且不得超过 120 字符")
    return name


def keygen(out: Path, publisher: str) -> dict:
    publisher = _require_name(publisher)
    seed = secrets.token_bytes(32)
    public = public_key_from_seed(seed)
    public_b64 = base64.b64encode(spki_from_public(public)).decode("ascii")
    key_id = default_key_id(public_b64)
    private_doc = {
        "format": 2,
        "algorithm": "Ed25519",
        "keyId": key_id,
        "publisher": publisher,
        "privateKeyBase64": base64.b64encode(seed).decode("ascii"),
        "publicKeyBase64": public_b64,
    }
    public_doc = {k: private_doc[k] for k in ("format", "algorithm", "keyId", "publisher", "publicKeyBase64")}
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(private_doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    try:
        out.chmod(0o600)
    except OSError:
        pass
    public_out = out.with_name(out.stem + ".public.json")
    public_out.write_text(json.dumps(public_doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"私钥（务必保密，勿提交到 npm/Git）：{out}")
    print(f"公钥（可交给市场管理员加入 publisher_keys.json）：{public_out}")
    print(f"keyId: {key_id}")
    print(f"publisher: {publisher}")
    print(f"publicKeyBase64: {public_b64}")
    return private_doc


def load_private(path: Path) -> dict:
    doc = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(doc, dict) or doc.get("algorithm") != "Ed25519":
        raise ValueError("不是有效的 Ed25519 私钥文件")
    seed = base64.b64decode(str(doc.get("privateKeyBase64") or ""))
    if len(seed) != 32:
        raise ValueError("私钥种子长度无效")
    public_b64 = base64.b64encode(spki_from_public(public_key_from_seed(seed))).decode("ascii")
    if doc.get("publicKeyBase64") and doc["publicKeyBase64"] != public_b64:
        raise ValueError("私钥与公钥不匹配")
    return {
        "keyId": str(doc.get("keyId") or default_key_id(public_b64)),
        "publisher": str(doc.get("publisher") or ""),
        "seed": seed,
        "publicKeyBase64": public_b64,
    }


def sign_etap(etap: Path, key_path: Path, publisher_override: str | None, out: Path) -> dict:
    key = load_private(key_path)
    publisher = _require_name(publisher_override or key["publisher"])
    plugin_id, version = read_etap(etap)
    digest = hashlib.sha256(etap.read_bytes()).hexdigest()
    message = payload(plugin_id, version, digest, publisher)
    signature = sign(key["seed"], message)
    proof = {
        "format": 2,
        "algorithm": "Ed25519",
        "keyId": key["keyId"],
        "publisher": publisher,
        "publicKeyBase64": key["publicKeyBase64"],
        "pluginId": plugin_id,
        "version": version,
        "archiveDigest": digest,
        "signatureBase64": base64.b64encode(signature).decode("ascii"),
    }
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(proof, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"已签名：{etap}")
    print(f"证明文件：{out}")
    print(f"pluginId: {plugin_id} · version: {version} · publisher: {publisher}")
    print("将证明文件与私钥分开保存；私钥不要上传或提交。")
    return proof


def verify_etap(etap: Path, key_path: Path, proof_path: Path) -> bool:
    key = load_private(key_path)
    proof = json.loads(proof_path.read_text(encoding="utf-8"))
    plugin_id, version = read_etap(etap)
    digest = hashlib.sha256(etap.read_bytes()).hexdigest()
    publisher = _require_name(str(proof.get("publisher") or key["publisher"]))
    message = payload(plugin_id, version, digest, publisher)
    signature = base64.b64decode(str(proof.get("signatureBase64") or ""))
    spki = base64.b64decode(key["publicKeyBase64"])
    return proof.get("keyId") == key["keyId"] and verify(public_from_spki(spki), message, signature)


def main() -> int:
    parser = argparse.ArgumentParser(description="ETAP Ed25519 发布者签名工具")
    commands = parser.add_subparsers(dest="command", required=True)
    keygen_cmd = commands.add_parser("keygen", help="生成发布者 Ed25519 密钥对")
    keygen_cmd.add_argument("--publisher", required=True, help="市场展示的发布者名称")
    keygen_cmd.add_argument("--out", type=Path, default=Path("publisher-private.json"))
    sign_cmd = commands.add_parser("sign", help="为 .etap 生成 publisher-proof.json")
    sign_cmd.add_argument("etap", type=Path)
    sign_cmd.add_argument("--key", type=Path, required=True)
    sign_cmd.add_argument("--publisher", help="覆盖私钥文件中的发布者名称")
    sign_cmd.add_argument("--out", type=Path, default=Path("publisher-proof.json"))
    verify_cmd = commands.add_parser("verify", help="本地验证签名与包内容一致")
    verify_cmd.add_argument("etap", type=Path)
    verify_cmd.add_argument("--key", type=Path, required=True)
    verify_cmd.add_argument("--proof", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == "keygen":
            keygen(args.out, args.publisher)
            return 0
        if args.command == "sign":
            sign_etap(args.etap, args.key, args.publisher, args.out)
            return 0
        ok = verify_etap(args.etap, args.key, args.proof)
        print("验证通过" if ok else "验证失败：签名、发布者或包内容不匹配")
        return 0 if ok else 2
    except (OSError, ValueError, json.JSONDecodeError, zipfile.BadZipFile) as exc:
        print(f"失败：{exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
