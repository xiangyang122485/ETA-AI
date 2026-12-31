---
name: transcribe
description: 使用随包脚本转写音频，按任务选择时间戳、说话人分离或纯文本，并记录语言与实际识别结果。
license: Apache-2.0
compatibility: Python、openai SDK；OPENAI_API_KEY；音频文件访问权限
metadata:
  title: 音频转写与说话人整理
  scenario: productivity
  tags: ASR, 转写, 音频
  language: zh-CN
  upstream: openai/skills
---

<!-- Adapted by Maple Code maintainers, 2026-12-15: localized discovery metadata and installed-resource paths. -->

## Maple Code 运行方式

- 所需环境：Python、openai SDK；OPENAI_API_KEY；音频文件访问权限。先检查任务实际需要的依赖，不把安装 Skill 当作已配置外部服务。
- 通过 `skills_read` 返回的资源目录确定本 Skill 的安装位置；下文 `$SKILL_DIR` 指该目录。用 `skills_read_resource` 按需读取随包资料，通过现有终端或已启用的 MCP 执行命令。
- 使用本轮真实可用的工具，不照搬桌面客户端的工具名或固定目录。输出写入用户指定位置；涉及外部发布或写入时沿用用户指定的范围与确认。

# Audio Transcribe

Transcribe audio using OpenAI, with optional speaker diarization when requested. Prefer the bundled CLI for deterministic, repeatable runs.

## Workflow
1. Collect inputs: audio file path(s), desired response format (text/json/diarized_json), optional language hint, and any known speaker references.
2. Verify `OPENAI_API_KEY` is set. If missing, ask the user to set it locally (do not ask them to paste the key).
3. Run the bundled `transcribe_diarize.py` CLI with sensible defaults (fast text transcription).
4. Validate the output: transcription quality, speaker labels, and segment boundaries; iterate with a single targeted change if needed.
5. Save outputs under `output/transcribe/` when working in this repo.

## Decision rules
- Default to `gpt-4o-mini-transcribe` with `--response-format text` for fast transcription.
- If the user wants speaker labels or diarization, use `--model gpt-4o-transcribe-diarize --response-format diarized_json`.
- If audio is longer than ~30 seconds, keep `--chunking-strategy auto`.
- Prompting is not supported for `gpt-4o-transcribe-diarize`.

## Output conventions
- Use `output/transcribe/<job-id>/` for evaluation runs.
- Use `--out-dir` for multiple files to avoid overwriting.

## Dependencies (install if missing)
Prefer `uv` for dependency management.

```
uv pip install openai
```
If `uv` is unavailable:
```
python3 -m pip install openai
```

## Environment
- `OPENAI_API_KEY` must be set for live API calls.
- If the key is missing, instruct the user to create one in the OpenAI platform UI and export it in their shell.
- Never ask the user to paste the full key in chat.

## Skill path (set once)

```bash
# SKILL_DIR is the installed directory reported by skills_read.
export TRANSCRIBE_CLI="$SKILL_DIR/scripts/transcribe_diarize.py"
```

Resolve resources relative to this installed Skill directory, not a desktop home directory.

## CLI quick start
Single file (fast text default):
```
python3 "$TRANSCRIBE_CLI" \
  path/to/audio.wav \
  --out transcript.txt
```

Diarization with known speakers (up to 4):
```
python3 "$TRANSCRIBE_CLI" \
  meeting.m4a \
  --model gpt-4o-transcribe-diarize \
  --known-speaker "Alice=refs/alice.wav" \
  --known-speaker "Bob=refs/bob.wav" \
  --response-format diarized_json \
  --out-dir output/transcribe/meeting
```

Plain text output (explicit):
```
python3 "$TRANSCRIBE_CLI" \
  interview.mp3 \
  --response-format text \
  --out interview.txt
```

## Reference map
- `references/api.md`: supported formats, limits, response formats, and known-speaker notes.
