---
name: markdown-to-document
description: 将 Markdown 转成 Word、PDF 或 HTML，处理标题、代码、表格、图片与中文字体，保留可复现的导出参数。
license: CC0-1.0
compatibility: 文件工具；需要导出时检查 Pandoc 及目标格式的渲染依赖
metadata:
  title: Markdown 文档导出
  scenario: productivity
  tags: Markdown, DOCX, PDF
  language: zh-CN
---

# Markdown 文档导出

## 盘点输入和输出

确认源文件编码、工作目录、相对图片、引用文献、数学公式及目标格式。先检查 Pandoc 或项目已有导出工具是否可用，不把浏览器打印、DOCX 和排版引擎生成 PDF 当作完全等价。

优先复用用户模板。示例：`pandoc input.md --resource-path=. --reference-doc=template.docx --output=output.docx`；没有模板时去掉模板参数。`--resource-path` 使用源文件关联资源的实际目录。导出 PDF 前确认选用的引擎与中文字体，记录它们的真实名称。

代码块保留语言和缩进，长代码做折行或独立附录；表格跨页、脚注、链接锚点与数学公式分别抽查。图片使用合理分辨率及替代文字，资源缺失时列出文件路径而不是交付空白占位。

## 验收

检查转换命令返回值和警告，重新打开目标文件核对标题层级、内容总量、图表与引用。若能渲染，至少覆盖首页、密集表格、代码和末页。交付源文件、输出文件与可重复运行的命令，注明仍存在的格式差异。
