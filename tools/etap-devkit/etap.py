#!/usr/bin/env python3
"""Create, validate, and package basic Eta ETAP plugins."""

from __future__ import annotations

import argparse
import json
import re
import sys
import zipfile
from pathlib import Path, PurePosixPath

MAX_ARCHIVE_BYTES = 4 * 1024 * 1024
MAX_ENTRIES = 32
MAX_MANIFEST_BYTES = 128 * 1024
MAX_SCRIPT_BYTES = 128 * 1024
MAX_SKILL_BYTES = 64 * 1024
MAX_TOOLS = 16
MAX_SKILLS = 16
MAX_DEX_BYTES = 3 * 1024 * 1024
MAX_JSON_DEPTH = 32
ID_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{1,63}$")
SCRIPT_RE = re.compile(r"^(tools|hooks|events)/[a-zA-Z0-9._-]{1,80}\.js$")
PROVIDER_SCRIPT_RE = re.compile(r"^providers/[a-zA-Z0-9._-]{1,80}\.js$")
PROVIDER_ID_RE = re.compile(r"^[a-z][a-z0-9._-]{1,63}$")
DEX_ENTRY_RE = re.compile(r"^dex/[a-zA-Z0-9._-]{1,80}\.dex$")
DEX_CLASS_RE = re.compile(r"^[A-Za-z_$][A-Za-z0-9_$]*(\.[A-Za-z_$][A-Za-z0-9_$]*)+$")
TOOL_NAME_RE = re.compile(r"^[a-z][a-z0-9_]*$")
SIDECAR_SCRIPT_RE = re.compile(r"^sidecar/[a-zA-Z0-9][a-zA-Z0-9._-]{0,59}(/[a-zA-Z0-9][a-zA-Z0-9._-]{0,59}){0,4}\.(mjs|js)$")
SERVICE_RE = re.compile(r"^[a-z][a-z0-9._-]{1,79}$")
ALLOWED_CAPABILITIES = {
    "sidecar", "sidecar_plugin",
    "tts", "execution_backend", "agent_tools", "agent_observer", "agent_workflow",
    "agent_hooks", "skills", "prompt", "prompt_override", "ui", "mcp", "model",
    "network", "secrets", "context", "scheduler", "event", "background_events",
    "execution_environment", "terminal", "storage", "files", "device", "ui_automation", "image_generation", "multimodal_generation",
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
                and not SIDECAR_SCRIPT_RE.fullmatch(relative) and not DEX_ENTRY_RE.fullmatch(relative)):
            fail(f"ETAP 不允许此文件路径：{relative}（只允许 manifest.json、tools/hooks/events/providers 下的 JS、sidecar 下的 .mjs/.js 模块、dex/*.dex；skills/*.md 作为源码说明忽略）")
        files[relative] = path.read_bytes()
    return files


def json_depth(value: object) -> int:
    if isinstance(value, dict):
        return 1 + max((json_depth(item) for item in value.values()), default=0)
    if isinstance(value, list):
        return 1 + max((json_depth(item) for item in value), default=0)
    return 0


def validate_dex(root: dict, manifest: dict, files: dict[str, bytes], errors: list[str]) -> None:
    if set(root) - {"manifest", "dex", "tools"}:
        errors.append("DEX 包根节点只允许 manifest、dex、tools")
    capabilities = manifest.get("capabilities", [])
    if capabilities != ["agent_tools"]:
        errors.append('DEX 包当前只允许 capabilities=["agent_tools"]')
    entry = manifest.get("entry")
    if not isinstance(entry, str) or not DEX_ENTRY_RE.fullmatch(entry):
        errors.append("DEX 包必须声明 dex/<name>.dex 形式的 manifest.entry")
        entry = None
    dex_descriptor = root.get("dex")
    if not isinstance(dex_descriptor, dict) or set(dex_descriptor) != {"className"}:
        errors.append("DEX 包必须提供仅含 className 的 dex 对象")
        className = None
    else:
        className = dex_descriptor.get("className")
        if not isinstance(className, str) or not DEX_CLASS_RE.fullmatch(className):
            errors.append("dex.className 必须是完整 Java/Kotlin 类名")
    expected = {"manifest.json"} | ({entry} if entry else set())
    if set(files) != expected:
        errors.append("DEX 包只能包含 manifest.json 与 manifest.entry 指向的一个 dex 文件")
    if entry and entry in files:
        payload = files[entry]
        if len(payload) > MAX_DEX_BYTES:
            errors.append("dex 文件超过 3 MiB")
        if len(payload) < 112 or payload[:4] != b"dex\n" or not all(48 <= payload[i] <= 57 for i in range(4, 7)) or payload[7] != 0:
            errors.append("dex 文件头无效（需要标准 dex\\n0xx 文件）")
    tools = root.get("tools")
    if not isinstance(tools, list) or not (1 <= len(tools) <= MAX_TOOLS):
        errors.append(f"DEX 包必须声明 1–{MAX_TOOLS} 个 tools")
        return
    names: set[str] = set()
    for index, tool in enumerate(tools):
        if not isinstance(tool, dict):
            errors.append(f"tools[{index}] 必须为对象")
            continue
        if set(tool) - {"name", "schema", "risk"} or not {"name", "schema"} <= set(tool):
            errors.append(f"tools[{index}] 只允许 name、schema、可选 risk")
        name = tool.get("name")
        if not isinstance(name, str) or not TOOL_NAME_RE.fullmatch(name) or len(name) > 40:
            errors.append(f"tools[{index}].name 必须匹配 ^[a-z][a-z0-9_]*$ 且不超过 40 字符")
        elif name in names:
            errors.append(f"tools[{index}].name 重复：{name}")
        else:
            names.add(name)
        if tool.get("risk", "HIGH_RISK") not in ("READ_ONLY", "ACTION", "HIGH_RISK"):
            errors.append(f"tools[{index}].risk 无效")
        schema = tool.get("schema")
        function = schema.get("function") if isinstance(schema, dict) else None
        parameters = function.get("parameters") if isinstance(function, dict) else None
        if not (isinstance(schema, dict) and schema.get("type") == "function" and isinstance(function, dict)
                and function.get("name") == name and isinstance(parameters, dict) and parameters.get("type") == "object"):
            errors.append(f"tools[{index}].schema 必须是名称匹配的 function/object schema")


def validate(files: dict[str, bytes]) -> tuple[dict, list[str]]:
    errors: list[str] = []
    if "manifest.json" not in files:
        fail("缺少根目录 manifest.json")
    if len(files) > MAX_ENTRIES:
        errors.append(f"文件数超过 {MAX_ENTRIES}")
    manifest_data = files["manifest.json"]
    if len(manifest_data) > MAX_MANIFEST_BYTES:
        errors.append("manifest.json 超过 128 KiB")
    try:
        root = json.loads(manifest_data.decode("utf-8"))
    except (UnicodeError, json.JSONDecodeError) as exc:
        fail(f"manifest.json 不是有效 UTF-8 JSON：{exc}")
    if not isinstance(root, dict) or not isinstance(root.get("manifest"), dict):
        fail("manifest.json 必须包含 manifest 对象")
    if json_depth(root) > MAX_JSON_DEPTH:
        errors.append("JSON 嵌套深度超过 32")
    manifest = root["manifest"]
    plugin_id = manifest.get("id")
    if not isinstance(plugin_id, str) or not ID_RE.fullmatch(plugin_id):
        errors.append("manifest.id 必须为 2–64 位小写字母、数字、点、下划线或连字符，且以字母/数字开头")
    if not isinstance(manifest.get("name"), str) or not manifest["name"].strip():
        errors.append("manifest.name 不能为空")
    if not isinstance(manifest.get("version"), str) or not manifest["version"].strip():
        errors.append("manifest.version 不能为空")
    runtime = manifest.get("runtime")
    if runtime not in ("JS", "DEX"):
        errors.append('外部 ETAP 只接受 runtime="JS" 或实验性的 runtime="DEX"')
    if manifest.get("defaultEnabled", False) is not False:
        errors.append("外部插件必须 defaultEnabled=false，需由用户手动启用")
    if manifest.get("essential", False) is not False:
        errors.append("外部插件必须 essential=false")
    if manifest.get("maxCrashes", 1) != 1:
        errors.append("外部 ETAP 当前要求 maxCrashes=1")
    if runtime == "DEX":
        validate_dex(root, manifest, files, errors)
        return root, errors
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
    for capability, payload in (("agent_tools", "tools"), ("skills", "skills"), ("mcp", "mcpServers")):
        has_payload = bool(root.get(payload))
        if (capability in cap_set) != has_payload:
            errors.append(f"capability {capability} 与 {payload} payload 必须同时存在或同时缺省")
    if "mcp" in cap_set and "network" not in cap_set:
        errors.append("声明 mcp 时必须同时声明 network")
    if "model" in cap_set and "network" not in cap_set:
        errors.append("声明 model 时必须同时声明 network")
    if "network" in cap_set and not ({"mcp", "model", "image_generation", "multimodal_generation"} & cap_set):
        errors.append("network 不能单独声明，必须与 mcp、model、image_generation 或 multimodal_generation 配套")
    if "multimodal_generation" in cap_set and "network" not in cap_set:
        errors.append("声明 multimodal_generation 时必须同时声明 network")
    if "execution_environment" in cap_set and "terminal" not in cap_set:
        errors.append("execution_environment 必须同时声明 terminal")
    if "storage" in cap_set and "execution_environment" not in cap_set:
        errors.append("storage 必须同时声明 execution_environment")
    sidecar_plugins = root.get("sidecarPlugins", [])
    if not isinstance(sidecar_plugins, list):
        errors.append("sidecarPlugins 必须为数组")
        sidecar_plugins = []
    if len(sidecar_plugins) > 8:
        errors.append("sidecarPlugins 最多 8 个")
    if ("sidecar_plugin" in cap_set) != bool(sidecar_plugins):
        errors.append("capability sidecar_plugin 与 sidecarPlugins payload 必须同时存在或同时缺省")
    sidecar_ids = set()
    for index, item in enumerate(sidecar_plugins):
        if not isinstance(item, dict):
            errors.append(f"sidecarPlugins[{index}] 必须为对象")
            continue
        unknown_keys = set(item) - {"id", "entry", "provides", "requires", "timeoutMs", "compat", "config"}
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
            errors.append(f"sidecarPlugins[{index}].entry 必须匹配 sidecar/<模块目录>/<入口>.mjs|js 或 sidecar/<入口>.mjs")
        elif entry not in files:
            errors.append(f"sidecarPlugins[{index}].entry 不存在：{entry}")
        else:
            relative_entry = entry[len("sidecar/"):]
            if "/" in relative_entry:
                folder = relative_entry.split("/", 1)[0]
                prefix = f"sidecar/{folder}/"
                module_paths = [path for path in files if path.startswith(prefix)]
                total_bytes = sum(len(files[path]) for path in module_paths)
                if len(module_paths) > 24:
                    errors.append(f"sidecarPlugins[{index}] 模块数量超过 24 个")
                if total_bytes > 1024 * 1024:
                    errors.append(f"sidecarPlugins[{index}] 模块总大小超过 1 MiB")
                for module_path in module_paths:
                    if len(files[module_path]) > 256 * 1024:
                        errors.append(f"sidecarPlugins[{index}] 模块超过 256 KiB：{module_path}")
                        break
            elif len(files[entry]) > 256 * 1024:
                errors.append(f"sidecarPlugins[{index}] 脚本超过 256 KiB")
        for key in ("provides", "requires"):
            services = item.get(key, [])
            if not isinstance(services, list) or len(services) > 8 or any(not isinstance(s, str) or not SERVICE_RE.fullmatch(s) for s in services):
                errors.append(f"sidecarPlugins[{index}].{key} 必须是最多 8 个合法服务名")
            elif len(set(services)) != len(services):
                errors.append(f"sidecarPlugins[{index}].{key} 不得重复")
        if "timeoutMs" in item:
            timeout = item.get("timeoutMs")
            if isinstance(timeout, bool) or not isinstance(timeout, int) or not 100 <= timeout <= 15000:
                errors.append(f"sidecarPlugins[{index}].timeoutMs 必须为 100..15000 的整数")
        if "compat" in item and item.get("compat") not in {"eta", "cordis"}:
            errors.append(f"sidecarPlugins[{index}].compat 必须为 eta 或 cordis")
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
    if len(sidecar_tools) > 8:
        errors.append("sidecarTools 最多 8 个")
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
    if len(tools) + len(sidecar_tools) > MAX_TOOLS:
        errors.append(f"tools 与 sidecarTools 合计最多 {MAX_TOOLS} 个")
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
        if path.endswith(".js") and len(data) > MAX_SCRIPT_BYTES:
            errors.append(f"脚本超过 128 KiB：{path}")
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
            errors.append(f"skills[{index}].instructions 超过 64 KiB")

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
        ("model", ("providerAdapters",)),
        ("ui", ("uiPages", "features", "browserUi", "themes", "startupAnimations")),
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
        elif not files[script] or len(files[script]) > MAX_SCRIPT_BYTES:
            errors.append(f"multimodalProviders[{index}].script 不能为空且不得超过 128 KiB")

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
        if path.endswith(".js") and path not in referenced_scripts:
            errors.append(f"脚本未被任何 payload 引用：{path}")

    if sum(map(len, files.values())) > MAX_ARCHIVE_BYTES:
        errors.append("ETAP 解压内容总量超过 4 MiB")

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
        if sum(map(len, files.values())) > MAX_ARCHIVE_BYTES:
            fail("ETAP 解压内容总量超过 4 MiB")
        output = args.out or args.directory.with_suffix(".etap")
        output.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            for name, data in sorted(files.items()):
                archive.writestr(name, data)
        if output.stat().st_size > MAX_ARCHIVE_BYTES:
            output.unlink(missing_ok=True)
            fail("生成包超过 4 MiB")
        print(f"已打包：{output}（{output.stat().st_size} 字节）")
        print("提示：此工具做本地静态合同校验；请再用 Eta 导入、显式授权并验证运行时行为。")
        return 0
    except (ValueError, OSError, zipfile.BadZipFile) as exc:
        print(f"失败：{exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
