#!/usr/bin/env python3
"""Generate an Eta ETAP registry catalog from local package metadata."""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import zipfile
from pathlib import Path

ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
VERSION_RE = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?$")
HTTPS_RE = re.compile(r"^https://[^\s]+$")


def read_manifest(package: Path) -> dict:
    with zipfile.ZipFile(package) as archive:
        try:
            raw = archive.read("manifest.json")
        except KeyError as exc:
            raise ValueError(f"缺少 manifest.json：{package}") from exc
    root = json.loads(raw.decode("utf-8"))
    manifest = root.get("manifest")
    if not isinstance(manifest, dict):
        raise ValueError(f"manifest.json 缺少 manifest 对象：{package}")
    return manifest


def candidate(package: Path, archive_url: str, publisher: str, summary: str) -> dict:
    if not HTTPS_RE.fullmatch(archive_url):
        raise ValueError("archive-url 必须是真实 HTTPS URL，不能填写本地路径或占位地址")
    manifest = read_manifest(package)
    plugin_id = manifest.get("id")
    version = manifest.get("version")
    name = manifest.get("name")
    if not isinstance(plugin_id, str) or not ID_RE.fullmatch(plugin_id):
        raise ValueError(f"插件 ID 无效：{plugin_id}")
    if not isinstance(version, str) or not VERSION_RE.fullmatch(version):
        raise ValueError(f"插件版本无效：{version}")
    if not isinstance(name, str) or not name.strip():
        raise ValueError("插件名称不能为空")
    return {
        "pluginId": plugin_id,
        "name": name,
        "version": version,
        "archiveDigest": hashlib.sha256(package.read_bytes()).hexdigest(),
        "source": {"kind": "remote", "reference": archive_url, "publisher": publisher},
        "summary": summary,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="生成 Eta ETAP schemaVersion=1 索引")
    parser.add_argument("--id", required=True, dest="catalog_id")
    parser.add_argument("--name", required=True, dest="catalog_name")
    parser.add_argument("--publisher", required=True)
    parser.add_argument("--catalog-url", required=True, help="索引文件自身的真实 HTTPS URL")
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--plugin", action="append", nargs=3, metavar=("ETAP", "HTTPS_URL", "SUMMARY"), default=[])
    args = parser.parse_args()
    if not ID_RE.fullmatch(args.catalog_id):
        parser.error("--id 格式无效")
    if not args.catalog_name.strip() or not args.publisher.strip():
        parser.error("--name 和 --publisher 不能为空")
    if not HTTPS_RE.fullmatch(args.catalog_url):
        parser.error("--catalog-url 必须是真实 HTTPS URL")
    candidates = [candidate(Path(package), url, args.publisher.strip(), summary) for package, url, summary in args.plugin]
    document = {
        "schemaVersion": 1,
        "id": args.catalog_id,
        "name": args.catalog_name.strip(),
        "source": {"kind": "remote", "reference": args.catalog_url, "publisher": args.publisher.strip()},
        "candidates": candidates,
    }
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(document, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"已生成索引：{args.out}（{len(candidates)} 个插件）")
    if not candidates:
        print("提示：这是合法的空索引；发布插件前必须为每个 --plugin 提供真实 HTTPS 下载地址。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
