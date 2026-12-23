---
name: frida-dynamic-analysis
description: Frida 动态插桩的作业手册。用户要求动态观察应用运行时行为、读取或修改静态字段、调用方法、统计方法调用次数、执行 JavaScript 脚本，或需要验证静态分析的结论时使用。说明 prepare、start、call、stop 的完整流程、只读工具与可变更工具的分工、克隆包机制、环境前提与常见错误码。静态分析另用 reverse-engineer-anything。
---

# Frida 动态分析

本技能覆盖 Eta 内置的 gadget 注入方案：把目标 APK 重打包成带注入资产的同名克隆，安装并启动后通过回环控制通道执行脚本。原应用不被修改。

## 前置检查

1. 调用 frida，action=status，确认 ready=true。blocking 字段会列出缺失项，常见为 linux、apk_analysis、jdk、abi 以及特权通道。
2. Linux 环境需要 apk_analysis 工具档与 JDK；设备需为 arm64。
3. 需要 root 或 adb 特权通道完成取源包、安装与启动；身份选择见 device-privilege-playbook。

环境缺失时先补环境，不要直接进入 prepare。prepare 耗时较长，缺项会在中途失败并清理会话。

## 工具分工

- frida：只读。action=status 查看就绪状态、方法与已有会话；action=list 列出会话；action=call 仅允许 info、listClasses、listMembers、readStatic、hookCounts。
- frida_instrument：会重打包、安装并启动克隆，允许 writeStatic、callStatic、hook、unhookAll、eval。

只读观察优先使用 frida。需要写字段、调用方法或执行脚本时才使用 frida_instrument。

## 流程

1. prepare：提供 package 或 apk_path，二者同时提供时会被校验是否一致；suffix 仅允许字母与数字，默认 default。产物为克隆包名 <原包名>.eta.frida.<suffix>，与原包并存。
2. start：传入会话 id，可选 display_id 指定在虚拟屏上启动；省略或 0 表示主屏。启动会先停止旧进程，等待脚本连接控制通道后返回进程信息。
3. call：按需发送方法。listClasses 支持 filter、limit、offset 分页；readStatic 需要 class 与 field；callStatic 需要 class、method、argTypes 与 args；eval 的 source 为 JavaScript 文本。
4. stop：停止克隆进程并清理设备临时包，keep_installed=true 可保留安装以便下次启动；delete：停止并删除会话记录。

同一会话在存活期间复用控制通道，不要重复 prepare 同一目标。

## 限制

- 纯 32 位应用不支持：注入资产只有 arm64 一份。
- 声明 sharedUserId 或 hasCode=false 的应用会被拒绝。
- 重打包会展开相对组件名，替换沿用旧包名前缀的 authorities 与自定义权限，强制 extractNativeLibs=false，并加入引导 Provider。
- prepare 会占用 Linux 环境，期间避免同时运行其他重负载任务。
- 克隆与原包数据不共享；登录态与本地数据需要重新建立。

## 常见错误码

- ADB_REQUIRED：没有 root 或 adb 特权通道。
- LINUX_ENVIRONMENT_NOT_READY：Linux 工具环境未就绪。
- FRIDA_ASSET_MISSING、FRIDA_ASSET_CORRUPT：注入资产缺失或校验失败，需要重装完整应用。
- INCOMPATIBLE_ABI：源包没有 arm64 本地库。
- PACKAGE_MISMATCH：参数中的包名与 APK 实际包名不一致。
- INSTALL_FAILED：克隆安装失败，检查存储空间与包名冲突。
- CHANNEL_TIMEOUT：克隆启动后没有连上控制通道。应用可能启动即退出，或脚本未加载；查看返回中的最近日志，先确认目标应用是否需要登录或特定入口。
- SESSION_NOT_RUNNING：会话尚未 start，或进程已被停止。

## 纪律

仅对用户自己的应用或已获授权的目标做动态分析。hook 与字段读取的结果属于运行时观察，涉及界面文案、网络字段与风控判断时，不要表述为已验证的业务事实。需要修改目标进程状态、绕过校验或处理账号与支付流程时，先取得用户明确同意。

## 与静态分析配合

先用 reverse-engineer-anything 定位关键类、方法与字段，再用本技能做运行时验证；不要用动态手段替代静态阅读来推测代码结构。
