---
name: mcp-connection-diagnostics
description: 按初始化、工具发现和单次调用链路诊断 MCP stdio、Streamable HTTP 与旧 SSE 的连接及显示问题。
license: CC0-1.0
compatibility: MCP 配置与日志；用户指定的服务器；必要的访问令牌
metadata:
  title: MCP 连接与工具调用诊断
  scenario: coding
  tags: MCP, stdio, HTTP
  language: zh-CN
---

# MCP 连接与工具调用诊断

## 先确认当前传输

读取实际服务器配置、启动命令、工作目录、环境变量和失败日志，区分 stdio、Streamable HTTP 与旧 SSE。协议版本以协商结果和服务端实现为准，不凭 URL 后缀猜传输。检查本地 stdio 的依赖是否已安装、命令是否真实启动，标准输出只放协议消息，日志走标准错误。

## 贯穿一次调用

按 `initialize`、初始化完成通知、`tools/list`、单个 `tools/call` 追踪。工具过多时检查分页游标；参数按真实 schema 构造，不将显示名称当作工具 ID。HTTP 场景检查状态码、内容类型、会话标识、访问令牌与协议协商头；旧 SSE 同时核对事件流和消息提交端点。

先用只读、最小参数的已发现工具验证调用。把传输失败、JSON-RPC 错误、工具 `isError` 和客户端渲染失败分开，保留请求 ID 关联。文本、结构化结果和图片等内容分别检查，不因返回 HTTP 成功就断言工具成功。

一次只改变一个配置变量，重连后从最早失败步骤复测。报告服务器、传输、失败阶段、真实原因与已验证修复；日志隐藏令牌，保留协议结构。手机提供本地服务时同时核对服务运行状态、监听地址和电脑实际可达路径。
