#!/usr/bin/env python3
"""Validate Eta upload/PR submissions and merge them into the market branch.

Layout on the default branch (main):

    submissions/plugins/<plugin-id>/eta.etap
    submissions/plugins/<plugin-id>/submission.json
    submissions/skills/<slug>/SKILL.md
    submissions/skills/<slug>/submission.json

The Eta app creates these files and opens a normal GitHub Pull Request.  Manual
contributors can also add them by hand and open a PR.  After the PR is merged
to main, the workflow imports the submissions into the generated `market`
branch; the npm/GitHub scanners preserve these curated entries.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import shutil
import sys
import urllib.parse
import zipfile
from datetime import datetime, timezone
from pathlib import Path

import scan_npm as npm

PLUGIN_PUBLISHER = "Eta 社区投稿"
SUBMISSION_HIGHLIGHT = "通过 Eta 上传 / Pull Request 投稿并经静态校验收录"
SKILL_PREFIX = "submissions/"
SKILL_SOURCE_ID = "submissions"
DEFAULT_CATEGORY = "extension"
ALLOWED_CATEGORY_RE = re.compile(r"^[a-z0-9][a-z0-9-]{1,39}$")
MAX_PLUGIN_FILES = 4
MAX_SUBMISSION_BYTES = 32 * 1024 * 1024


def log(message: str) -> None:
    print(message, flush=True)


def read_json(path: Path) -> dict:
    if not path.is_file():
        return {}
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise ValueError(f"submission.json 无法解析：{exc}") from exc
    return value if isinstance(value, dict) else {}


def safe_string(value: object, limit: int) -> str:
    if not isinstance(value, str):
        return ""
    return value.strip()[:limit]


def read_plugin_dir(directory: Path) -> dict:
    plugin_dir = directory.name
    if not npm.ID_RE.fullmatch(plugin_dir):
        raise ValueError(f"插件目录名不是合法 pluginId：{plugin_dir}")
    meta = read_json(directory / "submission.json")
    if meta.get("type") and meta.get("type") != "plugin":
        raise ValueError("submission.json 的 type 不是 plugin")
    etap_files = sorted(path for path in directory.iterdir() if path.is_file() and path.suffix.lower() == ".etap")
    if "eta.etap" in {p.name for p in etap_files}:
        etap_path = directory / "eta.etap"
    elif len(etap_files) == 1:
        etap_path = etap_files[0]
    else:
        raise ValueError("缺少 eta.etap，或存在多个 .etap 文件")
    if etap_path.stat().st_size <= 0 or etap_path.stat().st_size > npm.MAX_ETAP:
        raise ValueError("eta.etap 为空或超过 32 MiB")
    data = etap_path.read_bytes()
    try:
        with zipfile.ZipFile(directory / etap_path.name) as archive:
            root = json.loads(archive.read("manifest.json").decode("utf-8"))
    except Exception as exc:  # noqa: BLE001
        raise ValueError(f"eta.etap 缺少可读的 manifest.json：{exc}") from exc
    manifest = root.get("manifest") if isinstance(root, dict) else None
    if not isinstance(manifest, dict):
        raise ValueError("eta.etap 的 manifest.json 缺少 manifest 字段")
    version = str(manifest.get("version") or "").strip()
    info = npm.validate_etap(data, version)
    if info["id"] != plugin_dir:
        raise ValueError(f"目录名 {plugin_dir} 与 manifest.id {info['id']} 不一致")
    if meta.get("version") and str(meta["version"]).strip() != version:
        raise ValueError("submission.json 的 version 与 .etap 内版本不一致")
    tags = meta.get("tags") if isinstance(meta.get("tags"), list) else []
    tags = [safe_string(tag, 24) for tag in tags]
    tags = [tag for tag in dict.fromkeys(tags) if tag][:8]
    category = safe_string(meta.get("category"), 40)
    if not ALLOWED_CATEGORY_RE.fullmatch(category):
        category = DEFAULT_CATEGORY
    publisher = safe_string(meta.get("publisher"), 80) or PLUGIN_PUBLISHER
    proof = meta.get("publisherProof")
    if proof is not None:
        if not isinstance(proof, dict) or not str(proof.get("keyId") or "").strip() or not str(proof.get("signatureBase64") or "").strip():
            raise ValueError("submission.json 的 publisherProof 必须包含 keyId 与 signatureBase64")
        if publisher == PLUGIN_PUBLISHER:
            raise ValueError("附带 publisherProof 时必须在 submission.json 填写 publisher（与签名中的发布者名称一致）")
        proof = {"keyId": str(proof["keyId"]).strip(), "signatureBase64": str(proof["signatureBase64"]).strip()}
    return {
        "kind": "plugin",
        "dir": directory,
        "id": info["id"],
        "name": safe_string(meta.get("name"), 80) or info["name"] or info["id"],
        "version": version,
        "summary": safe_string(meta.get("summary"), 500) or info["summary"] or f"{info['name']}（Eta 社区投稿）",
        "author": safe_string(meta.get("author"), 60) or "community",
        "publisher": publisher,
        "publisherProof": proof,
        "tags": tags,
        "category": category,
        "data": data,
        "digest": hashlib.sha256(data).hexdigest(),
    }


def read_skill_dir(directory: Path) -> dict:
    slug = directory.name
    if not npm.SLUG_RE.fullmatch(slug):
        raise ValueError(f"Skill 目录名不是合法 slug：{slug}")
    meta = read_json(directory / "submission.json")
    if meta.get("type") and meta.get("type") != "skill":
        raise ValueError("submission.json 的 type 不是 skill")
    files: dict[str, bytes] = {}
    total = 0
    for path in sorted(directory.rglob("*")):
        if not path.is_file():
            continue
        relative = path.relative_to(directory).as_posix()
        if relative == "submission.json":
            continue
        if path.stat().st_size > 2 * 1024 * 1024:
            raise ValueError(f"Skill 文件过大（>2 MiB）：{relative}")
        content = path.read_bytes()
        total += len(content)
        if total > npm.MAX_SKILL_TOTAL or len(files) >= npm.MAX_SKILL_FILES:
            raise ValueError("Skill 超过 16 MiB 或 64 个文件上限")
        files[relative] = content
    cleaned = npm.clean_skill_files(files)
    if not cleaned:
        raise ValueError("Skill 缺少 SKILL.md 或文件结构不合法")
    info = npm.skill_metadata(meta, cleaned)
    version = safe_string(meta.get("version"), 60) or "1.0.0"
    if not npm.VERSION_RE.fullmatch(version):
        raise ValueError(f"Skill 版本号无效：{version}")
    tags = meta.get("tags") if isinstance(meta.get("tags"), list) else []
    tags = [safe_string(tag, 24) for tag in tags]
    tags = [tag for tag in dict.fromkeys(tags) if tag][:10]
    scenario = safe_string(meta.get("scenario"), 40) or "general"
    language = safe_string(meta.get("language"), 20) or "zh-CN"
    author = safe_string(meta.get("author"), 60) or "community"
    return {
        "kind": "skill",
        "dir": directory,
        "id": slug,
        "name": info["name"] or slug,
        "description": info["description"] or f"{slug}（Eta 社区投稿）",
        "version": version,
        "author": author,
        "tags": tags,
        "scenario": scenario,
        "language": language,
        "files": cleaned,
        "total_size": sum(len(content) for content in cleaned.values()),
    }


def collect_submissions(root: Path) -> tuple[list[dict], list[str]]:
    root = root.resolve()
    if not root.is_dir():
        return [], [f"submissions 目录不存在：{root}"]
    submissions: list[dict] = []
    errors: list[str] = []
    plugins_root = root / "plugins"
    if plugins_root.is_dir():
        for directory in sorted(plugins_root.iterdir()):
            if directory.is_dir() and not directory.name.startswith("."):
                try:
                    submissions.append(read_plugin_dir(directory))
                except Exception as exc:  # noqa: BLE001
                    errors.append(f"plugins/{directory.name}: {exc}")
    skills_root = root / "skills"
    if skills_root.is_dir():
        for directory in sorted(skills_root.iterdir()):
            if directory.is_dir() and not directory.name.startswith("."):
                try:
                    submissions.append(read_skill_dir(directory))
                except Exception as exc:  # noqa: BLE001
                    errors.append(f"skills/{directory.name}: {exc}")
    plugin_ids: set[str] = set()
    skill_ids: set[str] = set()
    for item in submissions:
        if item["kind"] == "plugin":
            if item["id"] in plugin_ids:
                errors.append(f"重复的插件提交：{item['id']}")
            plugin_ids.add(item["id"])
        else:
            if item["id"] in skill_ids:
                errors.append(f"重复的 Skill 提交：{item['id']}")
            skill_ids.add(item["id"])
    return submissions, errors


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def import_plugins(submissions: list[dict], repo_dir: Path, repository: str) -> list[str]:
    registry_path = repo_dir / "samples" / "plugins" / "registry.json"
    if not registry_path.is_file():
        raise ValueError(f"市场插件索引不存在：{registry_path}")
    document = json.loads(registry_path.read_text(encoding="utf-8"))
    candidates = [c for c in document.get("candidates", []) if isinstance(c, dict)]
    categories = document.get("categories") if isinstance(document.get("categories"), list) else []
    category_ids = {str(c.get("id")) for c in categories if isinstance(c, dict)}
    notes: list[str] = []
    community_root = repo_dir / "plugins" / "community"
    community_root.mkdir(parents=True, exist_ok=True)

    submitted = {item["id"]: item for item in submissions if item["kind"] == "plugin"}
    for plugin_id in submitted:
        target = community_root / plugin_id
        if target.exists():
            shutil.rmtree(target)
    # Drop previous community entries for submitted ids before re-adding fresh rows.
    kept = []
    for candidate in candidates:
        publisher = str((candidate.get("source") or {}).get("publisher") or "")
        plugin_id = str(candidate.get("pluginId") or "")
        highlights = [str(h) for h in (candidate.get("highlights") or [])]
        was_submission = publisher == PLUGIN_PUBLISHER or SUBMISSION_HIGHLIGHT in highlights or any(
            "Pull Request 投稿" in line or "Eta 上传" in line for line in highlights
        )
        if plugin_id in submitted and was_submission:
            continue
        kept.append(candidate)

    added: list[dict] = []
    for plugin_id in sorted(submitted):
        item = submitted[plugin_id]
        occupied = next((c for c in kept if str(c.get("pluginId")) == plugin_id), None)
        if occupied is not None:
            notes.append(f"跳过插件 {plugin_id}：市场已存在其他来源的同名插件（{(occupied.get('source') or {}).get('publisher')}）")
            continue
        target = community_root / plugin_id
        target.mkdir(parents=True, exist_ok=True)
        (target / "eta.etap").write_bytes(item["data"])
        raw_url = (
            f"https://raw.githubusercontent.com/{repository}/market/"
            f"plugins/community/{urllib.parse.quote(plugin_id, safe='')}/eta.etap"
        )
        category = item["category"] if item["category"] in category_ids else DEFAULT_CATEGORY
        tags = list(dict.fromkeys(["社区投稿", *item["tags"]]))[:8]
        publisher = item["publisher"]
        proof = None
        if item.get("publisherProof") is not None:
            publisher_keys = npm.load_publisher_keys(repo_dir)
            proof = npm.verify_package_proof(
                item["publisherProof"],
                package_name=plugin_id, plugin_id=plugin_id, version=item["version"],
                archive_digest=item["digest"], publisher=publisher, keys=publisher_keys,
            )
            if proof is None:
                raise ValueError(f"投稿 {plugin_id} 的发布者签名无法验证：公钥未在 market 分支 publisher_keys.json 登记、已吊销或发布者名称不一致")
        entry = {
            "pluginId": plugin_id,
            "name": item["name"],
            "version": item["version"],
            "archiveDigest": item["digest"],
            "source": {
                "kind": "remote",
                "reference": raw_url,
                "publisher": publisher,
            },
            "summary": item["summary"][:500],
            "category": category,
            "tags": tags,
            "highlights": [SUBMISSION_HIGHLIGHT + ("（发布者签名已验证）" if proof else "（发布者未签名）")],
            "setupHint": "安装后到插件管理启用，并按插件清单逐项授予能力。",
        }
        if proof is not None:
            entry["publisherProof"] = proof
        added.append(entry)
        log(f"plugin import ok: {plugin_id}@{item['version']} publisher={publisher} signed={proof is not None}")

    document["candidates"] = kept + sorted(added, key=lambda c: str(c.get("pluginId", "")))
    registry_path.write_text(json.dumps(document, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return notes


def import_skills(submissions: list[dict], repo_dir: Path, now: str) -> list[str]:
    index_path = repo_dir / "skills" / "index.json"
    if not index_path.is_file():
        raise ValueError(f"市场 Skill 索引不存在：{index_path}")
    document = json.loads(index_path.read_text(encoding="utf-8"))
    existing_items = [item for item in document.get("items", []) if isinstance(item, dict)]
    scenarios = [str(item) for item in document.get("scenarios", []) if isinstance(item, str)]
    submitted = {item["id"]: item for item in submissions if item["kind"] == "skill"}
    community_root = repo_dir / "skills" / "submissions"
    community_root.mkdir(parents=True, exist_ok=True)

    previous_by_id = {
        str(item.get("id")): item
        for item in existing_items
        if str(item.get("id", "")).startswith(SKILL_PREFIX)
    }
    kept = [item for item in existing_items if not str(item.get("id", "")).startswith(SKILL_PREFIX)]
    for slug in submitted:
        target = community_root / slug
        if target.exists():
            shutil.rmtree(target)

    notes: list[str] = []
    added: list[dict] = []
    for slug in sorted(submitted):
        item = submitted[slug]
        target = community_root / slug
        target.mkdir(parents=True, exist_ok=True)
        rows = []
        total_size = 0
        for relative, content in sorted(item["files"].items()):
            destination = target / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(content)
            total_size += len(content)
            rows.append({
                "path": relative,
                "size": len(content),
                "sha256": hashlib.sha256(content).hexdigest(),
            })
        scenario = item["scenario"] if item["scenario"] in scenarios else "general"
        tags = list(dict.fromkeys(["社区投稿", *item["tags"]]))[:10]
        item_id = f"{SKILL_PREFIX}{slug}"
        entry = {
            "id": item_id,
            "version": item["version"],
            "author": item["author"],
            "slug": slug,
            "name": item["name"],
            "skill": slug,
            "scenario": scenario,
            "description": item["description"][:500],
            "tags": tags,
            "language": item["language"],
            "path": f"skills/submissions/{slug}",
            "size": total_size,
            "files": rows,
            "updated_at": now,
        }
        previous = previous_by_id.get(item_id)
        if previous:
            comparable = {k: v for k, v in previous.items() if k != "updated_at"}
            if comparable == {k: v for k, v in entry.items() if k != "updated_at"} and previous.get("updated_at"):
                entry["updated_at"] = previous["updated_at"]
        added.append(entry)
        log(f"skill import ok: {item_id}@{item['version']}")

    final_items = kept + added
    document["items"] = final_items
    document["count"] = len(final_items)
    sources = document.get("sources") if isinstance(document.get("sources"), list) else []
    sources = [s for s in sources if not (isinstance(s, dict) and s.get("id") == SKILL_SOURCE_ID)]
    sources.append({
        "id": SKILL_SOURCE_ID,
        "repository": "Eta 上传 / Pull Request 投稿",
        "count": len(added),
        "license": "各投稿者自带许可证",
    })
    document["sources"] = sources
    index_path.write_text(json.dumps(document, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return notes


def run_validate(args: argparse.Namespace) -> int:
    submissions, errors = collect_submissions(args.submissions_dir)
    if errors:
        for error in errors:
            print(f"错误：{error}", file=sys.stderr)
        print(f"校验失败：{len(errors)} 个问题", file=sys.stderr)
        return 1
    if args.require_any and not submissions:
        print("错误：submissions 目录里没有可导入的插件或 Skill", file=sys.stderr)
        return 1
    print(f"校验通过：{len(submissions)} 个投稿")
    for item in submissions:
        if item["kind"] == "plugin":
            print(f"  plugin {item['id']}@{item['version']} ({item['name']})")
        else:
            print(f"  skill {item['id']}@{item['version']} ({item['name']}, {len(item['files'])} files)")
    return 0


def run_import(args: argparse.Namespace) -> int:
    submissions, errors = collect_submissions(args.submissions_dir)
    if errors:
        for error in errors:
            print(f"错误：{error}", file=sys.stderr)
        return 1
    if not submissions:
        log("no submissions to import")
        return 0
    repo_dir = args.repo_dir.resolve()
    notes = import_plugins(submissions, repo_dir, args.repository)
    notes.extend(import_skills(submissions, repo_dir, args.now or now_iso()))
    for note in notes:
        log(f"note: {note}")
    log(f"submissions imported: {len(submissions)}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Validate and import Eta upload submissions")
    sub = parser.add_subparsers(dest="command", required=True)

    validate = sub.add_parser("validate", help="校验 submissions 目录")
    validate.add_argument("--submissions-dir", type=Path, required=True)
    validate.add_argument("--require-any", action="store_true")
    validate.set_defaults(func=run_validate)

    iport = sub.add_parser("import", help="把 submissions 导入 market 分支目录")
    iport.add_argument("--submissions-dir", type=Path, required=True)
    iport.add_argument("--repo-dir", type=Path, required=True)
    iport.add_argument("--repository", default="xiangyang122485/ETA-AI")
    iport.add_argument("--now", default="")
    iport.set_defaults(func=run_import)

    args = parser.parse_args()
    try:
        return args.func(args)
    except Exception as exc:  # noqa: BLE001
        print(f"错误：{exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
