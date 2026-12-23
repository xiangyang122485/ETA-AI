---
name: etap-plugin-dev
description: Create, modify, validate, and package external Eta ETAP plugins. Use when building an Eta plugin, editing manifest.json or plugin JavaScript, preparing a .etap package, or diagnosing Eta plugin import, capability, or runtime errors. This skill targets external ETAP only, not built-in Kotlin plugins.
---

# Eta ETAP Plugin Development

## Workflow

1. Read `docs/ETAP_PLUGIN_DEVELOPMENT.md` and inspect the closest fixture under `samples/plugins/` before authoring.
2. Confirm the request is for external ETAP. Do not represent host-only Kotlin extension points, Android APIs, Compose/View injection, arbitrary runtime/process execution, or unverified test contracts as available plugin APIs.
3. For a new plugin, generate the minimal template with `python tools/etap-devkit/etap.py init <id> <name> --out <directory>`; then implement only requested behavior.
4. Keep `runtime` as `JS`, `defaultEnabled=false`, `essential=false`, `maxCrashes=1`, and omit `entry`. Request only necessary capabilities. Treat tool inputs and external responses as untrusted.
5. Run `python tools/etap-devkit/etap.py validate <directory>`, then `pack` to produce `.etap`. Explain that this local validator covers common structure but does not replace Eta's loader or runtime.
6. When feasible, verify using Eta import, explicit capability review/grants, manual enablement, golden-path execution, revocation, disable, and uninstall. Never claim device verification unless actually performed.
7. Before handoff, inspect the archive member list; exclude keys, tokens, user/device data, local paths, build output, and unrelated workspace files. Include readable source and third-party notices as applicable.

## Contract guardrails

- Tools: exactly one executor (`script`, allowlisted `browserAction`, or allowlisted `fileOperation`); function schema name matches tool name; required capabilities are declared in the manifest.
- Skills, UI, MCP, context, hooks, observers, workflows, scheduler, events, provider adapters, TTS, execution environments, and execution backends require matching payloads and capabilities. Read the current loader before generating advanced payloads.
- MCP requires `mcp` + `network`; model adapters require `model` + `network`; execution environments require `execution_environment` + `terminal`; background events require both `event` and `background_events`.
- Secret settings require `secrets`, a `type=secret` setting, and an empty default.
- Local SHA-256 pin is content integrity, not publisher authentication.
