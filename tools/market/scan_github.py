#!/usr/bin/env python3
"""Scan public GitHub repositories for Eta plugins and Skills.

Discovers repos by topics/name/description/README signals (including ETA X /
ETA AI spelling variants), validates .etap packages or SKILL.md folders, and
keeps the market's plugin version and SHA-256 in sync with the repository.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import scan_npm as npm

API = "https://api.github.com"
RAW = "https://raw.githubusercontent.com"
JSdelivr = "https://cdn.jsdelivr.net/gh"
AUTO_PREFIX = "GitHub:"
GH_ISSUE_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
TOKEN = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN") or ""
SEARCH_QUERIES = [
    "topic:eta-plugin",
    "topic:eta-skill",
    "topic:eta-ai",
    "topic:eta-x",
    '"eta-plugin" in:name,description,readme',
    '"eta skill" in:name,description,readme',
    '"eta 插件" in:name,description,readme',
    '"eta 技能" in:name,description,readme',
    '"ETA AI" in:name,description,readme',
    '"ETA X" in:name,description,readme',
    '"ETAP plugin" in:name,description,readme',
]
SKILL_SIGNAL = re.compile(
    r"(?<![a-z0-9])(?:etax|etaai|eta-plugin|eta-skill|eta[\s._\-/·]*(?:x|ai)|eta[\s._\-]*(?:plugin|skill)|eta\s*[插件技能])(?![a-z0-9])",
    re.IGNORECASE,
)
SKILL_DIRS = {"references", "scripts", "assets", "templates", "examples"}
SKILL_TOP = {"SKILL.md", "LICENSE.txt", "NOTICE.txt"}
MAX_REPOS = 35
MAX_API_BYTES = 8 * 1024 * 1024
MAX_REPO_FILE = 4 * 1024 * 1024


def log(message: str) -> None:
    print(message, flush=True)


def request(url: str, limit: int = MAX_API_BYTES, accept: str = "application/vnd.github+json") -> bytes:
    last: Exception | None = None
    for attempt in range(2):
        try:
            headers = {"User-Agent": "EtaMarketScanner/1.0", "Accept": accept}
            if TOKEN and url.startswith(API + "/"):
                headers["Authorization"] = f"Bearer {TOKEN}"
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=25) as response:
                data = response.read(limit + 1)
                if len(data) > limit:
                    raise ValueError("response_too_large")
                return data
        except Exception as exc:  # noqa: BLE001
            last = exc
            if attempt == 0:
                time.sleep(0.5)
    raise RuntimeError(f"github request failed: {url}: {last}")


def api_json(path_or_url: str) -> dict | list:
    url = path_or_url if path_or_url.startswith("http") else f"{API}{path_or_url}"
    return json.loads(request(url).decode("utf-8"))


def search_repositories() -> list[dict]:
    repos: list[dict] = []
    seen: set[str] = set()
    for raw_query in SEARCH_QUERIES:
        query = urllib.parse.urlencode({
            "q": raw_query, "sort": "updated", "order": "desc", "per_page": "25",
        })
        try:
            payload = api_json(f"/search/repositories?{query}")
        except Exception as exc:  # noqa: BLE001
            log(f"repo search skip: {raw_query}: {exc}")
            continue
        for repo in payload.get("items", []) if isinstance(payload, dict) else []:
            if not isinstance(repo, dict) or repo.get("fork") or repo.get("archived"):
                continue
            full = str(repo.get("full_name") or "").strip()
            if not full or "/" not in full or full in seen:
                continue
            owner = str((repo.get("owner") or {}).get("login") or "")
            description = str(repo.get("description") or "")
            topics = repo.get("topics") or []
            signal = bool(set(str(t).lower() for t in topics) & {
                "eta-plugin", "eta-skill", "eta-ai", "eta-x", "etap",
            }) or npm.is_eta_signal(repo.get("name"), description, owner)
            if not signal:
                continue
            seen.add(full)
            repos.append(repo)
            if len(repos) >= MAX_REPOS:
                return repos
    return repos


def repo_skill_signal(repo: dict) -> bool:
    topics = [str(t).strip().lower() for t in (repo.get("topics") or [])]
    if set(topics) & {"eta-plugin", "eta-skill", "eta-ai", "eta-x", "etax", "etaai"}:
        return True
    return bool(SKILL_SIGNAL.search(str(repo.get("name") or "")) or SKILL_SIGNAL.search(str(repo.get("description") or "")))


def repo_tree(full: str, branch: str) -> list[dict]:
    encoded_branch = urllib.parse.quote(branch, safe="")
    payload = api_json(f"/repos/{full}/git/trees/{encoded_branch}?recursive=1")
    tree = payload.get("tree", []) if isinstance(payload, dict) else []
    return [item for item in tree if isinstance(item, dict) and item.get("type") == "blob"]


def raw_url(full: str, branch: str, path: str) -> str:
    return f"{RAW}/{full}/{urllib.parse.quote(branch, safe='')}/{urllib.parse.quote(path, safe='/')}"


def cdn_url(full: str, branch: str, path: str) -> str:
    return f"{JSdelivr}/{full}@{urllib.parse.quote(branch, safe='')}/{urllib.parse.quote(path, safe='/')}"


def fetch_repo_file(full: str, branch: str, path: str, size: int) -> bytes:
    if size > MAX_REPO_FILE:
        raise ValueError("repo file too large")
    # GitHub raw is reliable inside Actions; token also avoids anonymous throttling.
    return request(raw_url(full, branch, path), MAX_REPO_FILE, accept="*/*")


def latest_release(full: str) -> dict | None:
    try:
        rows = api_json(f"/repos/{full}/releases?per_page=5")
    except Exception:
        return None
    if not isinstance(rows, list):
        return None
    for row in rows:
        if isinstance(row, dict) and not row.get("draft") and not row.get("prerelease"):
            return row
    return None


def release_etap_asset(release: dict | None) -> dict | None:
    if not isinstance(release, dict):
        return None
    for asset in release.get("assets", []) or []:
        if not isinstance(asset, dict):
            continue
        name = str(asset.get("name") or "")
        if name.lower().endswith(".etap") and str(asset.get("browser_download_url") or "").startswith("https://"):
            return asset
    return None


def scan_repo_plugins(repo: dict, tree: list[dict], reserved: set[str], seen_ids: set[str], release: dict | None, commit_sha: str, blocklist: dict | None = None) -> list[dict]:
    full = repo["full_name"]
    blocklist = blocklist or {"packages": set(), "pluginIds": set()}
    branch = repo.get("default_branch") or "main"
    owner = str((repo.get("owner") or {}).get("login") or "github")
    candidates: list[tuple[str, bytes, str, str]] = []
    asset = release_etap_asset(release)
    if asset:
        candidates.append((str(asset.get("name") or "release.etap"), request(asset["browser_download_url"], npm.MAX_ETAP, accept="application/octet-stream"), str(asset["browser_download_url"]), "release"))
    if not candidates:
        etap_blobs = [item for item in tree if str(item.get("path") or "").lower().endswith(".etap")]
        etap_blobs.sort(key=lambda item: (str(item.get("path") or "").count("/"), str(item.get("path") or "")))
        for blob in etap_blobs[:3]:
            path = str(blob.get("path") or "")
            if blob.get("size", 0) > npm.MAX_ETAP:
                continue
            try:
                data = fetch_repo_file(full, branch, path, int(blob.get("size") or 0))
                url = cdn_url(full, commit_sha, path) if len(data) <= 20 * 1024 * 1024 else raw_url(full, commit_sha, path)
                candidates.append((path, data, url, "tree"))
            except Exception as exc:  # noqa: BLE001
                log(f"github plugin file skip: {full}/{path}: {exc}")
    out: list[dict] = []
    for path, data, source_url, origin in candidates:
        try:
            # Version must equal manifest version; it is not tied to npm here.
            with npm.zipfile.ZipFile(__import__("io").BytesIO(data)) as archive:
                root = json.loads(archive.read("manifest.json").decode("utf-8"))
            manifest = root.get("manifest") if isinstance(root, dict) else None
            if not isinstance(manifest, dict):
                raise ValueError("manifest_missing")
            info = npm.validate_etap(data, str(manifest.get("version") or ""))
            if info["id"] in reserved or info["id"] in seen_ids:
                continue
            if npm.is_blocked(blocklist, plugin_id=info["id"]):
                log(f"github plugin blocked: {info['id']} <- {full}/{path}")
                continue
            seen_ids.add(info["id"])
            topics = [str(t).strip() for t in (repo.get("topics") or []) if str(t).strip()]
            tags = ["GitHub"] + topics[:7]
            out.append({
                "pluginId": info["id"],
                "name": info["name"],
                "version": info["version"],
                "archiveDigest": hashlib.sha256(data).hexdigest(),
                "source": {"kind": "remote", "reference": source_url, "publisher": f"{AUTO_PREFIX}{full}"},
                "summary": str(repo.get("description") or info["summary"] or "").strip()[:500],
                "category": "extension",
                "tags": list(dict.fromkeys(tags))[:8],
                "highlights": [f"来自 GitHub 仓库 {full}（{origin}，版本 {info['version']}）并已通过静态校验"],
                "setupHint": "安装后到插件管理启用，并授予插件清单中声明的能力。",
            })
            log(f"github plugin ok: {info['id']}@{info['version']} <- {full}/{path}")
        except Exception as exc:  # noqa: BLE001
            log(f"github plugin skip: {full}/{path}: {exc}")
    return out


def scan_repo_skills(repo: dict, tree: list[dict], version: str, repo_dir: Path, old_items: dict[str, dict], used_slugs: set[str], now: str) -> list[dict]:
    if not repo_skill_signal(repo):
        return []
    full = repo["full_name"]
    branch = repo.get("default_branch") or "main"
    owner = str((repo.get("owner") or {}).get("login") or "github")
    topics = [str(t).strip() for t in (repo.get("topics") or []) if str(t).strip()]
    skill_dirs: list[str] = []
    for blob in tree:
        path = str(blob.get("path") or "").replace("\\", "/")
        if path == "SKILL.md":
            skill_dirs.append("")
        elif path.endswith("/SKILL.md"):
            directory = path[:-len("/SKILL.md")]
            if directory.count("/") <= 2 and not any(part.startswith(".") or part == "node_modules" for part in directory.split("/")):
                skill_dirs.append(directory)
    skill_dirs = list(dict.fromkeys(skill_dirs))[:8]
    out: list[dict] = []
    for directory in skill_dirs:
        prefix = f"{directory}/" if directory else ""
        selected: list[dict] = []
        total = 0
        for blob in tree:
            path = str(blob.get("path") or "").replace("\\", "/")
            if not path.startswith(prefix):
                continue
            relative = path[len(prefix):]
            if not relative or relative.count("/") > 4:
                continue
            parts = relative.split("/")
            if any(part.startswith(".") or part == "node_modules" for part in parts):
                continue
            if relative not in SKILL_TOP and parts[0] not in SKILL_DIRS:
                continue
            size = int(blob.get("size") or 0)
            if size > 2 * 1024 * 1024 or len(selected) >= npm.MAX_SKILL_FILES or total + size > npm.MAX_SKILL_TOTAL:
                continue
            selected.append({"path": relative, "size": size, "repo_path": path})
            total += size
        if not any(item["path"] == "SKILL.md" for item in selected):
            continue
        files: dict[str, bytes] = {}
        try:
            for item in selected:
                files[item["path"]] = fetch_repo_file(full, branch, item["repo_path"], item["size"])
            cleaned = npm.clean_skill_files(files)
            if not cleaned:
                raise ValueError("skill_files_invalid")
            info = npm.skill_metadata({}, cleaned)
            raw_slug = directory.rsplit("/", 1)[-1] if directory else full.split("/")[-1]
            slug_base = re.sub(r"[^a-z0-9-]+", "-", f"gh-{full.split('/')[-1]}-{raw_slug}".lower()).strip("-")
            slug = slug_base[:48] or "gh-skill"
            while slug in used_slugs:
                slug = f"{slug[:40]}-{hashlib.sha256((full + directory).encode()).hexdigest()[:6]}"
            used_slugs.add(slug)
            target = repo_dir / "skills" / "github-community" / slug
            target.mkdir(parents=True, exist_ok=True)
            rows = []
            size_total = 0
            for relative, content in sorted(cleaned.items()):
                path = target / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(content)
                size_total += len(content)
                rows.append({"path": relative, "size": len(content), "sha256": hashlib.sha256(content).hexdigest()})
            tags = list(dict.fromkeys(["GitHub"] + topics[:8]))[:10]
            scenario = str(info["meta"].get("scenario") or "").strip() or "general"
            item_id = f"github-community/{slug}"
            item = {
                "id": item_id,
                "version": version,
                "author": owner,
                "slug": slug,
                "name": info["name"] or slug,
                "skill": str(info["meta"].get("skill") or slug).strip(),
                "scenario": scenario,
                "description": (info["description"] or str(repo.get("description") or "").strip())[:500],
                "tags": tags,
                "language": str(info["meta"].get("language") or "zh-CN").strip(),
                "path": f"skills/github-community/{slug}",
                "size": size_total,
                "files": rows,
                "updated_at": now,
            }
            previous = old_items.get(item_id)
            if previous:
                comparable = {k: v for k, v in previous.items() if k != "updated_at"}
                if comparable == {k: v for k, v in item.items() if k != "updated_at"} and previous.get("updated_at"):
                    item["updated_at"] = previous["updated_at"]
            out.append(item)
            log(f"github skill ok: {item_id}@{version} <- {full}/{directory or '.'}")
        except Exception as exc:  # noqa: BLE001
            log(f"github skill skip: {full}/{directory or '.'}: {exc}")
    return out


def main() -> int:
    parser = argparse.ArgumentParser(description="Scan GitHub for Eta plugins and Skills")
    parser.add_argument("--repo-dir", type=Path, required=True)
    args = parser.parse_args()
    repo_dir = args.repo_dir.resolve()
    registry_path = repo_dir / "samples" / "plugins" / "registry.json"
    skills_index_path = repo_dir / "skills" / "index.json"
    registry = json.loads(registry_path.read_text(encoding="utf-8"))
    skills_doc = json.loads(skills_index_path.read_text(encoding="utf-8"))
    blocklist = npm.load_blocklist(repo_dir)
    existing_candidates = [c for c in registry.get("candidates", []) if isinstance(c, dict)]
    base_candidates = [c for c in existing_candidates if not str((c.get("source") or {}).get("publisher") or "").startswith(AUTO_PREFIX)]
    reserved_ids = {str(c.get("pluginId")) for c in base_candidates if isinstance(c, dict)}
    existing_items = [i for i in skills_doc.get("items", []) if isinstance(i, dict)]
    base_items = [i for i in existing_items if not str(i.get("id", "")).startswith("github-community/")]
    old_github = {str(i.get("id")): i for i in existing_items if str(i.get("id", "")).startswith("github-community/")}
    github_skill_root = repo_dir / "skills" / "github-community"
    if github_skill_root.exists():
        shutil.rmtree(github_skill_root)
    github_skill_root.mkdir(parents=True, exist_ok=True)
    scenarios = [str(x) for x in skills_doc.get("scenarios", []) if isinstance(x, str)]
    now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    seen_ids: set[str] = set()
    used_slugs: set[str] = set()
    new_plugins: list[dict] = []
    new_skills: list[dict] = []
    repos = search_repositories()
    log(f"github repos discovered: {len(repos)}")
    for index, repo in enumerate(repos):
        full = repo["full_name"]
        if full.lower() == "xiangyang122485/eta-ai":
            continue
        try:
            if npm.is_blocked(blocklist, full):
                log(f"github repo blocked: {full}")
                continue
            branch_payload = api_json(f"/repos/{full}/commits/{urllib.parse.quote(repo.get('default_branch') or 'main', safe='')}")
            commit_sha = str(branch_payload.get("sha") or "") if isinstance(branch_payload, dict) else ""
            tree = repo_tree(full, repo.get("default_branch") or "main")
            release = latest_release(full)
            version = str(release.get("tag_name") or "").strip().lstrip("vV") if release else commit_sha[:12]
            if not version:
                version = commit_sha[:12] or "0.0.0"
            new_plugins.extend(scan_repo_plugins(repo, tree, reserved_ids, seen_ids, release, commit_sha, blocklist))
            # Respect search API pacing while keeping a single run bounded.
            if index and index % 8 == 0:
                time.sleep(2)
            found_skills = scan_repo_skills(repo, tree, version, repo_dir, old_github, used_slugs, now)
            for item in found_skills:
                if item.get("scenario") not in scenarios:
                    item["scenario"] = "general"
                new_skills.append(item)
        except Exception as exc:  # noqa: BLE001
            log(f"github repo skip: {full}: {exc}")
    registry["candidates"] = base_candidates + sorted(new_plugins, key=lambda c: str(c.get("pluginId", "")))
    registry_path.write_text(json.dumps(registry, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    final_items = base_items + new_skills
    skills_doc["items"] = final_items
    skills_doc["count"] = len(final_items)
    sources = skills_doc.get("sources") if isinstance(skills_doc.get("sources"), list) else []
    sources = [s for s in sources if not (isinstance(s, dict) and s.get("id") == "github-community")]
    sources.append({"id": "github-community", "repository": "GitHub", "count": len([i for i in final_items if str(i.get("id", "")).startswith("github-community/")]), "license": "各仓库自带许可证"})
    skills_doc["sources"] = sources
    skills_index_path.write_text(json.dumps(skills_doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    log(f"github market updated: {len(new_plugins)} plugins, {len(new_skills)} skills")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
