# Android 静态逆向作业流程

本文件是命令与步骤参考。所有命令在本机 Linux 环境的 terminal 内执行，工具来自「APK 分析」档（jadx、apktool、aapt2、smali、baksmali）。执行前先确认 `.eta-apk-analysis-ready` 标记与命令存在，缺失时按 SKILL.md 的环境前提处理。

约定：`$APK` 为待分析 APK 的绝对路径，`$OUT` 为本次分析的输出目录（建议每个 APK 单独目录，保留工件与摘要）。

## 命令参考

jadx（Java 反编译，CLI）：

```sh
jadx -d "$OUT/jadx" "$APK"                 # 全量反编译到目录
jadx --no-res -d "$OUT/jadx" "$APK"        # 跳过资源，只出 Java，速度快
jadx --deobf -d "$OUT/jadx" "$APK"         # 对混淆短名做可读化重命名
jadx --single-class com.example.Foo -d "$OUT/one" "$APK"   # 只反编译一个类
```

jadx CLI 没有独立的搜索子命令。类与方法的定位方式是先反编译，再对 `$OUT/jadx` 下的 `.java` 用 grep 检索。

apktool（资源与 smali）：

```sh
apktool d "$APK" -o "$OUT/apktool"         # 解包：清单、资源、smali
apktool d -s "$APK" -o "$OUT/apktool"      # 保留 dex 不转 smali（只看资源时用）
apktool b "$OUT/apktool" -o "$OUT/rebuilt.apk"   # 由解包目录重建 APK
```

aapt2（包身份与清单）：

```sh
aapt2 dump badging "$APK"                  # 包名、版本、权限、可启动 Activity
aapt2 dump xmltree "$APK" --file AndroidManifest.xml   # 清单结构树
```

smali / baksmali（dex 与 smali 互转）：

```sh
baksmali d "$OUT/apktool/classes.dex" -o "$OUT/smali"  # dex 反汇编为 smali
smali a "$OUT/smali" -o "$OUT/classes.dex"             # smali 汇编回 dex
```

原生 .so（符号与字符串级 triage，命令缺失时说明）：

```sh
readelf -sW "$OUT/apktool/lib/arm64-v8a/libfoo.so"    # 符号表
readelf -dW "$OUT/apktool/lib/arm64-v8a/libfoo.so"    # 依赖的其它库（NEEDED）
strings -n 8 "$OUT/apktool/lib/arm64-v8a/libfoo.so"   # 可打印字符串
```

## 步骤 1：Triage

先建立包的整体画像，再决定深入方向：

1. `aapt2 dump badging` 取包名、versionCode/versionName、权限列表、主入口 Activity。
2. `apktool d` 取 AndroidManifest.xml 与资源；读 application、activity、service、receiver、provider 声明，留意 exported、intent-filter、自定义 permission。
3. `jadx -d` 导出 Java；先看主 package 结构与 `lib/` 下是否存在 `.so`。
4. 记录工件路径与包摘要，作为后续结论的证据来源。

## 步骤 2：Java 逻辑观察

从 jadx 输出定位关键类。检索关键词（对 `$OUT/jadx` 递归 grep）：

- 入口与生命周期：`MainActivity`、`Application`、`onCreate`。
- 登录与鉴权：`login`、`auth`、`token`、`password`、`session`。
- 签名与加密：`sign`、`encrypt`、`cipher`、`MessageDigest`、`Mac`、`SecretKey`。
- 证书与网络：`certificate`、`TrustManager`、`okhttp`、`retrofit`、`HostnameVerifier`。
- WebView 与 JS 桥：`WebView`、`addJavascriptInterface`、`loadUrl`。
- 原生入口：`System.loadLibrary`、`native ` 方法声明。
- 第三方 SDK 初始化：风控、统计、推送等 SDK 的 init 调用。

对每个命中点，读上下文方法体，区分它是调用方还是实现方。第三方 SDK 的内部实现通常不在分析范围，记录其存在与调用位置即可。

## 步骤 3：smali 确认

当 jadx 结果不完整、混淆严重或反编译报错时，切到 smali 核对：

1. 在 `$OUT/apktool/smali*` 目录按类路径定位对应 `.smali`。
2. 读方法体的寄存器操作与 invoke 指令，确认实际调用关系。
3. 与 `res/values/strings.xml`、`res/values/public.xml` 核对字符串与资源 ID。

smali 是 dex 的忠实表示，jadx 的可读化可能引入偏差；以 smali 为准校正 Java 层的误读。

## 步骤 4：原生分流

当关键逻辑落在 `.so`（Java 层只是 JNI 包装，`System.loadLibrary` 之后逻辑消失）时：

1. 用 `readelf -sW` 找导出符号，定位 `Java_<包路径>_<方法>` 形式的 JNI 入口。
2. 用 `readelf -dW` 看依赖库，用 `strings` 找可读线索（URL、密钥常量、日志格式）。
3. 本环境只做符号与字符串级 triage。指令级反编译需要 Ghidra/IDA 等桌面反汇编器，本环境未部署，遇到时明确说明该缺口，不伪造反汇编结果。

## 重建说明

`apktool b` 与 `smali a` 用于验证解包结果的完整性，或对自有/已授权工件做合法重构。重建产物默认未签名，不能直接安装；本技能不覆盖签名与安装环节。

## 禁止事项

- 禁止在未读清单与入口的情况下盲改 smali。
- 禁止把反编译不完整表述为「不可分析」；应切 smali 或说明具体缺口。
- 禁止在核心逻辑由 `.so` 承载时只分析 Java 层就下结论。
- 禁止把静态反编译结果表述为已验证的运行行为。
- 禁止在工具缺失时伪造反编译、符号或清单结果。