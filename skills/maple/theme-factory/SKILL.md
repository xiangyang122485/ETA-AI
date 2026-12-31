---
name: theme-factory
description: 为文档、幻灯片和网页选择成套颜色与字体；读取随包主题样例并将设计令牌应用到现有内容。
license: Apache-2.0
compatibility: 文件工具；具体输出格式对应的编辑工具
metadata:
  title: 文档与网页主题配色
  scenario: other
  tags: 配色, 排版, 主题
  language: zh-CN
  upstream: anthropics/skills
---

<!-- Adapted by Maple Code maintainers, 2026-12-15: localized discovery metadata and installed-resource paths. -->

## Maple Code 运行方式

- 所需环境：文件工具；具体输出格式对应的编辑工具。先检查任务实际需要的依赖，不把安装 Skill 当作已配置外部服务。
- 通过 `skills_read` 返回的资源目录确定本 Skill 的安装位置；下文 `$SKILL_DIR` 指该目录。用 `skills_read_resource` 按需读取随包资料，通过现有终端或已启用的 MCP 执行命令。
- 使用本轮真实可用的工具，不照搬桌面客户端的工具名或固定目录。输出写入用户指定位置；涉及外部发布或写入时沿用用户指定的范围与确认。

# Theme Factory Skill

This skill provides a curated collection of professional font and color themes themes, each with carefully selected color palettes and font pairings. Once a theme is chosen, it can be applied to any artifact.

## Purpose

To apply consistent, professional styling to presentation slide decks, use this skill. Each theme includes:
- A cohesive color palette with hex codes
- Complementary font pairings for headers and body text
- A distinct visual identity suitable for different contexts and audiences

## Usage Instructions

To apply styling to a slide deck or other artifact:

1. **Show the theme showcase**: Display the `theme-showcase.pdf` file to allow users to see all available themes visually. Do not make any modifications to it; simply show the file for viewing.
2. **Ask for their choice**: Ask which theme to apply to the deck
3. **Wait for selection**: Get explicit confirmation about the chosen theme
4. **Apply the theme**: Once a theme has been chosen, apply the selected theme's colors and fonts to the deck/artifact

## Themes Available

The following 10 themes are available, each showcased in `theme-showcase.pdf`:

1. **Ocean Depths** - Professional and calming maritime theme
2. **Sunset Boulevard** - Warm and vibrant sunset colors
3. **Forest Canopy** - Natural and grounded earth tones
4. **Modern Minimalist** - Clean and contemporary grayscale
5. **Golden Hour** - Rich and warm autumnal palette
6. **Arctic Frost** - Cool and crisp winter-inspired theme
7. **Desert Rose** - Soft and sophisticated dusty tones
8. **Tech Innovation** - Bold and modern tech aesthetic
9. **Botanical Garden** - Fresh and organic garden colors
10. **Midnight Galaxy** - Dramatic and cosmic deep tones

## Theme Details

Each theme is defined in the `themes/` directory with complete specifications including:
- Cohesive color palette with hex codes
- Complementary font pairings for headers and body text
- Distinct visual identity suitable for different contexts and audiences

## Application Process

After a preferred theme is selected:
1. Read the corresponding theme file from the `themes/` directory
2. Apply the specified colors and fonts consistently throughout the deck
3. Ensure proper contrast and readability
4. Maintain the theme's visual identity across all slides

## Create your Own Theme
To handle cases where none of the existing themes work for an artifact, create a custom theme. Based on provided inputs, generate a new theme similar to the ones above. Give the theme a similar name describing what the font/color combinations represent. Use any basic description provided to choose appropriate colors/fonts. After generating the theme, show it for review and verification. Following that, apply the theme as described above.
