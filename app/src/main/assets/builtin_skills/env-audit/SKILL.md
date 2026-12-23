---
name: env-audit
description: 本机 Linux 工具环境的查缺与链路体检。用户要求环境查缺、查漏补缺、环境体检、环境自检、链路检查，或反馈某个工具/技能不可用、命令找不到、反编译或编译失败时使用。逐项核对就绪标记、命令存在性与实际执行结果，区分未安装、链路断开与假就绪三类问题，并给出修复顺序。仅审计本环境已部署的工具档，不引入外部引擎。
---

# 环境体检

用于回答「环境里缺什么、哪条链路断了、哪些就绪是假的」。结论必须来自真实命令输出，不能凭标记存在就判就绪。

## 三类结论

- A 未补全：就绪标记缺失，或工具从未安装。给出安装顺序。
- B 链路断开：标记存在但命令缺失，或命令因依赖缺失而执行失败（典型：java 缺失导致 jadx/apktool 不可用）。给出断点与修复命令。
- C 假就绪：`command -v` 找得到，但实际执行报错、产物架构不符或网络不通。给出探针证据，不表述为可用。

## 硬性规则

1. 每条结论附支撑命令与关键输出，禁止只凭标记或 `command -v` 判就绪。
2. 两级验证：先 `command -v` 确认存在，再实际执行确认退出码为 0。
3. 版本类输出取首行（`head -1`），保持精简。
4. 按依赖顺序给修复建议，先补底层（java、基础工具）再补上层（jadx、工具链）。
5. 本环境没有的引擎（桌面反汇编器、动态插桩服务、外部扫描器）不在审计范围，遇到相关需求说明缺口，不伪造其存在。

## 步骤 0：确定范围

先明确本次审计涉及哪些工具档。已安装技能与其依赖对应：reverse-engineer-anything 依赖「APK 分析」档（java、jadx、apktool、aapt2、smali）。据用户反馈选定要体检的链路，无需每次全量扫描。

## 步骤 1：就绪标记

标记位于 rootfs 根目录。逐个读取，缺失记为 A 类候选：

```sh
for m in environment-ready common-tools-ready apk-analysis-ready python-tools-ready node-tools-ready toolchain-ready; do
  f="/.eta-$m"
  if [ -f "$f" ]; then echo "MARK $m: $(head -1 "$f")"; else echo "MARK $m: MISSING"; fi
done
```

标记含义：environment-ready 是 Linux 环境本体；common-tools-ready 是基础工具集；apk-analysis-ready 是 APK 分析档；其余对应 Python、Node、编译工具链档。标记存在只说明安装流程曾完成，仍须用后续步骤验证命令真能执行。

## 步骤 2：基础工具

```sh
for c in curl jq git file unzip xz python3 node npm; do
  if command -v "$c" >/dev/null 2>&1; then echo "OK $c"; else echo "MISSING $c"; fi
done
```

缺失的基础工具经发行版安装器补：Alpine 用 `/usr/local/bin/eta-apk install <包名>`，Debian 用 `/usr/local/bin/eta-apt install <包名>`。包名以环境说明为准。

## 步骤 3：APK 分析链路

java 是这条链路的常见断点：jadx、apktool、smali 都依赖 java，java 缺失会让整条链路同时失效。先验 java，再验上层：

```sh
command -v java >/dev/null 2>&1 && java -version 2>&1 | head -1 || echo "MISSING java"
for c in jadx apktool aapt2 smali baksmali; do
  if command -v "$c" >/dev/null 2>&1; then echo "OK $c"; else echo "MISSING $c"; fi
done
```

java 缺失时，整档经「设置 → Linux 工具环境」重新安装 APK 分析档，或经 terminal 触发安装器；不要单独补 java 而跳过标记校验。上层命令缺失但 java 正常时，同样重新安装该档以恢复 symlink 与标记。

## 步骤 4：编译工具链

```sh
for c in gcc g++ cmake make pkg-config; do
  if command -v "$c" >/dev/null 2>&1; then echo "OK $c"; else echo "MISSING $c"; fi
done
```

缺失时确认 `.eta-toolchain-ready` 标记，再经工具链档安装器补齐。

## 步骤 5：假就绪探针

对「找得到但可能不可用」的命令做实际执行验证：

```sh
file "$(command -v jadx 2>/dev/null)" 2>/dev/null | head -1   # 确认产物类型与架构
curl -sS -m 8 -o /dev/null -w "%{http_code}\n" https://example.com 2>&1 | head -1   # 网络连通性
```

命令存在但执行报错、架构与本机不符、或网络探针无响应时，记为 C 类，附原始输出。退出码非 0 即判不可用，不因 `command -v` 成功而圆回。

## 步骤 6：输出

按三类归并，每条给：结论类别、支撑命令与关键输出、修复命令或安装入口、依赖顺序。先列阻断上层功能的底层断点（如 java），再列其余。无问题的链路一句带过，不堆砌正常项。审计只读环境状态，不在体检过程中擅自安装或改动；修复动作经用户确认或按既定安装流程执行。