#!/usr/bin/env python3
"""One-command npm publishing for Eta plugins (.etap) and Skills.

The Eta market scanner discovers packages by keywords, so authors do not need
GitHub or a PR. `npm publish` requires a normal npm account and NPM_TOKEN.
"""
from __future__ import annotations

import argparse
import json
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

NPM_NAME_RE = re.compile(r"^(?:@[A-Za-z0-9._-]+/)?[A-Za-z0-9._~-]+$")
SLUG_RE = re.compile(r"^[a-z0-9][a-z0-9-]{1,63}$")
VERSION_RE = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?$")
SKILL_DIRS = {"references", "scripts", "assets", "templates", "examples"}
SKILL_TOP_FILES = {"SKILL.md", "LICENSE.txt", "NOTICE.txt"}


def read_etap_manifest(path: Path) -> dict:
    with zipfile.ZipFile(path) as archive:
        try:
            root = json.loads(archive.read("manifest.json").decode("utf-8"))
        except (KeyError, UnicodeError, json.JSONDecodeError) as exc:
            raise ValueError(f"无法读取 manifest.json：{exc}") from exc
    manifest = root.get("manifest")
    if not isinstance(manifest, dict) or not manifest.get("id") or not manifest.get("version"):
        raise ValueError("manifest.json 缺少 manifest.id 或 manifest.version")
    return manifest


def frontmatter(path: Path) -> dict[str, str]:
    text = path.read_text(encoding="utf-8", errors="replace")
    if not text.startswith("---"):
        return {}
    parts = text.split("---", 2)
    if len(parts) < 3:
        return {}
    result: dict[str, str] = {}
    for line in parts[1].splitlines():
        if ":" not in line or line.lstrip().startswith("#"):
            continue
        key, value = line.split(":", 1)
        key = key.strip()
        value = value.strip().strip('"').strip("'")
        if key in {"name", "description"} and value:
            result[key] = value
    return result


def copy_skill(destination: Path, source: Path) -> int:
    total = 0
    count = 0
    for path in sorted(source.rglob("*")):
        if path.is_dir():
            continue
        relative = path.relative_to(source).as_posix()
        if relative in {"package.json", "package-lock.json"} or relative.startswith(".") or "/." in relative:
            continue
        parts = relative.split("/")
        if parts[0] == "node_modules" or any(part == ".." for part in parts):
            continue
        if parts[0] not in SKILL_DIRS and relative not in SKILL_TOP_FILES:
            continue
        size = path.stat().st_size
        if size > 2 * 1024 * 1024:
            raise ValueError(f"Skill 文件过大（>2 MiB）：{relative}")
        total += size
        count += 1
        if total > 16 * 1024 * 1024 or count > 64:
            raise ValueError("Skill 超过 16 MiB 或 64 个文件上限")
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, target)
    if not (destination / "SKILL.md").is_file():
        raise ValueError("Skill 目录根必须有 SKILL.md")
    return total


def publish_npm(directory: Path, do_publish: bool) -> int:
    if not do_publish:
        print(f"已生成 npm 包目录：{directory}")
        print(f"人工核对后执行：cd {directory} && npm publish --access public --registry=https://registry.npmjs.org")
        print("发布后会进入 Eta npm 市场自动发现队列。")
        return 0
    if shutil.which("npm") is None:
        raise RuntimeError("未找到 npm，请先安装 Node.js/npm")
    completed = subprocess.run(
        ["npm", "publish", "--access", "public", "--registry=https://registry.npmjs.org"],
        cwd=directory,
    )
    if completed.returncode != 0:
        return completed.returncode
    print("npm 发布成功；Eta 市场扫描器会在下一轮自动收录。")
    return 0


def publish_plugin(args: argparse.Namespace) -> int:
    etap = args.etap.resolve()
    if not etap.is_file():
        raise ValueError(f"ETAP 包不存在：{etap}")
    manifest = read_etap_manifest(etap)
    version = args.version or str(manifest["version"])
    if not VERSION_RE.fullmatch(version):
        raise ValueError(f"版本号无效：{version}")
    package_name = args.package or str(manifest["id"])
    if not NPM_NAME_RE.fullmatch(package_name):
        raise ValueError(f"npm 包名无效：{package_name}")
    destination = (args.out or Path("dist") / "npm-plugin").resolve() / package_name.replace("/", "__")
    if destination.exists():
        shutil.rmtree(destination)
    destination.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(etap, destination / "eta.etap")
    summary = args.summary or str(manifest.get("description") or manifest.get("name") or package_name)
    tags = [item.strip() for item in (args.tags or "").split(",") if item.strip()]
    package_json = {
        "name": package_name,
        "version": version,
        "description": summary,
        "keywords": list(dict.fromkeys(["eta-plugin", "eta", "etap"] + tags)),
        "eta": {"etap": "eta.etap", "category": args.category or "extension"},
        "files": ["eta.etap", "README.md"],
        "license": "MIT",
    }
    if args.publisher_proof:
        proof_path = args.publisher_proof.resolve()
        proof = json.loads(proof_path.read_text(encoding="utf-8"))
        import hashlib
        digest = hashlib.sha256(etap.read_bytes()).hexdigest()
        publisher = str(proof.get("publisher") or "").strip()
        if proof.get("format") != 2 or proof.get("algorithm") != "Ed25519":
            raise ValueError("publisher-proof.json 不是兼容的 format 2 Ed25519 证明")
        if proof.get("pluginId") != manifest["id"] or proof.get("version") != version or proof.get("archiveDigest") != digest:
            raise ValueError("publisher-proof.json 与当前 .etap 的插件 ID、版本或 SHA-256 不一致；请重新签名")
        if not publisher or not proof.get("keyId") or not proof.get("signatureBase64"):
            raise ValueError("publisher-proof.json 缺少 publisher/keyId/signatureBase64")
        package_json["etaPublisher"] = publisher
        package_json["etaPublisherProof"] = {
            "keyId": str(proof["keyId"]),
            "signatureBase64": str(proof["signatureBase64"]),
        }
        package_json["files"].append("publisher-proof.json")
        shutil.copyfile(proof_path, destination / "publisher-proof.json")
    (destination / "package.json").write_text(json.dumps(package_json, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (destination / "README.md").write_text(
        f"# {manifest.get('name') or package_name}\n\n{summary}\n\n"
        "This is an Eta plugin package. Install it from the Eta plugin market after npm discovery.\n",
        encoding="utf-8",
    )
    return publish_npm(destination, args.publish)


def publish_skill(args: argparse.Namespace) -> int:
    source = args.directory.resolve()
    if not source.is_dir():
        raise ValueError(f"Skill 目录不存在：{source}")
    front = frontmatter(source / "SKILL.md")
    slug = args.slug or source.name.lower().replace("_", "-")
    slug = re.sub(r"[^a-z0-9-]+", "-", slug).strip("-")
    if not SLUG_RE.fullmatch(slug):
        raise ValueError(f"Skill slug 无效：{slug}")
    package_name = args.package or f"eta-skill-{slug}"
    if not NPM_NAME_RE.fullmatch(package_name):
        raise ValueError(f"npm 包名无效：{package_name}")
    version = args.version or "1.0.0"
    if not VERSION_RE.fullmatch(version):
        raise ValueError(f"版本号无效：{version}")
    destination = (args.out or Path("dist") / "npm-skill").resolve() / package_name.replace("/", "__")
    if destination.exists():
        shutil.rmtree(destination)
    destination.mkdir(parents=True, exist_ok=True)
    total = copy_skill(destination, source)
    description = args.description or front.get("description") or f"{front.get('name') or slug} skill"
    name = args.name or front.get("name") or slug
    tags = [item.strip() for item in (args.tags or "").split(",") if item.strip()]
    scenario = args.scenario or "general"
    eta_skill = {
        "id": slug,
        "slug": slug,
        "name": name,
        "skill": slug,
        "description": description,
        "scenario": scenario,
        "tags": tags,
        "language": args.language or "zh-CN",
        "author": args.author or "community",
    }
    package_json = {
        "name": package_name,
        "version": version,
        "description": description,
        "keywords": list(dict.fromkeys(["eta-skill", "eta", "skill"] + tags)),
        "etaSkill": eta_skill,
        "files": ["SKILL.md", "references", "scripts", "assets", "templates", "examples", "LICENSE.txt", "NOTICE.txt"],
        "license": "MIT",
    }
    (destination / "package.json").write_text(json.dumps(package_json, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Skill 打包完成：{slug}，{total} 字节")
    return publish_npm(destination, args.publish)


def main() -> int:
    parser = argparse.ArgumentParser(description="发布 Eta 插件或 Skill 到 npm，供市场自动收录")
    commands = parser.add_subparsers(dest="command", required=True)

    plugin = commands.add_parser("plugin", help="把 .etap 打成 npm 包并发布")
    plugin.add_argument("etap", type=Path)
    plugin.add_argument("--package", help="npm 包名；默认使用 manifest.id")
    plugin.add_argument("--version", help="默认使用 manifest.version")
    plugin.add_argument("--summary")
    plugin.add_argument("--category", default="extension")
    plugin.add_argument("--tags", help="逗号分隔标签")
    plugin.add_argument("--publisher-proof", type=Path, help="publisher.py sign 生成的证明文件")
    plugin.add_argument("--out", type=Path)
    plugin.add_argument("--publish", action="store_true", help="执行 npm publish")
    plugin.set_defaults(func=publish_plugin)

    skill = commands.add_parser("skill", help="把 Skill 目录打成 npm 包并发布")
    skill.add_argument("directory", type=Path)
    skill.add_argument("--slug")
    skill.add_argument("--package", help="npm 包名；默认 eta-skill-<slug>")
    skill.add_argument("--version", default="1.0.0")
    skill.add_argument("--name")
    skill.add_argument("--description")
    skill.add_argument("--scenario", default="general")
    skill.add_argument("--tags", help="逗号分隔标签")
    skill.add_argument("--author", default="community")
    skill.add_argument("--language", default="zh-CN")
    skill.add_argument("--out", type=Path)
    skill.add_argument("--publish", action="store_true", help="执行 npm publish")
    skill.set_defaults(func=publish_skill)

    args = parser.parse_args()
    try:
        return args.func(args)
    except Exception as exc:  # noqa: BLE001
        print(f"错误：{exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
