---
name: reverse-engineer-anything
description: Android APK 与原生工件的静态逆向分析。用户要求理解某个 APK 的功能、反编译 Java 代码、查看清单与组件、定位登录/签名/加密逻辑、比对版本或导出 smali 时使用。依赖本机 Linux 环境已装的 jadx、apktool、aapt2、smali。仅覆盖 Android 静态分析；桌面反汇编器（Ghidra/IDA）、JavaScript/Electron 反混淆、固件提取、PE/.NET 与浏览器运行时不在本环境，遇到时说明缺口。
---

# Android 逆向分析

用于结论依赖已发布 APK 或原生工件的场景：反编译代码、查看清单声明、定位关键逻辑、比对版本。
对完整源码仓库的常规架构分析使用普通仓库工具，不触发本技能。

## 环境前提

本技能依赖「APK 分析」工具档。先确认就绪标记与命令存在：

```sh
cat /.eta-apk-analysis-ready 2>/dev/null || echo NO_APK_ANALYSIS
for c in java jadx apktool aapt2 smali baksmali; do command -v "$c" >/dev/null 2>&1 && echo "OK $c" || echo "MISSING $c"; done
```

标记缺失或命令缺失时，先经 terminal 安装工具档（Alpine 用 `/usr/local/bin/eta-apk install`，Debian 用 `/usr/local/bin/eta-apt install`），或引导用户到「设置 → Linux 工具环境」安装 APK 分析档。发行版包名以环境说明为准。工具缺失时不得伪造反编译结果。

## 反编译 MCP 服务

APK 分析档就绪后，Eta 会自动启用内置的「JADX 反编译」MCP 服务器（stdio 传输，Linux 宿主），无需手动添加。它以 `mcp_` 前缀提供一组结构化工具：

- 会话：加载 APK（load_apk）、卸载（unload_apk）、查询状态（status）。
- 清单：应用信息、AndroidManifest 分段（权限与组件）、主 Activity。
- 类与方法：列类、取类源码或摘要、取方法体、取 smali、按名查方法。
- 搜索与引用：按关键字搜索类、方法、字段、代码，查类、方法、字段的交叉引用。
- 资源：字符串表、资源文件列表与内容。

同一轮分析内，加载一次 APK 后反编译缓存会被复用；对同一 APK 的重复查询应使用这些工具，而不是反复用 jadx 导出整包。服务器未启用时，回退到下面的 jadx / apktool 命令行流程。

## 可用与不可用

可用（静态）：
- jadx：Java 反编译、类与方法搜索。
- apktool：解包资源与 smali、重建。
- aapt2：包名、权限、组件清单（dump badging）。
- smali / baksmali：smali 汇编与反汇编。
- 原生 .so triage：导出符号与字符串（用环境已有的 readelf、strings 等；命令缺失时说明）。

不可用（本环境无对应引擎，遇到时明确说明缺口，不降级伪造）：
- 桌面反汇编器 Ghidra / IDA / Hopper。
- JavaScript / Electron 反混淆与运行时探针。
- 固件提取、PE/.NET 托管程序集分析。
- 动态插桩（Frida 等）：本环境未部署设备侧服务，静态分析不足时说明该限制。

## 工作流

详见 [Android 作业流程](references/android-workflow.md)。基本顺序：

1. Triage：先用 aapt2 dump badging 取包名、权限、主入口，apktool d 取清单与资源，jadx -d 导出 Java。先看 AndroidManifest.xml、主 package、application/activity/service/receiver、lib/ 下是否有 .so。
2. Java 逻辑观察：从 jadx 输出读 MainActivity、Application、登录/网络/加密/风控相关类与第三方 SDK 初始化类。
3. smali 确认：jadx 结果不完整或混淆重时，切到 apktool 输出的 smali 目录与 res/values/strings.xml 核对。
4. 原生分流：关键逻辑在 .so 时（Java 层只是 JNI 包装、System.loadLibrary 后逻辑消失），转向原生工件分析；本环境只做符号与字符串级 triage，深入反编译需说明工具缺口。

## 证据纪律

每条结论区分三类：观察（反编译文本、清单声明、符号表）、推断（由静态关系推测的行为）、未知（反射、动态加载、未解析调用）。
静态反编译不等于运行时执行；不得把静态观察表述为已验证的运行行为。保留工件路径、摘要与覆盖范围；搜索无结果时说明搜索边界，不表述为「不存在」。

## 输出要求

最终至少说明：入口组件与关键类；关键逻辑位于 Java、smali 还是 .so；已定位的敏感点（登录、签名、加密、证书、WebView、JNI）；证据来源与覆盖限制。