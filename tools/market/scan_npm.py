#!/usr/bin/env python3
"""Scan npm for community Eta plugins/skills and update the market branch files.

No server is required: developers publish an npm package with `eta-plugin` or
`eta-skill` keywords, and this scheduled scanner validates and indexes it.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import re
import shutil
import sys
import tarfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from datetime import datetime, timezone
from pathlib import Path

NPM_REGISTRY = "https://registry.npmmirror.com"
NPM_FALLBACK = "https://registry.npmjs.org"
AUTO_PUBLISHER = "Eta npm 社区"
ETA_KEYWORDS = {"eta-x", "eta-ai", "eta_ai", "etax", "etaai", "eta_x"}
PLUGIN_KEYWORDS = {"eta-plugin", "eta-plugins", "eta_plugin", "eta-etap", "etap"} | ETA_KEYWORDS
SKILL_KEYWORDS = {"eta-skill", "eta-skills", "eta_skill", "eta-skill-package"} | ETA_KEYWORDS
PLUGIN_QUERIES = [
    "keywords:eta-plugin", "keywords:eta-plugins", "keywords:eta-etap", "keywords:etap",
    "keywords:eta-x", "keywords:eta-ai", "keywords:etax", "keywords:etaai",
    "eta-plugin", "eta plugin", "eta 插件", "eta插件", "etap plugin", "etap 插件",
    "eta x", "eta-x", "eta_x", "etax", "eta ai", "eta-ai", "eta_ai", "etaai",
]
SKILL_QUERIES = [
    "keywords:eta-skill", "keywords:eta-skills", "keywords:eta-skill-package",
    "keywords:eta-x", "keywords:eta-ai", "keywords:etax", "keywords:etaai",
    "eta-skill", "eta skill", "eta 技能", "eta技能",
    "eta x", "eta-x", "eta_x", "etax", "eta ai", "eta-ai", "eta_ai", "etaai",
]
ETA_SIGNAL = re.compile(
    r"(?<![a-z0-9])(?:etax|etaai|etap|eta-plugin|eta-skill|eta[\s._\-/·]*(?:x|ai))(?:[\s._\-]*(?:plugin|skill))?(?![a-z0-9])",
    re.IGNORECASE,
)
MAX_TARBALL = 32 * 1024 * 1024
MAX_ETAP = 32 * 1024 * 1024
MAX_EXPANDED = 64 * 1024 * 1024
MAX_SKILL_TOTAL = 16 * 1024 * 1024
MAX_SKILL_FILES = 64
ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
SLUG_RE = re.compile(r"^[a-z0-9][a-z0-9-]{1,63}$")
VERSION_RE = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?$")
ENTRY_RE = re.compile(r"^[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*\.etap$")


def log(message: str) -> None:
    print(message, flush=True)


def fetch(url: str, limit: int = MAX_TARBALL) -> bytes:
    last: Exception | None = None
    for host in (NPM_REGISTRY, NPM_FALLBACK):
        target = url.replace(NPM_REGISTRY, host).replace(NPM_FALLBACK, host)
        for attempt in range(2):
            try:
                request = urllib.request.Request(
                    target,
                    headers={"User-Agent": "EtaMarketScanner/1.0", "Accept": "*/*"},
                )
                with urllib.request.urlopen(request, timeout=30) as response:
                    chunks = bytearray()
                    while True:
                        chunk = response.read(64 * 1024)
                        if not chunk:
                            break
                        chunks.extend(chunk)
                        if len(chunks) > limit:
                            raise ValueError("response_too_large")
                    return bytes(chunks)
            except Exception as exc:  # noqa: BLE001 - network failure is expected
                last = exc
                if attempt == 0:
                    time.sleep(0.4)
    raise RuntimeError(f"fetch failed: {url}: {last}")


def is_eta_signal(*values: object) -> bool:
    for value in values:
        if isinstance(value, str) and ETA_SIGNAL.search(value):
            return True
        if isinstance(value, (list, tuple)) and any(is_eta_signal(item) for item in value):
            return True
        if isinstance(value, dict) and any(is_eta_signal(item) for item in value.values()):
            return True
    return False


def search_packages(queries: list[str], limit: int = 160) -> list[dict]:
    """Run multiple npm search queries and keep every distinct Eta-signalled package."""
    rows: list[dict] = []
    seen: set[str] = set()
    for query_text in queries:
        query = urllib.parse.urlencode({"text": query_text, "size": "250"})
        try:
            payload = json.loads(fetch(f"{NPM_REGISTRY}/-/v1/search?{query}", 4 * 1024 * 1024).decode("utf-8"))
        except Exception as exc:  # noqa: BLE001
            log(f"search skip: {query_text}: {exc}")
            continue
        for item in payload.get("objects", []):
            package = item.get("package") if isinstance(item, dict) else None
            if not isinstance(package, dict):
                continue
            name = str(package.get("name") or "").strip()
            version = str(package.get("version") or "").strip()
            if not name or not version or name in seen:
                continue
            keywords = package.get("keywords") or []
            if isinstance(keywords, str):
                keywords = [keywords]
            keywords_lower = {str(k).strip().lower() for k in keywords}
            signal = bool(keywords_lower & (PLUGIN_KEYWORDS | SKILL_KEYWORDS)) or is_eta_signal(
                name, package.get("description"), package.get("displayName"), package.get("eta"),
                package.get("etaPlugin"), package.get("etaSkill"), package.get("etap"),
            )
            if not signal:
                continue
            seen.add(name)
            rows.append({"name": name, "version": version, "package": package, "matched_by": query_text})
            if len(rows) >= limit:
                return rows
    return rows

def fetch_packument(name: str, version: str) -> dict:
    encoded = urllib.parse.quote(name, safe="")
    return json.loads(fetch(f"{NPM_REGISTRY}/{encoded}/{urllib.parse.quote(version, safe='')}", 8 * 1024 * 1024).decode("utf-8"))


def safe_extract_tar(data: bytes, limit: int) -> dict[str, bytes]:
    files: dict[str, bytes] = {}
    total = 0
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as archive:
        for member in archive.getmembers():
            if not member.isfile():
                continue
            name = member.name.replace("\\", "/")
            while name.startswith("./"):
                name = name[2:]
            parts = [part for part in name.split("/") if part not in ("", ".")]
            if not parts or any(part == ".." for part in parts):
                continue
            if parts[0] == "package":
                parts = parts[1:]
            if not parts:
                continue
            relative = "/".join(parts)
            if member.size < 0 or member.size > limit or total + member.size > limit:
                raise ValueError("archive_too_large")
            extracted = archive.extractfile(member)
            if extracted is None:
                continue
            content = extracted.read()
            total += len(content)
            if total > limit:
                raise ValueError("archive_too_large")
            files[relative] = content
    return files


def validate_etap(data: bytes, expected_version: str) -> dict:
    if len(data) > MAX_ETAP:
        raise ValueError("etap_too_large")
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        expanded = sum(info.file_size for info in archive.infolist())
        if expanded > MAX_EXPANDED:
            raise ValueError("etap_expanded_too_large")
        for info in archive.infolist():
            name = info.filename.replace("\\", "/")
            if name.startswith("/") or any(part == ".." for part in name.split("/")):
                raise ValueError("etap_unsafe_path")
        raw = archive.read("manifest.json")
    root = json.loads(raw.decode("utf-8"))
    manifest = root.get("manifest")
    if not isinstance(manifest, dict):
        raise ValueError("etap_manifest_missing")
    plugin_id = str(manifest.get("id") or "").strip()
    version = str(manifest.get("version") or "").strip()
    name = str(manifest.get("name") or "").strip()
    if not ID_RE.fullmatch(plugin_id) or not VERSION_RE.fullmatch(version) or not name:
        raise ValueError("etap_manifest_invalid")
    if version != expected_version:
        raise ValueError("etap_version_mismatch")
    return {"id": plugin_id, "version": version, "name": name, "summary": str(manifest.get("description") or "").strip()}


def npm_reference(name: str, version: str, entry: str) -> str:
    return (
        f"npm+https://registry.npmmirror.com/{urllib.parse.quote(name, safe='')}/"
        f"{urllib.parse.quote(version, safe='')}?entry={urllib.parse.quote(entry, safe='')}"
    )


def package_signal(package_json: dict, meta: dict, extra: dict | None = None) -> bool:
    keywords = package_json.get("keywords") or meta.get("keywords") or []
    if isinstance(keywords, str):
        keywords = [keywords]
    keywords_lower = {str(k).strip().lower() for k in keywords}
    if keywords_lower & (PLUGIN_KEYWORDS | SKILL_KEYWORDS):
        return True
    eta = package_json.get("eta") if isinstance(package_json.get("eta"), dict) else meta.get("eta")
    if isinstance(eta, dict) and any(eta.get(k) for k in ("etap", "entry", "plugin", "skill", "id", "name")):
        return True
    if package_json.get("etap") or package_json.get("etaPlugin") or package_json.get("etaSkill"):
        return True
    if extra and any(extra.get(k) for k in ("eta", "etap", "etaPlugin", "etaSkill")):
        return True
    return is_eta_signal(
        package_json.get("name"), package_json.get("description"), package_json.get("displayName"),
        package_json.get("homepage"), package_json.get("author"), package_json.get("etaCategory"),
        meta.get("name"), meta.get("description"), meta.get("displayName"),
    )


def manifest_entry(meta: dict, package_json: dict) -> str:
    candidates: list[str] = []
    for source in (package_json, meta):
        if not isinstance(source, dict):
            continue
        for key in ("eta", "etaPlugin", "etapPlugin"):
            block = source.get(key)
            if isinstance(block, dict):
                for field in ("etap", "entry", "file", "path"):
                    value = block.get(field)
                    if isinstance(value, str) and value.strip():
                        candidates.append(value.strip())
        for field in ("etap", "etapEntry", "etaEntry", "entry"):
            value = source.get(field)
            if isinstance(value, str) and value.strip():
                candidates.append(value.strip())
    for value in candidates:
        cleaned = value.lstrip("./")
        if ENTRY_RE.fullmatch(cleaned):
            return cleaned
    return "eta.etap"

def scan_plugins(rows: list[dict], categories: list[dict], existing: list[dict]) -> list[dict]:
    curated_ids = {
        str(item.get("pluginId"))
        for item in existing
        if (item.get("source") or {}).get("publisher") != AUTO_PUBLISHER
        and isinstance(item.get("source"), dict)
    }
    # Also keep curated entries when a legacy publisher label differs from the auto label.
    curated_ids |= set()
    results: list[dict] = []
    seen_ids: set[str] = set()
    for row in rows[:140]:
        name = row["name"]
        version = row["version"]
        if not VERSION_RE.fullmatch(version):
            continue
        try:
            meta = fetch_packument(name, version)
            tarball_url = (((meta.get("dist") or {}).get("tarball")) or "").strip()
            if not tarball_url:
                raise ValueError("dist_tarball_missing")
            files = safe_extract_tar(fetch(tarball_url), MAX_TARBALL)
            package_json = json.loads(files.get("package.json", b"{}").decode("utf-8"))
            readme_text = files.get("README.md", b"")[:32_000].decode("utf-8", "replace")
            signal = package_signal(package_json, meta, row.get("package")) or is_eta_signal(readme_text)
            if not signal:
                raise ValueError("not_declared_as_eta_plugin")
            entry = manifest_entry(meta, package_json)
            if not ENTRY_RE.fullmatch(entry):
                raise ValueError("etap_entry_name_invalid")
            # npm may preserve the package.json path under the package root.
            etap_bytes = files.get(entry)
            if etap_bytes is None:
                # Accept any single .etap shipped at package root or one level deep.
                candidates = sorted(path for path in files if path.endswith(".etap"))
                if len(candidates) == 1:
                    entry = candidates[0]
                    etap_bytes = files[entry]
                else:
                    raise ValueError("etap_entry_missing")
            info = validate_etap(etap_bytes, version)
            if info["id"] in curated_ids or info["id"] in seen_ids:
                continue
            seen_ids.add(info["id"])
            keywords = [str(k).strip() for k in (package_json.get("keywords") or []) if str(k).strip()]
            tags = [k for k in keywords if k.lower() not in {"eta", "etap", *PLUGIN_KEYWORDS}]
            tags = list(dict.fromkeys(tags))[:8]
            summary = str(package_json.get("description") or meta.get("description") or info["summary"] or "").strip()
            category = "extension"
            requested_category = str(package_json.get("etaCategory") or "").strip()
            if requested_category and any(c.get("id") == requested_category for c in categories):
                category = requested_category
            entry_url = urllib.parse.quote(entry, safe="")
            results.append({
                "pluginId": info["id"],
                "name": info["name"] or name,
                "version": version,
                "archiveDigest": hashlib.sha256(etap_bytes).hexdigest(),
                "source": {
                    "kind": "npm",
                    "reference": npm_reference(name, version, entry),
                    "publisher": AUTO_PUBLISHER,
                },
                "summary": summary[:500],
                "category": category,
                "tags": (["社区"] + tags)[:8],
                "highlights": ["通过 npm 关键词 eta-plugin 自动发现并经静态校验收录"],
                "setupHint": "安装后到插件管理启用，并授予插件清单中声明的能力。",
            })
            log(f"plugin ok: {info['id']}@{version} <- {name}")
        except Exception as exc:  # noqa: BLE001
            log(f"plugin skip: {name}@{version}: {exc}")
    return results


def parse_frontmatter(text: str) -> dict[str, str]:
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


def skill_metadata(package_json: dict, files: dict[str, bytes]) -> dict:
    raw = package_json.get("etaSkill")
    meta = raw if isinstance(raw, dict) else {}
    front = parse_frontmatter(files.get("SKILL.md", b"").decode("utf-8", "replace"))
    name = str(meta.get("name") or front.get("name") or package_json.get("displayName") or package_json.get("name") or "").strip()
    description = str(meta.get("description") or front.get("description") or package_json.get("description") or "").strip()
    return {"meta": meta, "name": name, "description": description, "front": front}


def clean_skill_files(files: dict[str, bytes]) -> dict[str, bytes]:
    allowed: dict[str, bytes] = {}
    total = 0
    for relative, content in files.items():
        if relative.startswith(".") or "/." in relative or relative.startswith("node_modules/"):
            continue
        if relative == "package.json" or relative.endswith(".tgz"):
            continue
        parts = relative.split("/")
        if any(part in {"..", "", "."} for part in parts) or len(parts) > 4:
            continue
        if not re.fullmatch(r"[A-Za-z0-9._@+\-/ ]{1,160}", relative):
            continue
        if relative != "SKILL.md" and not parts[0] in {"references", "scripts", "assets", "templates", "examples", "LICENSE.txt", "NOTICE.txt"}:
            # Nested skill resources are allowed when directly under a known directory.
            if len(parts) < 2:
                continue
        if len(content) > 2 * 1024 * 1024:
            return {}
        total += len(content)
        if total > MAX_SKILL_TOTAL or len(allowed) >= MAX_SKILL_FILES:
            return {}
        allowed[relative] = content
    return allowed if "SKILL.md" in allowed else {}


def scan_skills(rows: list[dict], existing_doc: dict, repo_dir: Path) -> list[dict]:
    existing_items: list[dict] = [item for item in existing_doc.get("items", []) if isinstance(item, dict)]
    item_prefix = "npm-community/"
    official_items = [item for item in existing_items if not str(item.get("id", "")).startswith(item_prefix)]
    old_community = {str(item.get("id")): item for item in existing_items if str(item.get("id", "")).startswith(item_prefix)}
    scenarios = [str(item) for item in existing_doc.get("scenarios", []) if isinstance(item, str)]
    community_root = repo_dir / "skills" / "npm-community"
    if community_root.exists():
        shutil.rmtree(community_root)
    community_root.mkdir(parents=True, exist_ok=True)
    results: list[dict] = []
    used_slugs: set[str] = set()
    now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    for row in rows[:140]:
        name = row["name"]
        version = row["version"]
        if not VERSION_RE.fullmatch(version):
            continue
        try:
            meta = fetch_packument(name, version)
            tarball_url = (((meta.get("dist") or {}).get("tarball")) or "").strip()
            if not tarball_url:
                raise ValueError("dist_tarball_missing")
            files = safe_extract_tar(fetch(tarball_url), MAX_TARBALL)
            package_json = json.loads(files.get("package.json", b"{}").decode("utf-8"))
            readme_text = files.get("README.md", b"")[:32_000].decode("utf-8", "replace")
            signal = package_signal(package_json, meta, row.get("package")) or is_eta_signal(readme_text)
            if not signal:
                raise ValueError("not_declared_as_eta_skill")
            info = skill_metadata(package_json, files)
            cleaned = clean_skill_files(files)
            if not cleaned:
                raise ValueError("SKILL.md_missing_or_invalid")
            raw_slug = str(info["meta"].get("slug") or info["meta"].get("id") or name.split("/")[-1]).strip().lower()
            raw_slug = re.sub(r"^eta[-_]skill[-_]", "", raw_slug)
            raw_slug = re.sub(r"[^a-z0-9-]+", "-", raw_slug).strip("-")
            slug = raw_slug[:48] or "skill"
            while slug in used_slugs:
                slug = f"{slug[:40]}-{hashlib.sha256(name.encode()).hexdigest()[:6]}"
            used_slugs.add(slug)
            target = community_root / slug
            target.mkdir(parents=True, exist_ok=True)
            file_rows = []
            total_size = 0
            for relative, content in sorted(cleaned.items()):
                destination = target / relative
                destination.parent.mkdir(parents=True, exist_ok=True)
                destination.write_bytes(content)
                total_size += len(content)
                file_rows.append({"path": relative, "size": len(content), "sha256": hashlib.sha256(content).hexdigest()})
            tags = [str(t).strip() for t in (info["meta"].get("tags") or []) if str(t).strip()][:10]
            if not tags:
                tags = [str(k).strip() for k in (package_json.get("keywords") or []) if str(k).strip().lower() not in {"eta", "skill", *SKILL_KEYWORDS}][:10]
            scenario = str(info["meta"].get("scenario") or "").strip()
            if scenario not in scenarios:
                scenario = "general"
            language = str(info["meta"].get("language") or "zh-CN").strip()
            author = str(info["meta"].get("author") or package_json.get("author") or "community").strip()
            if isinstance(package_json.get("author"), dict):
                author = str(package_json["author"].get("name") or "community").strip()
            item_id = f"npm-community/{slug}"
            item = {
                "id": item_id,
                "version": version,
                "author": author or "community",
                "slug": slug,
                "name": info["name"] or slug,
                "skill": str(info["meta"].get("skill") or slug).strip(),
                "scenario": scenario,
                "description": info["description"][:500],
                "tags": tags,
                "language": language or "zh-CN",
                "path": f"skills/npm-community/{slug}",
                "size": total_size,
                "files": file_rows,
                "updated_at": now,
            }
            previous = old_community.get(item_id)
            if previous:
                comparable = {k: v for k, v in previous.items() if k != "updated_at"}
                if comparable == {k: v for k, v in item.items() if k != "updated_at"} and previous.get("updated_at"):
                    item["updated_at"] = previous["updated_at"]
            results.append(item)
            log(f"skill ok: {item_id} <- {name}@{version}")
        except Exception as exc:  # noqa: BLE001
            log(f"skill skip: {name}@{version}: {exc}")
    return official_items + results


def main() -> int:
    parser = argparse.ArgumentParser(description="Scan npm keywords and update Eta market files")
    parser.add_argument("--repo-dir", type=Path, required=True, help="Checked-out market branch directory")
    parser.add_argument("--skip-plugins", action="store_true")
    parser.add_argument("--skip-skills", action="store_true")
    args = parser.parse_args()
    repo = args.repo_dir.resolve()
    registry_path = repo / "samples" / "plugins" / "registry.json"
    skills_index_path = repo / "skills" / "index.json"

    if not args.skip_plugins and registry_path.exists():
        document = json.loads(registry_path.read_text(encoding="utf-8"))
        candidates = [c for c in document.get("candidates", []) if isinstance(c, dict)]
        curated = [c for c in candidates if (c.get("source") or {}).get("publisher") != AUTO_PUBLISHER]
        categories = document.get("categories") if isinstance(document.get("categories"), list) else []
        rows = search_packages(PLUGIN_QUERIES) if not args.skip_plugins else []
        auto = scan_plugins(rows, categories, candidates)
        document["candidates"] = curated + sorted(auto, key=lambda c: str(c.get("pluginId", "")))
        registry_path.write_text(json.dumps(document, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        log(f"registry updated: {len(curated)} curated + {len(auto)} npm community")

    if not args.skip_skills and skills_index_path.exists():
        document = json.loads(skills_index_path.read_text(encoding="utf-8"))
        rows = search_packages(SKILL_QUERIES) if not args.skip_skills else []
        items = scan_skills(rows, document, repo)
        document["items"] = items
        document["count"] = len(items)
        sources = document.get("sources") if isinstance(document.get("sources"), list) else []
        sources = [s for s in sources if not (isinstance(s, dict) and s.get("id") == "npm-community")]
        sources.append({"id": "npm-community", "repository": "npm", "count": len([i for i in items if str(i.get("id", "")).startswith("npm-community/")]), "license": "各包自带许可证"})
        document["sources"] = sources
        skills_index_path.write_text(json.dumps(document, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        log(f"skills index updated: {len(items)} total")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
