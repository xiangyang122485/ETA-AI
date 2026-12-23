---
name: device-privilege-playbook
description: 设备特权与执行身份的决策手册。用户要求执行系统级命令、修改系统设置、读取日志或系统记录、访问 /data/local/tmp、安装或启动应用，或某个工具返回权限、身份相关错误码时使用。说明 root、adb、user 三种身份的适用边界、一次性命令与持久会话的区别，以及各类失败码对应的下一步动作。
---

# 设备特权与执行身份

用于回答“这一步该用哪种身份”“为什么权限不够”“失败后是否该重试”。先读状态，再执行命令，不做探测式试探。

## 先读状态

调用 capability_status，读取以下字段：

- privileged_channel：当前最高可用身份，取值为 root、adb 或 none。
- root.granted：本机是否已有 root 授权；该字段不存在表示本机没有可用的 su。
- adb.enabled、adb.connected：无线调试执行通道是否开启并已连接。
- unavailable_tools 与 unavailable_tool_hints：目录中缺席的工具及原因码。

不要用 terminal 执行 id、whoami、su -c id 之类的命令来判断身份。状态已经在 capability_status 中，重复试探只会多花一轮。

## 身份选择

默认身份跟随设备最高可用通道，顺序为 root、adb、user。省略 identity 参数即为默认身份，绝大多数场景应当省略。

- root：仅在 su 已授权时出现。可读写系统设置、日志、系统记录、/data/local/tmp 与其他应用私有目录。
- adb：需要无线调试开启并完成连接。可写系统设置、读日志与系统记录、访问 /data/local/tmp；不能读其他应用私有目录。
- user：Eta 自身的应用身份，受系统权限约束。应用权限范围内的文件与数据操作直接使用该身份，成本最低。

一次性命令支持 root 与 adb；terminal 的 open 会话和 terminal_daemon 后台任务由本地进程承载，只支持 user。需要特权且执行时间较长的任务，优先拆成一次性命令，不要放进持久会话。

## 通常需要特权的操作

- 写入 secure、global、system 名称空间下的设置。
- 读取 logcat、dumpsys 输出、/proc 与系统数据库。
- 读写 /data/local/tmp 下的文件。
- 跨显示移动任务栈、在指定显示上启动应用。
- 后台读取剪贴板、发送 PASTE 按键。
- 通过 pm、am、cmd 安装或启动应用、修改应用状态。

## 失败码与下一步

- ROOT_REQUIRED、ROOT_UNAVAILABLE：su 未授权或不存在。不要循环重试；有 adb 时改用 adb，没有时提示用户在系统增强页授予 root 或开启无线调试。
- ROOT_IDENTITY_CLOSED：本机没有 root 授权却指定了 identity=root。改用 identity=adb，或省略身份。
- ADB_REQUIRED：无线调试执行通道未开启。提示用户开启并完成配对。
- ADB_UNREACHABLE：通道已开启但连不上。提示用户确认无线调试与局域网访问状态。
- ADB_KEY_NOT_PAIRED、ADB_KEY_NOT_AUTHORIZED、ADB_AUTH_DENIED：密钥配对或授权失效。提示用户在系统增强页重新配对或确认授权。
- SHELL_IDENTITY_REQUIRED：root 与 adb 都不可用。只能用 user 身份能完成的部分，并如实说明边界。

原样重复调用不会改变以上任一结果。

## 纪律

不要把命令失败归因为设备不支持；不要用 user 身份执行需要特权的命令后报告功能缺失；不要为绕过失败去修改系统分区、关闭 SELinux 或改动系统完整性设置。需要用户操作时，说明具体入口与动作，不要要求用户提供账号凭据。

## 输出

结论中说明实际使用的身份、命令是否发出、失败发生在哪一层。区分“通道没通”和“命令执行失败”，两者对应的下一步不同。
