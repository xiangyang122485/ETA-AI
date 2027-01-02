# ETA AI

[简体中文](README.md) | **English**

[![GitHub Stars](https://img.shields.io/github/stars/Mangi-11/Eta?logo=github&label=Stars&color=1677FF)](https://github.com/Mangi-11/Eta/stargazers)
[![Total GitHub Releases downloads](https://img.shields.io/github/downloads/Mangi-11/Eta/total?logo=github&label=Downloads&color=1677FF)](https://github.com/Mangi-11/Eta/releases)
![minSdk 34](https://img.shields.io/badge/minSdk-34-3DDC84?logo=android&logoColor=white)
![ColorOS & HyperOS](https://img.shields.io/badge/ROM%20Integrations-ColorOS%20%26%20HyperOS-1677FF)
[![GPL-3.0 License](https://img.shields.io/github/license/Mangi-11/Eta?color=1677FF)](LICENSE)

Beyond the fork changes above, this repository retains upstream Eta's main capabilities:

- **System-level assistant and personal context**: notifications, SMS OTPs, calls, calendar, photo text/visual search, recording summaries, clipboard, health data, chat images, and ColorOS Xiaobu Memory / DMP aggregated search data.
- **Native system and first-party actions**: calendar events, alarms and timers, notes, brightness/volume/DND/flashlight/Wi-Fi/Bluetooth/hotspot/NFC/app freezing controls; with Root/LSPosed, cross-app tasks can run on a trusted background virtual display with takeover support.
- **Native digital assistant entry points**: set as the system default digital assistant to wake with screen context via a power-button long press; supports Android 16+ Live Updates/Fluid Cloud, power-button routing, and Google Circle to Search on compatible ROMs.
- **Agent Runtime and mobile toolbox**: parallel Subagents, scheduled tasks, a mobile PTY terminal and Alpine/Debian Linux (PRoot/chroot), web search and built-in browser, AI image generation, long-term memory, Skills, and MCP.
- **Models and interaction**: BYOK, OpenAI/Anthropic/Gemini/Vertex AI protocols, 12 built-in providers, Codex/Grok subscription sign-in, SillyTavern character cards and companionship, mid-run steering, conversation branching, LaTeX rendering, and a native Miuix UI with English/Simplified/Traditional Chinese localization.

---

> The detailed capability documentation below comes from upstream Eta and is kept here for convenience.

**An AI assistant for the LLM era, and an Android-native harness.**

Built-in OEM assistants hold system entry points and on-device memory stores, but tie you to vendor models that lag behind frontier releases and hit commercial and app-ecosystem walls at every turn; third-party mobile agents and containerized desktop agents can access standard permissions like calendars, yet stay confined to an app sandbox cut off from Android internals. Written in Kotlin as an **Android-native harness** with its own `Agent Runtime` and `Agent Loop`, **Eta** calls Android system services, `AppFunctions`, and built-in app interfaces (alarms, notes, calendar) directly, wakes from the power button over any screen for Q&A or task execution, and drives cross-app workflows through its **GUI Agent** on the main screen or silently on a **background virtual display**.

Beyond task execution, a phone is naturally an **always-with-you Personal Agent**. Notifications, texts, photos, and schedules already live on your device, and Eta opens this personal context alongside local long-term memory to the model you choose. On **ColorOS and HyperOS**, dedicated system-level integrations can remap the power button to Eta or Gemini, unlock Google Circle to Search, and access ColorOS **Xiaobu Memory** and **DMP** (the system data service that aggregates cross-app bills, flight and train itineraries, and parcel or food deliveries) alongside your flash-saved notes.

Bring your own API key (**BYOK**). Runs on **Android 14+** devices across phone brands without root; Root and LSPosed unlock deeper personal context and system-level enhancements on demand.

[Download APK](https://github.com/Mangi-11/Eta/releases) · [Screenshots](#screenshots) · [Features](#features) · [Permissions](#permissions--device-support) · [Getting Started](#getting-started) · [Why I Built Eta](docs/WHY_ETA_EN.md)

## Screenshots

<table>
  <tr>
    <th width="33%"><sub>Power-Button Assistant</sub></th>
    <th width="33%"><sub>Back&#8203;ground Virtual Display</sub></th>
    <th width="33%"><sub>Virtual Display Preview &amp; Handoff</sub></th>
  </tr>
  <tr>
    <td width="33%" align="center"><img src="docs/Screenshots/assistant_wake.jpg" alt="Power-Button Assistant"></td>
    <td width="33%" align="center"><img src="docs/Screenshots/virtual_display_capsule.jpg" alt="Background Virtual Display"></td>
    <td width="33%" align="center"><img src="docs/Screenshots/virtual_display_preview.jpg" alt="Virtual Display Preview &amp; Handoff"></td>
  </tr>
  <tr>
    <th width="33%"><sub>On-Device Data &amp; Xiaobu Memory</sub></th>
    <th width="33%"><sub>App&#8203;Functions (3rd-Party APIs)</sub></th>
    <th width="33%"><sub>On-Device Vibe Coding</sub></th>
  </tr>
  <tr>
    <td width="33%" align="center"><img src="docs/Screenshots/personal_context.jpg" alt="On-Device Data &amp; Xiaobu Memory"></td>
    <td width="33%" align="center"><img src="docs/Screenshots/appfunctions.jpg" alt="AppFunctions (3rd-Party APIs)"></td>
    <td width="33%" align="center"><img src="docs/Screenshots/vibe_coding.jpg" alt="On-Device Vibe Coding"></td>
  </tr>
  <tr>
    <th width="33%"><sub>Touch PTY Terminal</sub></th>
    <th width="33%"><sub>Roleplay &amp; Character Cards</sub></th>
    <th width="33%"><sub>Breeno Takeover (Legacy)</sub></th>
  </tr>
  <tr>
    <td width="33%" align="center"><img src="docs/Screenshots/terminal_tui.jpg" alt="Touch PTY Terminal"></td>
    <td width="33%" align="center"><img src="docs/Screenshots/characters.jpg" alt="Roleplay &amp; Character Cards"></td>
    <td width="33%" align="center"><img src="docs/Screenshots/chat_breeno_analysis.jpg" alt="Breeno Takeover (Legacy)"></td>
  </tr>
</table>

## Features

### Personal Context & Proactive Memory

- Reads notifications, calendar events, live location, SMS verification codes, calls, clipboard, audio recordings, and health data on demand, with OCR and visual search across local photos and chat images.
- Queries **Xiaobu Memory** and **ColorOS DMP** on ColorOS, exposing flash-saved Xiaohongshu, Douyin, and Bilibili post or video summaries alongside bills, flight and train itineraries, deliveries, notes, and saved places.
- Maintains three transparent, editable local Markdown files (`FOCUS.md`, `MEMORY.md`, and `RAPPORT.md`), automatically reviewing recent notifications, schedule changes, and device memory in the background to surface timely reminders.

### System Entry, Native APIs & GUI Agent

- Wakes over any app from the power button as Android's default digital assistant to answer questions about the screen or kick off on-device and cross-app tasks (evolved from an early Xposed takeover of Breeno and Super XiaoAI), with Android 16+ `Live Updates` (Fluid Cloud / Super Island) and multi-engine ASR / TTS.
- Calls Android APIs and built-in app interfaces first for calendars, alarms, system notes, device toggles, and app freezing, and discovers or invokes third-party app APIs through Android 16+ `AppFunctions`.
- Pairs accessibility trees with lossless screenshots in a **GUI Agent** that automates cross-app workflows on the main screen, or runs silently by default on a **trusted background virtual display** under Root or LSPosed with an edge-docked live preview and one-tap handoff for checkout or confirmation.
- Optional LSPosed hooks on ColorOS and HyperOS remap long-pressing the power button to Eta or Gemini (preventing the ROM from resetting your default assistant), add accessibility keep-alive protection, and unlock Google Circle to Search.

### Agent Runtime & Mobile Terminal

- Queues messages mid-run, accepts live `Steer` intervention, and branches conversations from any turn, with `/` slash commands and `@` context autocomplete (project files, past chats, MCP tools, and memory docs) in the composer.
- Spawns isolated concurrent `Subagent`s (read-only sandboxing and `Prompt Cache`-preserving `fork`) and runs one-time, recurring, or Cron scheduled tasks.
- Ships an Alpine / Debian Linux environment (rootless `PRoot` or root `su -mm` `chroot` with workspace directory tracking and one-tap `uv`, Node.js, OpenSSH, and APK analysis toolchains).
- Includes a native touch **PTY terminal** powered by **libghostty-vt** to run modern TUI agents such as Claude Code, Codex, and OpenCode on the phone, or pair with root shell for `logcat` debugging and building Magisk modules.

### Models, Bidirectional MCP & Extensions

- Speaks OpenAI (`Responses` and `Chat Completions`), Anthropic, and Gemini (including Vertex AI) protocols across 15 built-in providers, with `models.dev` import, a local Magpie gateway, and Codex / Grok subscription sign-in.
- Installs `Skills` from GitHub or ZIP; connects to remote `Streamable HTTP` MCP servers (with OAuth 2.1) and hosts a local or LAN **`HTTP MCP Server`** (token auth and on-phone approval) so desktop Claude Code or Codex can access your phone's personal context and tools.
- Provides a takeover-ready built-in browser and 6-backend image generation and editing; imports SillyTavern PNG / JSON character cards and worldbooks with full access to personal context and phone tools.
- Built with Miuix, featuring native LaTeX math rendering and English, Simplified Chinese, and Traditional Chinese UI.

## Permissions & Device Support

Each tier builds on the one above it:

| Tier | Requirements | Capabilities / Unlocked Features |
| :--- | :--- | :--- |
| **Standard Devices (No Root)** | Android 14+ (ARM64), any brand, standard OS permissions | Chat & all model providers, Proactive AI & Memory, Skills, bidirectional MCP, Subagents, scheduled tasks, browser, image generation, SillyTavern character cards, terminal & PRoot Linux, calendar / notifications / location / app usage, main-screen GUI Agent, and native digital assistant wake. |
| **Rooted Devices** | Root access granted (Magisk / KernelSU) | Trusted background virtual display, root shell & `su -mm` Linux chroot, system toggles & app freezing, built-in app actions (alarms, system notes, and `AppFunctions` root fallback), deeper on-device data (SMS & OTPs, call logs, photo OCR & visual search, health, and chat images), ColorOS DMP aggregated search, and unencrypted Xiaobu Memory snapshots. |
| **LSPosed + Compatible ROMs** | LSPosed module enabled with target scopes on ColorOS / HyperOS | Background virtual display enhancement, accessibility keep-alive protection, ColorOS / HyperOS power-button remapping to Eta or Gemini (with default-assistant lock), Google Circle to Search (gesture bar long press or two-finger press), and in-process access to encrypted Xiaobu Memory databases. |

## Getting Started

1. Download and install the APK from [Releases](https://github.com/Mangi-11/Eta/releases), then open **Model providers** to configure and add a model.
2. Grant the permissions you need in **Permissions** or system settings, and enable autostart and lock Eta in Recents.
3. *(Optional)* Open **Linux tool environment** to install Alpine or Debian and optional toolchains.
4. *(Optional, for Root / LSPosed devices)* Grant Root access to Eta, activate the Eta module in LSPosed Manager, select the required scopes, and reboot your phone.

> **Privacy note**: Task context, images, and tool outputs are sent to the model provider you configure. Conversations, memory volumes, and tool logs stay in private local app storage on your device, with Markdown export and full database backup and restore.

## Documentation

*(Documents below are in Chinese unless noted otherwise.)*

- [Why I Built Eta](docs/WHY_ETA_EN.md): Project motivation, mobile AI ecosystem boundaries, and the Agentic OS vision *(English)*
- [Native Terminal Components](docs/TERMINAL_NATIVE.md): Building bundled libghostty-vt, PTY, and PRoot native binaries
- [Third-Party Notices](docs/THIRD_PARTY_NOTICES.md): Third-party libraries, fonts, icons, and open-source licenses

## Sponsor

Ongoing development and maintenance carry high token costs. If you find Eta useful, feel free to leave a tip.

<img src="docs/Screenshots/donate_wechat.png" alt="WeChat Reward QR Code" width="240">

- Describe the purpose, affected modules, and your test results.
- Never include API keys, access tokens, private keys, personal information, or private local paths.
- Preserve original licenses and attribution for any third-party code or assets.

The PR policy of upstream [Mangi-11/Eta](https://github.com/Mangi-11/Eta) applies to the original repository, not this fork. Please report bugs and suggest features via [Issues](https://github.com/xiangyang122485/ETA-AI/issues) in this repository.

## Credits & Acknowledgements

- [Pi Coding Agent](https://github.com/earendil-works/pi): primary reference for Eta's Agent Runtime, including the agent loop, tool calling, steering, and transcript state management.
- [OmniBot](https://github.com/omnimind-ai/OmniBot): early reference for the GUI Agent.
- [Ghostty (libghostty-vt)](https://github.com/ghostty-org/ghostty): native VT parsing and terminal emulation engine powering the built-in terminal.
- [libxposed API](https://github.com/libxposed/api): modern Xposed hooking API.
- [Miuix](https://github.com/compose-miuix-ui/miuix): Compose UI component library.

## License

Copyright © 2026 [蛮吉 (Mangi-11)](https://github.com/Mangi-11)

This project is open source under the GPL-3.0 license. See [LICENSE](LICENSE) for details.

<sub>Community: <a href="https://linux.do">LINUX DO</a></sub>
