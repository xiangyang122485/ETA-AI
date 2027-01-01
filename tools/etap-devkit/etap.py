#!/usr/bin/env python3
"""Create, validate, and package basic Eta ETAP plugins."""

from __future__ import annotations

import argparse
import json
import re
import sys
import zipfile
from pathlib import Path, PurePosixPath

# 公共安全上限按 V8 大包档设置；各运行时仍使用自己的配额。
V8_QUOTA = {"archive": 128 * 1024 * 1024, "expanded": 256 * 1024 * 1024, "script": 16 * 1024 * 1024, "entries": 16384}
RUNTIME_QUOTAS = {"V8": V8_QUOTA}
MAX_ARCHIVE_BYTES = 128 * 1024 * 1024
MAX_EXPANDED_BYTES = 256 * 1024 * 1024
MAX_ENTRIES = 16384
MAX_MANIFEST_BYTES = 512 * 1024
MAX_SCRIPT_BYTES = 16 * 1024 * 1024
MAX_SKILL_BYTES = 128 * 1024
MAX_TOOLS = 64
MAX_SIDECAR_TOOLS = 32
MAX_SKILLS = 64
MAX_JSON_DEPTH = 64
ID_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{1,63}$")
SCRIPT_RE = re.compile(r"^(tools|hooks|events)/[a-zA-Z0-9._-]{1,80}\.js$")
PROVIDER_SCRIPT_RE = re.compile(r"^providers/[a-zA-Z0-9._-]{1,80}\.js$")
PROVIDER_ID_RE = re.compile(r"^[a-z][a-z0-9._-]{1,63}$")
TOOL_NAME_RE = re.compile(r"^[a-z][a-z0-9_]*$")
SIDECAR_SCRIPT_RE = re.compile(r"^sidecar/[A-Za-z0-9][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\.(mjs|js|cjs)$")
SIDECAR_FILE_RE = re.compile(r"^sidecar/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\.(mjs|js|cjs|json|ya?ml|md|txt|toml|html|css|svg)$")
SIDECAR_BINARY_RE = re.compile(r"^sidecar/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\.(node|wasm)$")
V8_MODULE_RE = re.compile(r"^(lib|modules|node_modules)/([A-Za-z0-9@._-]+/)*[A-Za-z0-9@._-]+\.(js|cjs|mjs|json)$")
THEME_ASSET_RE = re.compile(r"^assets/(theme|startup)/[a-zA-Z0-9._-]{1,80}\.(png|jpe?g)$", re.IGNORECASE)
RESOURCE_FILE_RE = re.compile(r"^((resources|skills|references|ui)/|assets/docs/)([A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}/)*[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}\.(md|markdown|txt|rst|adoc|json|jsonl|ya?ml|toml|ini|properties|conf|csv|tsv|xml|html?|css|svg|sql|sh|bash|zsh|py|js|mjs|cjs|ts)$", re.IGNORECASE)
SERVICE_RE = re.compile(r"^[a-z][a-z0-9._-]{1,79}$")
ALLOWED_CAPABILITIES = {
    "sidecar", "sidecar_plugin",
    "tts", "web_search", "web_fetch", "asr", "knowledge", "memory", "connectors", "compaction",
    "execution_backend", "agent_tools", "agent_observer", "agent_workflow",
    "agent_hooks", "skills", "prompt", "prompt_override", "agent_presets", "agent_controls", "ui",
    "mcp", "model", "host_model",
    "network", "secrets", "context", "scheduler", "event", "background_events",
    "execution_environment", "terminal", "storage", "files", "device", "ui_automation",
    "image_generation", "multimodal_generation", "services", "runtime_families",
}


def fail(message: str) -> None:
    raise ValueError(message)


def load_json(path: Path) -> dict:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        fail(f"无法读取有效 UTF-8 JSON：{path}（{exc}）")
    if not isinstance(value, dict):
        fail(f"根节点必须是 JSON 对象：{path}")
    return value


def package_files(directory: Path) -> dict[str, bytes]:
    if not directory.is_dir():
        fail(f"插件目录不存在：{directory}")
    files: dict[str, bytes] = {}
    for path in sorted(directory.rglob("*")):
        if path.is_dir():
            continue
        relative = path.relative_to(directory).as_posix()
        if relative.startswith(".") or "__pycache__" in PurePosixPath(relative).parts:
            fail(f"不允许隐藏文件或缓存目录：{relative}")
        if (relative.startswith("skills/") and relative.endswith(".md")) or relative == "README.md":
            continue
        if (relative != "manifest.json" and not SCRIPT_RE.fullmatch(relative)
                and not PROVIDER_SCRIPT_RE.fullmatch(relative)
                and not SIDECAR_FILE_RE.fullmatch(relative)
                and not SIDECAR_BINARY_RE.fullmatch(relative)
                and not V8_MODULE_RE.fullmatch(relative)
                and not THEME_ASSET_RE.fullmatch(relative)
                and not RESOURCE_FILE_RE.fullmatch(relative)):
            fail(f"ETAP 不允许此文件路径：{relative}（只允许 manifest.json、tools/hooks/events/providers 下的 JS、lib/modules/node_modules 下的 V8 模块、sidecar 模块、主题图片和 resources/skills/references/ui/assets/docs 资源；skills/*.md 作为源码说明忽略）")
        files[relative] = path.read_bytes()
    return files


def json_depth(value: object) -> int:
    if isinstance(value, dict):
        return 1 + max((json_depth(item) for item in value.values()), default=0)
    if isinstance(value, list):
        return 1 + max((json_depth(item) for item in value), default=0)
    return 0


def validate(files: dict[str, bytes]) -> tuple[dict, list[str]]:
    errors: list[str] = []
    if "manifest.json" not in files:
        fail("缺少根目录 manifest.json")
    manifest_data = files["manifest.json"]
    if len(manifest_data) > MAX_MANIFEST_BYTES:
        errors.append("manifest.json 超过 512 KiB")
    try:
        root = json.loads(manifest_data.decode("utf-8"))
    except (UnicodeError, json.JSONDecodeError) as exc:
        fail(f"manifest.json 不是有效 UTF-8 JSON：{exc}")
    if not isinstance(root, dict) or not isinstance(root.get("manifest"), dict):
        fail("manifest.json 必须包含 manifest 对象")
    if json_depth(root) > MAX_JSON_DEPTH:
        errors.append("JSON 嵌套深度超过 64")
    manifest = root["manifest"]
    plugin_id = manifest.get("id")
    if not isinstance(plugin_id, str) or not ID_RE.fullmatch(plugin_id):
        errors.append("manifest.id 必须为 2–64 位小写字母、数字、点、下划线或连字符，且以字母/数字开头")
    if not isinstance(manifest.get("name"), str) or not manifest["name"].strip():
        errors.append("manifest.name 不能为空")
    if not isinstance(manifest.get("version"), str) or not manifest["version"].strip():
        errors.append("manifest.version 不能为空")
    runtime = manifest.get("runtime")
    if runtime not in RUNTIME_QUOTAS:
        errors.append('外部 ETAP 统一使用 runtime="V8"')
        runtime = "V8"
    quota = RUNTIME_QUOTAS[runtime]
    if len(files) > quota["entries"]:
        errors.append(f"文件数超过该运行时上限 {quota['entries']}（当前 {runtime} 档）")
    if manifest.get("defaultEnabled", False) is not False:
        errors.append("外部插件必须 defaultEnabled=false，需由用户手动启用")
    if manifest.get("essential", False) is not False:
        errors.append("外部插件必须 essential=false")
    if manifest.get("maxCrashes", 1) != 1:
        errors.append("外部 ETAP 当前要求 maxCrashes=1")
    if manifest.get("entry") not in (None, ""):
        errors.append("外部 ETAP 不接受 manifest.entry")

    capabilities = manifest.get("capabilities", [])
    if not isinstance(capabilities, list) or not capabilities or not all(isinstance(item, str) for item in capabilities):
        errors.append("manifest.capabilities 必须为非空字符串数组")
        capabilities = []
    cap_set = set(capabilities)
    if len(cap_set) != len(capabilities):
        errors.append("manifest.capabilities 不得重复")
    unknown = cap_set - ALLOWED_CAPABILITIES
    if unknown:
        errors.append("不支持的外部 capability：" + ", ".join(sorted(unknown)))
    for capability, payload in (("agent_tools", "tools"), ("skills", "skills")):
        has_payload = bool(root.get(payload))
        if (capability in cap_set) != has_payload:
            errors.append(f"capability {capability} 与 {payload} payload 必须同时存在或同时缺省")
    has_mcp_payload = bool(root.get("mcpServers")) or bool(root.get("connectorCatalog"))
    if ("mcp" in cap_set) != has_mcp_payload:
        errors.append("capability mcp 与 mcpServers/connectorCatalog payload 必须同时存在或同时缺省")
    for capability in ("mcp", "model", "multimodal_generation", "web_search", "web_fetch", "asr", "knowledge", "memory", "connectors"):
        if capability in cap_set and "network" not in cap_set:
            errors.append(f"声明 {capability} 时必须同时声明 network")
    if "network" in cap_set and not ({"mcp", "model", "image_generation", "multimodal_generation", "web_search", "web_fetch", "asr", "knowledge", "memory", "connectors", "agent_tools"} & cap_set):
        errors.append("network 不能单独声明，必须与 mcp、model、image_generation、multimodal_generation、联网 Provider 或 agent_tools 等能力配套")
    if "execution_environment" in cap_set and "terminal" not in cap_set:
        errors.append("execution_environment 必须同时声明 terminal")
    if "storage" in cap_set and "execution_environment" not in cap_set:
        errors.append("storage 必须同时声明 execution_environment")
    sidecar_plugins = root.get("sidecarPlugins", [])
    if not isinstance(sidecar_plugins, list):
        errors.append("sidecarPlugins 必须为数组")
        sidecar_plugins = []
    if len(sidecar_plugins) > 16:
        errors.append("sidecarPlugins 最多 16 个")
    if ("sidecar_plugin" in cap_set) != bool(sidecar_plugins):
        errors.append("capability sidecar_plugin 与 sidecarPlugins payload 必须同时存在或同时缺省")
    sidecar_ids = set()
    for index, item in enumerate(sidecar_plugins):
        if not isinstance(item, dict):
            errors.append(f"sidecarPlugins[{index}] 必须为对象")
            continue
        unknown_keys = set(item) - {"id", "entry", "provides", "requires", "timeoutMs", "compat", "config", "installDependencies", "allowInstallScripts"}
        if unknown_keys:
            errors.append(f"sidecarPlugins[{index}] 包含不支持的字段：" + ", ".join(sorted(unknown_keys)))
        plugin_id = item.get("id")
        if not isinstance(plugin_id, str) or not ID_RE.fullmatch(plugin_id):
            errors.append(f"sidecarPlugins[{index}].id 必须为 2–64 位小写字母、数字、点、下划线或连字符")
        elif plugin_id in sidecar_ids:
            errors.append(f"sidecarPlugins[{index}].id 重复：{plugin_id}")
        else:
            sidecar_ids.add(plugin_id)
        entry = item.get("entry")
        if not isinstance(entry, str) or not SIDECAR_SCRIPT_RE.fullmatch(entry):
            errors.append(f"sidecarPlugins[{index}].entry 必须匹配 sidecar/<模块目录>/<入口>.mjs|js|cjs 或 sidecar/<入口>.mjs|js|cjs")
        elif entry not in files:
            errors.append(f"sidecarPlugins[{index}].entry 不存在：{entry}")
        else:
            relative_entry = entry[len("sidecar/"):]
            if "/" in relative_entry:
                folder = relative_entry.split("/", 1)[0]
                prefix = f"sidecar/{folder}/"
                module_paths = [path for path in files if path.startswith(prefix)]
                total_bytes = sum(len(files[path]) for path in module_paths)
                if len(module_paths) > 1024:
                    errors.append(f"sidecarPlugins[{index}] 模块数量超过 1024 个")
                if total_bytes > 24 * 1024 * 1024:
                    errors.append(f"sidecarPlugins[{index}] 模块总大小超过 24 MiB")
                for module_path in module_paths:
                    is_binary = SIDECAR_BINARY_RE.fullmatch(module_path)
                    if not is_binary and not SIDECAR_FILE_RE.fullmatch(module_path):
                        errors.append(f"sidecarPlugins[{index}] 模块路径非法：{module_path}")
                        break
                    limit = 8 * 1024 * 1024 if is_binary else 2 * 1024 * 1024
                    if len(files[module_path]) > limit:
                        errors.append(f"sidecarPlugins[{index}] 模块超过大小上限：{module_path}")
                        break
            elif len(files[entry]) > 2 * 1024 * 1024:
                errors.append(f"sidecarPlugins[{index}] 脚本超过 2 MiB")
        for key in ("provides", "requires"):
            services = item.get(key, [])
            if not isinstance(services, list) or len(services) > 8 or any(not isinstance(s, str) or not SERVICE_RE.fullmatch(s) for s in services):
                errors.append(f"sidecarPlugins[{index}].{key} 必须是最多 8 个合法服务名")
            elif len(set(services)) != len(services):
                errors.append(f"sidecarPlugins[{index}].{key} 不得重复")
        if "timeoutMs" in item:
            timeout = item.get("timeoutMs")
            if isinstance(timeout, bool) or not isinstance(timeout, int) or not 100 <= timeout <= 300000:
                errors.append(f"sidecarPlugins[{index}].timeoutMs 必须为 100..300000 的整数")
        if "compat" in item and item.get("compat") not in {"eta", "cordis"}:
            errors.append(f"sidecarPlugins[{index}].compat 必须为 eta 或 cordis")
        for key in ("installDependencies", "allowInstallScripts"):
            if key in item and not isinstance(item[key], bool):
                errors.append(f"sidecarPlugins[{index}].{key} 必须为布尔值")
        if item.get("allowInstallScripts") and not item.get("installDependencies"):
            errors.append(f"sidecarPlugins[{index}].allowInstallScripts 需要同时开启 installDependencies")
        if "config" in item:
            config = item.get("config")
            if not isinstance(config, dict):
                errors.append(f"sidecarPlugins[{index}].config 必须为对象")
            elif len(json.dumps(config, ensure_ascii=False).encode("utf-8")) > 8192:
                errors.append(f"sidecarPlugins[{index}].config 超过 8 KiB")
    sidecar_tools = root.get("sidecarTools", [])
    if not isinstance(sidecar_tools, list):
        errors.append("sidecarTools 必须为数组")
        sidecar_tools = []
    if len(sidecar_tools) > MAX_SIDECAR_TOOLS:
        errors.append(f"sidecarTools 最多 {MAX_SIDECAR_TOOLS} 个")
    if sidecar_tools:
        missing_caps = {"agent_tools", "sidecar_plugin"} - cap_set
        if missing_caps:
            errors.append("sidecarTools 需要同时声明 capability：" + ", ".join(sorted(missing_caps)))
    declared_tool_names = set()
    raw_tools = root.get("tools", [])
    if isinstance(raw_tools, list):
        for tool in raw_tools:
            if isinstance(tool, dict) and isinstance(tool.get("name"), str):
                declared_tool_names.add(tool["name"])
    for index, item in enumerate(sidecar_tools):
        if not isinstance(item, dict):
            errors.append(f"sidecarTools[{index}] 必须为对象")
            continue
        unknown_keys = set(item) - {"name", "plugin", "tool", "schema", "risk"}
        if unknown_keys:
            errors.append(f"sidecarTools[{index}] 包含不支持的字段：" + ", ".join(sorted(unknown_keys)))
        name = item.get("name")
        if not isinstance(name, str) or not re.fullmatch(r"[a-z][a-z0-9_]{0,39}", name):
            errors.append(f"sidecarTools[{index}].name 不合法")
        elif name in declared_tool_names:
            errors.append(f"sidecarTools[{index}].name 与已有工具重复：{name}")
        plugin_id = item.get("plugin")
        if not isinstance(plugin_id, str) or plugin_id not in sidecar_ids:
            errors.append(f"sidecarTools[{index}].plugin 必须指向本包 sidecarPlugins 中声明的插件")
        tool_name = item.get("tool")
        if not isinstance(tool_name, str) or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}", tool_name):
            errors.append(f"sidecarTools[{index}].tool 不合法")
        if item.get("risk", "HIGH_RISK") not in {"READ_ONLY", "CONFIRM", "HIGH_RISK"}:
            errors.append(f"sidecarTools[{index}].risk 必须为 READ_ONLY、CONFIRM 或 HIGH_RISK")
        schema = item.get("schema")
        if not isinstance(schema, dict) or schema.get("type") != "function" or not isinstance(schema.get("function"), dict) or schema["function"].get("name") != name or not isinstance(schema["function"].get("parameters"), dict) or schema["function"]["parameters"].get("type") != "object":
            errors.append(f"sidecarTools[{index}].schema 必须是 function 对象且 function.name 与 name 一致、parameters.type=object")
    if "secrets" in cap_set:
        settings = root.get("settings")
        fields = settings.get("fields", []) if isinstance(settings, dict) else []
        if not any(isinstance(field, dict) and field.get("type") == "secret" for field in fields):
            errors.append("secrets capability 要求 settings.fields 中至少有一个 type=secret 字段")

    tools = root.get("tools", [])
    if not isinstance(tools, list):
        errors.append("tools 必须为数组")
        tools = []
    if len(tools) > MAX_TOOLS:
        errors.append(f"tools 最多 {MAX_TOOLS} 个")
    for index, tool in enumerate(tools):
        if not isinstance(tool, dict):
            errors.append(f"tools[{index}] 必须为对象")
            continue
        name = tool.get("name")
        if not isinstance(name, str) or not name.strip():
            errors.append(f"tools[{index}].name 不能为空")
        executors = [key for key in ("script", "browserAction", "fileOperation") if tool.get(key)]
        if len(executors) != 1:
            errors.append(f"tools[{index}] 必须且只能指定 script、browserAction、fileOperation 之一")
        script = tool.get("script")
        if script:
            if not isinstance(script, str) or not SCRIPT_RE.fullmatch(script) or not script.startswith("tools/"):
                errors.append(f"tools[{index}].script 必须位于 tools/ 下")
            elif script not in files:
                errors.append(f"工具脚本不存在：{script}")
        schema = tool.get("schema")
        function = schema.get("function") if isinstance(schema, dict) else None
        parameters = function.get("parameters") if isinstance(function, dict) else None
        if not isinstance(schema, dict) or schema.get("type") != "function" or not isinstance(function, dict) or function.get("name") != name or not isinstance(parameters, dict) or parameters.get("type") != "object":
            errors.append(f"tools[{index}].schema 必须是名称匹配的 function/object schema")
        required = tool.get("requiredCapabilities", [])
        if not isinstance(required, list) or not set(required).issubset({"files", "terminal", "network", "device", "ui_automation", "image_generation", "multimodal_generation"}):
            errors.append(f"tools[{index}].requiredCapabilities 含不支持的能力")
        elif not cap_set.issuperset(required):
            errors.append(f"tools[{index}].requiredCapabilities 必须已在 manifest.capabilities 声明")
        if tool.get("fileOperation") and "files" not in required:
            errors.append(f"tools[{index}] 使用 fileOperation 时必须 requiredCapabilities 包含 files")

    for path, data in files.items():
        if path.endswith(".js") and len(data) > quota["script"]:
            errors.append(f"脚本超过该运行时上限 {quota['script'] // 1024} KiB：{path}")
    skills = root.get("skills", [])
    if not isinstance(skills, list):
        errors.append("skills 必须为数组")
        skills = []
    if len(skills) > MAX_SKILLS:
        errors.append(f"skills 最多 {MAX_SKILLS} 个")
    for index, skill in enumerate(skills):
        if not isinstance(skill, dict) or not isinstance(skill.get("instructions"), str) or not skill["instructions"].strip():
            errors.append(f"skills[{index}] 必须包含非空 instructions")
        elif len(skill["instructions"].encode("utf-8")) > MAX_SKILL_BYTES:
            errors.append(f"skills[{index}].instructions 超过 128 KiB")

    service_providers = root.get("serviceProviders", [])
    if not isinstance(service_providers, list):
        errors.append("serviceProviders 必须为数组")
        service_providers = []
    elif len(service_providers) > 8:
        errors.append("serviceProviders 最多 8 个")
    if service_providers and "services" not in cap_set:
        errors.append("serviceProviders 需要同时声明 capability：services")
    service_provider_ids = set()
    for index, provider in enumerate(service_providers):
        if not isinstance(provider, dict):
            errors.append(f"serviceProviders[{index}] 必须为对象")
            continue
        unknown_keys = set(provider) - {"id", "script", "methods"}
        if unknown_keys:
            errors.append(f"serviceProviders[{index}] 包含不支持的字段：" + ", ".join(sorted(unknown_keys)))
        service_id = provider.get("id")
        if not isinstance(service_id, str) or not PROVIDER_ID_RE.fullmatch(service_id):
            errors.append(f"serviceProviders[{index}].id 不合法")
        elif service_id in service_provider_ids:
            errors.append(f"serviceProviders[{index}].id 重复：{service_id}")
        else:
            service_provider_ids.add(service_id)
        script_path = provider.get("script")
        if not isinstance(script_path, str) or not SCRIPT_RE.fullmatch(script_path):
            errors.append(f"serviceProviders[{index}].script 路径不合法")
        elif script_path not in files:
            errors.append(f"serviceProviders[{index}].script 指向不存在的脚本：{script_path}")
        methods = provider.get("methods")
        if (not isinstance(methods, list) or not 1 <= len(methods) <= 16 or
                any(not isinstance(method, str) or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}", method) for method in methods) or
                len(set(methods)) != len(methods)):
            errors.append(f"serviceProviders[{index}].methods 必须为 1–16 个不重复的合法方法名")

    runtime_families = root.get("runtimeFamilies", [])
    if not isinstance(runtime_families, list):
        errors.append("runtimeFamilies 必须为数组")
        runtime_families = []
    elif len(runtime_families) > 4:
        errors.append("runtimeFamilies 最多 4 个")
    if runtime_families and "runtime_families" not in cap_set:
        errors.append("runtimeFamilies 需要同时声明 capability：runtime_families")
    builtin_runtime_ids = {"python", "node", "jdk", "go", "rust", "android", "gradle"}
    runtime_family_ids = set()
    for index, family in enumerate(runtime_families):
        if not isinstance(family, dict):
            errors.append(f"runtimeFamilies[{index}] 必须为对象")
            continue
        unknown_keys = set(family) - {"id", "displayName", "versions"}
        if unknown_keys:
            errors.append(f"runtimeFamilies[{index}] 包含不支持的字段：" + ", ".join(sorted(unknown_keys)))
        family_id = family.get("id")
        if not isinstance(family_id, str) or not re.fullmatch(r"[a-z][a-z0-9-]{1,23}", family_id):
            errors.append(f"runtimeFamilies[{index}].id 不合法")
        elif family_id in builtin_runtime_ids:
            errors.append(f"runtimeFamilies[{index}].id 与内置运行时冲突：{family_id}")
        elif family_id in runtime_family_ids:
            errors.append(f"runtimeFamilies[{index}].id 重复：{family_id}")
        else:
            runtime_family_ids.add(family_id)
        display_name = family.get("displayName")
        if not isinstance(display_name, str) or not display_name.strip() or len(display_name.strip()) > 48:
            errors.append(f"runtimeFamilies[{index}].displayName 不合法")
        versions = family.get("versions")
        if not isinstance(versions, list) or not 1 <= len(versions) <= 8:
            errors.append(f"runtimeFamilies[{index}].versions 必须为 1–8 个版本对象")
            continue
        version_ids = set()
        for vindex, version in enumerate(versions):
            if not isinstance(version, dict):
                errors.append(f"runtimeFamilies[{index}].versions[{vindex}] 必须为对象")
                continue
            version_id = version.get("version")
            if not isinstance(version_id, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._+-]{0,40}", version_id):
                errors.append(f"runtimeFamilies[{index}].versions[{vindex}].version 不合法")
            elif version_id in version_ids:
                errors.append(f"runtimeFamilies[{index}].versions 重复版本：{version_id}")
            else:
                version_ids.add(version_id)
            if version.get("stripComponents") not in (0, 1):
                errors.append(f"runtimeFamilies[{index}].versions[{vindex}].stripComponents 必须为 0 或 1")
            install_bytes = version.get("installBytes")
            if not isinstance(install_bytes, int) or not 1 <= install_bytes <= 6 * 1024 * 1024 * 1024:
                errors.append(f"runtimeFamilies[{index}].versions[{vindex}].installBytes 不合法")
            commands = version.get("commands")
            if (not isinstance(commands, list) or not 1 <= len(commands) <= 16 or
                    any(not isinstance(command, str) or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._+-]{0,63}", command) for command in commands) or
                    len(set(commands)) != len(commands)):
                errors.append(f"runtimeFamilies[{index}].versions[{vindex}].commands 必须为 1–16 个不重复的合法命令名")
                commands = []
            version_args = version.get("versionArgs")
            if (not isinstance(version_args, list) or not 1 <= len(version_args) <= 16 or
                    any(not isinstance(arg, str) or not arg.strip() or len(arg) > 128 for arg in version_args) or
                    (commands and version_args[0] not in commands)):
                errors.append(f"runtimeFamilies[{index}].versions[{vindex}].versionArgs 不合法且首项必须属于 commands")
            expected = version.get("versionExpect")
            if not isinstance(expected, str) or not expected.strip() or len(expected.strip()) > 64:
                errors.append(f"runtimeFamilies[{index}].versions[{vindex}].versionExpect 不合法")
            artifacts = version.get("artifacts")
            if not isinstance(artifacts, list) or not 1 <= len(artifacts) <= 4:
                errors.append(f"runtimeFamilies[{index}].versions[{vindex}].artifacts 必须为 1–4 个制品对象")
                continue
            artifact_ids = set()
            sizes = 0
            for aindex, artifact in enumerate(artifacts):
                prefix = f"runtimeFamilies[{index}].versions[{vindex}].artifacts[{aindex}]"
                if not isinstance(artifact, dict):
                    errors.append(f"{prefix} 必须为对象")
                    continue
                unknown_keys = set(artifact) - {"id", "fileName", "url", "sha256", "sizeBytes"}
                if unknown_keys:
                    errors.append(f"{prefix} 包含不支持的字段：" + ", ".join(sorted(unknown_keys)))
                artifact_id = artifact.get("id")
                if not isinstance(artifact_id, str) or not re.fullmatch(r"[a-z0-9][a-z0-9._-]{1,63}", artifact_id) or artifact_id in artifact_ids:
                    errors.append(f"{prefix}.id 不合法或重复")
                else:
                    artifact_ids.add(artifact_id)
                if not isinstance(artifact.get("fileName"), str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._+-]{0,127}", artifact.get("fileName", "")):
                    errors.append(f"{prefix}.fileName 不合法")
                url = artifact.get("url")
                if not isinstance(url, str) or not url.startswith("https://") or len(url) > 2048:
                    errors.append(f"{prefix}.url 必须是 https 地址")
                if not isinstance(artifact.get("sha256"), str) or not re.fullmatch(r"[0-9a-f]{64}", artifact.get("sha256", "")):
                    errors.append(f"{prefix}.sha256 必须是 64 位小写十六进制")
                size = artifact.get("sizeBytes")
                if not isinstance(size, int) or not 1 <= size <= 1536 * 1024 * 1024:
                    errors.append(f"{prefix}.sizeBytes 不合法")
                else:
                    sizes += size
            if isinstance(install_bytes, int) and install_bytes < sizes:
                errors.append(f"runtimeFamilies[{index}].versions[{vindex}].installBytes 不能小于制品总大小")

    connector_catalog = root.get("connectorCatalog", [])
    if not isinstance(connector_catalog, list):
        errors.append("connectorCatalog 必须为数组")
        connector_catalog = []
    elif len(connector_catalog) > 16:
        errors.append("connectorCatalog 最多 16 个")
    if connector_catalog and not {"mcp", "network"}.issubset(cap_set):
        errors.append("connectorCatalog 需要同时声明 capability：mcp、network")
    connector_ids = set()
    allowed_connector_categories = {"office", "email", "dev", "data", "collab", "design", "commerce", "cloud", "bot", "local"}
    allowed_connector_auths = {"oauth", "bearer", "headers", "url_key", "public", "command", "manual", "custom"}
    for index, entry in enumerate(connector_catalog):
        if not isinstance(entry, dict):
            errors.append(f"connectorCatalog[{index}] 必须为对象")
            continue
        unknown = set(entry) - {
            "id", "name", "description", "category", "auth", "keywords", "endpoint", "monogram", "color", "domestic",
            "tokenUrl", "hint", "headersTemplate", "keyParam", "command", "environmentTemplate",
            "optionalEnvironmentTemplate", "cookieLoginUrl", "cookieEnvKey", "oauthCallbackPath",
        }
        if unknown:
            errors.append(f"connectorCatalog[{index}] 包含不支持的字段：" + ", ".join(sorted(unknown)))
        connector_id = entry.get("id")
        if not isinstance(connector_id, str) or not re.fullmatch(r"[a-z0-9][a-z0-9._-]{1,63}", connector_id):
            errors.append(f"connectorCatalog[{index}].id 不合法")
        elif connector_id in connector_ids:
            errors.append(f"connectorCatalog[{index}].id 重复：{connector_id}")
        else:
            connector_ids.add(connector_id)
        name = entry.get("name")
        if not isinstance(name, str) or not name.strip() or len(name.strip()) > 48:
            errors.append(f"connectorCatalog[{index}].name 不合法")
        description = entry.get("description")
        if not isinstance(description, str) or not description.strip() or len(description.strip()) > 240:
            errors.append(f"connectorCatalog[{index}].description 不合法")
        if entry.get("category") not in allowed_connector_categories:
            errors.append(f"connectorCatalog[{index}].category 不合法")
        auth = entry.get("auth")
        if auth not in allowed_connector_auths:
            errors.append(f"connectorCatalog[{index}].auth 不合法")
        keywords = entry.get("keywords", [])
        if not isinstance(keywords, list) or len(keywords) > 8:
            errors.append(f"connectorCatalog[{index}].keywords 必须为不超过 8 项的字符串数组")
        else:
            normalized_keywords = set()
            for keyword in keywords:
                if (not isinstance(keyword, str) or not (2 <= len(keyword.strip()) <= 24)
                        or any(ord(ch) < 32 or ord(ch) == 127 for ch in keyword.strip())):
                    errors.append(f"connectorCatalog[{index}].keywords 每项长度须为 2-24 且不能含控制字符")
                    break
                lowered = keyword.strip().lower()
                if lowered in normalized_keywords:
                    errors.append(f"connectorCatalog[{index}].keywords 不能重复")
                    break
                normalized_keywords.add(lowered)
        endpoint = entry.get("endpoint", "")
        if not isinstance(endpoint, str) or len(endpoint) > 512:
            errors.append(f"connectorCatalog[{index}].endpoint 不合法")
        elif endpoint and not endpoint.startswith("https://"):
            errors.append(f"connectorCatalog[{index}].endpoint 必须是 https 地址")
        elif auth in {"oauth", "bearer", "headers", "url_key", "public"} and not endpoint:
            errors.append(f"connectorCatalog[{index}] 在 auth={auth} 时必须填写 endpoint")
        if auth == "command" and (not isinstance(entry.get("command"), str) or not entry.get("command", "").strip()):
            errors.append(f"connectorCatalog[{index}] 在 auth=command 时必须填写 command")
        if auth == "headers" and (not isinstance(entry.get("headersTemplate"), str) or not entry.get("headersTemplate", "").strip()):
            errors.append(f"connectorCatalog[{index}] 在 auth=headers 时必须填写 headersTemplate")
        if "color" in entry and entry.get("color") and not re.fullmatch(r"#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})", str(entry.get("color"))):
            errors.append(f"connectorCatalog[{index}].color 必须为 #RRGGBB 或 #AARRGGBB")
        if "tokenUrl" in entry and entry.get("tokenUrl") and (not isinstance(entry.get("tokenUrl"), str) or not entry.get("tokenUrl").startswith("https://")):
            errors.append(f"connectorCatalog[{index}].tokenUrl 必须是 https 地址")

    chat_suggestions = root.get("chatSuggestions", [])
    if not isinstance(chat_suggestions, list):
        errors.append("chatSuggestions 必须为数组")
        chat_suggestions = []
    if len(chat_suggestions) > 8:
        errors.append("chatSuggestions 最多 8 个")
    suggestion_ids: set[str] = set()
    allowed_suggestion_icons = {"sparkles", "code", "search", "edit", "extension", "chat"}
    for index, item in enumerate(chat_suggestions):
        if not isinstance(item, dict):
            errors.append(f"chatSuggestions[{index}] 必须为对象")
            continue
        unknown = set(item) - {"id", "title", "prompt", "icon", "priority"}
        if unknown:
            errors.append(f"chatSuggestions[{index}] 包含不支持的字段：" + ", ".join(sorted(unknown)))
        suggestion_id = item.get("id")
        if not isinstance(suggestion_id, str) or not re.fullmatch(r"[a-z0-9][a-z0-9._-]{1,63}", suggestion_id):
            errors.append(f"chatSuggestions[{index}].id 不合法")
        elif suggestion_id in suggestion_ids:
            errors.append(f"chatSuggestions[{index}].id 重复：{suggestion_id}")
        else:
            suggestion_ids.add(suggestion_id)
        title = item.get("title")
        if (not isinstance(title, str) or not title.strip() or len(title.strip()) > 48
                or any(ord(ch) < 32 or ord(ch) == 127 for ch in title.strip())):
            errors.append(f"chatSuggestions[{index}].title 必须为 1-48 字且不能含控制字符")
        prompt = item.get("prompt")
        if (not isinstance(prompt, str) or not prompt.strip() or len(prompt.strip()) > 2000):
            errors.append(f"chatSuggestions[{index}].prompt 必须为 1-2000 字")
        icon = item.get("icon", "sparkles")
        if not isinstance(icon, str) or icon.lower() not in allowed_suggestion_icons:
            errors.append(f"chatSuggestions[{index}].icon 不合法")
        priority = item.get("priority", 0)
        if isinstance(priority, bool) or not isinstance(priority, int) or not (-1000 <= priority <= 1000):
            errors.append(f"chatSuggestions[{index}].priority 必须为 -1000 到 1000 的整数")

    capability_payloads = (
        ("agent_hooks", ("hooks", "toolReviews")),
        ("agent_observer", ("observers",)),
        ("agent_workflow", ("workflows",)),
        ("tts", ("tts",)),
        ("execution_backend", ("executionBackends",)),
        ("execution_environment", ("executionEnvironments",)),
        ("context", ("context",)),
        ("scheduler", ("scheduler",)),
        ("prompt", ("promptSegments",)),
        ("prompt_override", ("promptPresets",)),
        ("agent_presets", ("agentPresets",)),
        ("agent_controls", ("agentControls",)),
        ("model", ("providerAdapters",)),
        ("ui", ("uiPages", "features", "composerMenu", "browserUi", "chatSlots", "chatSuggestions", "themes", "startupAnimations")),
    )
    for capability, payload_names in capability_payloads:
        present = any(bool(root.get(payload)) for payload in payload_names)
        if (capability in cap_set) != present:
            errors.append(f"capability {capability} 与对应 payload 必须同时存在或同时缺省")
    scheduler = root.get("scheduler")
    has_events = isinstance(scheduler, dict) and bool(scheduler.get("events"))
    for capability in ("event", "background_events"):
        if (capability in cap_set) != has_events:
            errors.append(f"capability {capability} 与 scheduler.events 必须同时存在或同时缺省")
    if isinstance(scheduler, dict) and scheduler.get("tasks") and "background_events" not in cap_set:
        errors.append("scheduler.tasks 要求 background_events capability")

    multimodal_providers = root.get("multimodalProviders", [])
    if not isinstance(multimodal_providers, list):
        errors.append("multimodalProviders 必须为数组")
        multimodal_providers = []
    if len(multimodal_providers) > 8:
        errors.append("multimodalProviders 最多 8 个")
    if multimodal_providers and not {"multimodal_generation", "network"}.issubset(cap_set):
        errors.append("存在 multimodalProviders 时必须声明 multimodal_generation 与 network")
    provider_ids: set[str] = set()
    for index, provider in enumerate(multimodal_providers):
        if not isinstance(provider, dict):
            errors.append(f"multimodalProviders[{index}] 必须为对象")
            continue
        unknown_keys = set(provider) - {"providerId", "kinds", "label", "summary", "script"}
        if unknown_keys:
            errors.append(f"multimodalProviders[{index}] 包含不支持的字段：" + ", ".join(sorted(unknown_keys)))
        provider_id = provider.get("providerId")
        if not isinstance(provider_id, str) or not PROVIDER_ID_RE.fullmatch(provider_id):
            errors.append(f"multimodalProviders[{index}].providerId 必须为 2–64 位小写字母、数字、点、下划线或连字符且以字母开头")
        elif provider_id in provider_ids:
            errors.append(f"multimodalProviders[{index}].providerId 重复：{provider_id}")
        else:
            provider_ids.add(provider_id)
        kinds = provider.get("kinds")
        if not isinstance(kinds, list) or not 1 <= len(kinds) <= 3 or not all(isinstance(kind, str) and kind in {"image", "video", "audio"} for kind in kinds) or len(set(kinds)) != len(kinds):
            errors.append(f"multimodalProviders[{index}].kinds 必须为 image/video/audio 的非空不重复数组")
        label = provider.get("label")
        if not isinstance(label, str) or not label.strip() or len(label) > 64 or any(ord(char) < 32 for char in label):
            errors.append(f"multimodalProviders[{index}].label 必须为 1–64 字符的显示名称")
        summary = provider.get("summary", "")
        if not isinstance(summary, str) or len(summary) > 240 or any(ord(char) < 32 for char in summary):
            errors.append(f"multimodalProviders[{index}].summary 必须为不超过 240 字符的字符串")
        script = provider.get("script")
        if not isinstance(script, str) or not PROVIDER_SCRIPT_RE.fullmatch(script):
            errors.append(f"multimodalProviders[{index}].script 必须匹配 providers/<名称>.js")
        elif script not in files:
            errors.append(f"multimodalProviders[{index}].script 不存在：{script}")
        elif not files[script] or len(files[script]) > quota["script"]:
            errors.append(f"multimodalProviders[{index}].script 不能为空且不得超过 {quota['script'] // 1024} KiB")

    if "tools" in root and "agent_tools" not in cap_set and tools:
        errors.append("存在 tools payload 但未声明 agent_tools")
    if "skills" in root and "skills" not in cap_set and skills:
        errors.append("存在 skills payload 但未声明 skills")
    if "mcpServers" in root and "mcp" not in cap_set and root["mcpServers"]:
        errors.append("存在 mcpServers payload 但未声明 mcp")

    referenced_scripts = set()
    def collect_scripts(value: object) -> None:
        if isinstance(value, dict):
            script = value.get("script")
            if isinstance(script, str):
                referenced_scripts.add(script)
            for child in value.values():
                collect_scripts(child)
        elif isinstance(value, list):
            for child in value:
                collect_scripts(child)
    collect_scripts(root)
    for path in files:
        if (path.endswith(".js") and path not in referenced_scripts
                and not path.startswith(("lib/", "modules/", "node_modules/", "sidecar/", "resources/", "skills/", "references/", "ui/", "assets/docs/"))):
            errors.append(f"脚本未被任何 payload 引用：{path}")

    if sum(map(len, files.values())) > quota["expanded"]:
        errors.append(f"ETAP 解压内容总量超过该运行时上限 {quota['expanded'] // (1024 * 1024)} MiB")

    return root, errors


def init_plugin(destination: Path, plugin_id: str, name: str) -> None:
    if not ID_RE.fullmatch(plugin_id):
        fail("插件 ID 格式无效：使用小写字母/数字开头，以及小写字母、数字、点、下划线、连字符")
    if destination.exists() and any(destination.iterdir()):
        fail(f"目标目录非空，拒绝覆盖：{destination}")
    destination.mkdir(parents=True, exist_ok=True)
    template = Path(__file__).parent / "template"
    files = {
        "manifest.json": json.loads((template / "manifest.json").read_text(encoding="utf-8")),
        "tools/hello.js": (template / "tools/hello.js").read_text(encoding="utf-8"),
    }
    files["manifest.json"]["manifest"]["id"] = plugin_id
    files["manifest.json"]["manifest"]["name"] = name
    for relative, content in files.items():
        path = destination / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(content, ensure_ascii=False, indent=2) + "\n" if isinstance(content, dict) else content, encoding="utf-8")
    print(f"已创建插件模板：{destination}")
    print("下一步：python etap.py validate <插件目录>；修改 tools/hello.js 和 manifest.json")


def main() -> int:
    parser = argparse.ArgumentParser(description="Eta ETAP 插件：初始化、校验与打包")
    commands = parser.add_subparsers(dest="command", required=True)
    init = commands.add_parser("init", help="生成最小 JS 工具插件模板")
    init.add_argument("plugin_id")
    init.add_argument("name")
    init.add_argument("--out", type=Path, default=None)
    validate_cmd = commands.add_parser("validate", help="检查 ETAP 目录合同")
    validate_cmd.add_argument("directory", type=Path)
    pack = commands.add_parser("pack", help="检查并生成可导入 .etap 包")
    pack.add_argument("directory", type=Path)
    pack.add_argument("--out", type=Path, default=None)
    args = parser.parse_args()
    try:
        if args.command == "init":
            destination = args.out or Path(args.plugin_id)
            init_plugin(destination, args.plugin_id, args.name)
            return 0
        files = package_files(args.directory)
        manifest, errors = validate(files)
        if errors:
            for error in errors:
                print(f"错误：{error}", file=sys.stderr)
            return 2
        if args.command == "validate":
            print(f"通过：{manifest['manifest']['id']}，{len(files)} 个文件。仍需在 Eta 中导入并显式授权验证运行时行为。")
            return 0
        runtime_name = manifest["manifest"].get("runtime", "JS")
        pack_quota = RUNTIME_QUOTAS.get(runtime_name, V8_QUOTA)
        if sum(map(len, files.values())) > pack_quota["expanded"]:
            fail(f"ETAP 解压内容总量超过该运行时上限 {pack_quota['expanded'] // (1024 * 1024)} MiB")
        output = args.out or args.directory.with_suffix(".etap")
        output.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            for name, data in sorted(files.items()):
                archive.writestr(name, data)
        if output.stat().st_size > pack_quota["archive"]:
            output.unlink(missing_ok=True)
            fail(f"生成包超过该运行时上限 {pack_quota['archive'] // (1024 * 1024)} MiB")
        print(f"已打包：{output}（{output.stat().st_size} 字节）")
        print("提示：此工具做本地静态合同校验；请再用 Eta 导入、显式授权并验证运行时行为。")
        return 0
    except (ValueError, OSError, zipfile.BadZipFile) as exc:
        print(f"失败：{exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
