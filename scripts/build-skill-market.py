import json, hashlib, shutil, subprocess, datetime
from pathlib import Path

SRC = Path('/tmp/skills-src')
MARKET = Path('/home/user/Doubao/chats/10727668331187714/eta-market')
OUT = MARKET / 'skills'
if OUT.exists():
    shutil.rmtree(OUT)
OUT.mkdir(parents=True)

def sha256(p: Path):
    h = hashlib.sha256()
    h.update(p.read_bytes())
    return h.hexdigest()

def copy_skill(src_dir: Path, dst_dir: Path, add_origin: dict | None = None):
    if dst_dir.exists():
        shutil.rmtree(dst_dir)
    shutil.copytree(src_dir, dst_dir, symlinks=False)
    # drop VCS / junk
    for junk in dst_dir.rglob('.DS_Store'):
        junk.unlink(missing_ok=True)
    if add_origin:
        (dst_dir / 'ORIGIN.json').write_text(json.dumps(add_origin, ensure_ascii=False, indent=2) + '\n')

def index_entry(item_id, author, slug, name, scenario, description, tags, language, dst_dir: Path, updated_at: str):
    files = []
    for p in sorted(dst_dir.rglob('*')):
        if not p.is_file(): continue
        rel = p.relative_to(dst_dir).as_posix()
        files.append({'path': rel, 'size': p.stat().st_size, 'sha256': sha256(p)})
    assert any(f['path'] == 'SKILL.md' for f in files), f'missing SKILL.md: {dst_dir}'
    return {
        'id': item_id,
        'author': author,
        'slug': slug,
        'name': name,
        'skill': slug,
        'scenario': scenario,
        'description': description,
        'tags': tags,
        'language': language,
        'path': f'skills/{dst_dir.relative_to(OUT).as_posix()}',
        'size': sum(f['size'] for f in files),
        'files': files,
        'updated_at': updated_at,
    }

items = []
now = '2027-01-01T00:00:00Z'

# ---------- 1. Maple Skills (already curated, bilingual provenance kept) ----------
maple = json.loads((SRC / 'Maple_Skills/index.json').read_text())
maple_commit = subprocess.check_output(['git','-C',str(SRC/'Maple_Skills'),'rev-parse','HEAD'], text=True).strip()
maple_slugs = set()
for it in maple['items']:
    slug = it['slug'].lower()
    if slug in maple_slugs: continue
    maple_slugs.add(slug)
    src_dir = SRC / 'Maple_Skills' / it['path']
    dst_dir = OUT / 'maple' / it['slug']
    copy_skill(src_dir, dst_dir)
    items.append(index_entry(
        f"maple/{slug}", it.get('author') or 'maple', it['slug'], it['name'], it.get('scenario') or 'other',
        it.get('description',''), it.get('tags') or [], it.get('language') or 'zh-CN', dst_dir,
        it.get('updated_at') or now,
    ))

# ---------- 2. Anthropic official skills (Apache-2.0, skip duplicates & missing LICENSE) ----------
anth = SRC / 'anthropic-skills/skills'
anth_commit = subprocess.check_output(['git','-C',str(SRC/'anthropic-skills'),'rev-parse','HEAD'], text=True).strip()
anth_meta = {
    'academy-guide': ('Claude Academy 学习向导', 'study', ['Claude','官方','学习'], '遇到 Claude 产品用法、入门或培训问题时，匹配 Claude Academy 的课程、教程与案例并给出学习路径。'),
    'brand-guidelines': ('Anthropic 品牌视觉规范', 'design', ['品牌','视觉','官方'], '将 Anthropic 官方品牌色、字体与版式规范应用到文档、海报和界面等视觉物料中。'),
    'canvas-design': ('Canvas 视觉设计', 'design', ['海报','插画','排版'], '用设计原则创作 PNG/PDF 视觉作品，适合海报、封面、艺术图与品牌物料。'),
    'claude-api': ('Claude API 开发参考', 'coding', ['Claude','API','MCP'], '覆盖 Claude 模型、价格、流式、工具调用、MCP、Agent、缓存与迁移的官方开发参考。'),
    'discernment-nudge': ('关键结论审慎检查', 'general', ['事实核查','推理','反思'], '在给出重要建议、数据或结论后，用简短追问提醒用户核对事实、推理假设与缺失上下文。'),
    'docx': ('Word 文档处理', 'office', ['Word','DOCX','办公'], '创建、读取、编辑和修订 Word 文档与原稿模板，保留样式与版式。'),
    'pdf': ('PDF 文档处理', 'office', ['PDF','提取','表单'], '读取与提取 PDF 文字表格、合并拆分、处理表单、填写与生成专业 PDF。'),
    'pptx': ('PowerPoint 演示文稿', 'office', ['PPT','演示','办公'], '创建、解析和编辑 PowerPoint 演示文稿，覆盖幻灯片版式、图表与讲稿。'),
    'skill-creator': ('Skill 创作与优化', 'coding', ['Skill','创作','评测'], '从零创建 Skill、优化已有 Skill，并建立评测来验证触发与执行效果。'),
    'web-artifacts-builder': ('Web 交互作品构建', 'coding', ['React','Tailwind','前端'], '用 React、Tailwind 与 shadcn/ui 构建多组件、可交互的 HTML 应用与作品。'),
    'xlsx': ('Excel 表格处理', 'data', ['Excel','XLSX','表格'], '打开、分析、编辑和生成 Excel 工作簿，处理公式、图表、数据清洗与格式。'),
}
for d in sorted(anth.iterdir()):
    if not d.is_dir() or not (d / 'SKILL.md').is_file(): continue
    slug = d.name.lower()
    if slug in maple_slugs or slug in ('doc-coauthoring',): continue
    if not any('license' in f.name.lower() for f in d.iterdir()): continue
    if slug not in anth_meta: continue
    name, scenario, tags, desc = anth_meta[slug]
    dst = OUT / 'anthropic' / d.name
    copy_skill(d, dst, {
        'repository': 'https://github.com/anthropics/skills',
        'commit': anth_commit,
        'path': f'skills/{d.name}',
        'license': 'Apache-2.0 (see LICENSE.txt in package)',
        'imported_by': 'ETA-AI official skill market',
    })
    items.append(index_entry(
        f'anthropic/{slug}', 'Anthropic', d.name, name, scenario, desc, tags, 'en', dst, now,
    ))

# ---------- 3. OpenAI official skills (per-skill license kept, skip duplicates) ----------
oai = SRC / 'openai-skills/skills'
oai_commit = subprocess.check_output(['git','-C',str(SRC/'openai-skills'),'rev-parse','HEAD'], text=True).strip()
oai_meta = {
    'chatgpt-apps': ('ChatGPT Apps 应用开发', 'coding', ['MCP','Widget','SDK'], '构建与调试 ChatGPT Apps SDK 应用，组合 MCP 服务器、工具与 Widget UI。'),
    'cloudflare-deploy': ('Cloudflare 部署', 'coding', ['Cloudflare','Workers','部署'], '使用 Workers、Pages 等 Cloudflare 平台部署站点、应用与基础设施。'),
    'define-goal': ('目标定义与拆解', 'productivity', ['目标','计划','复盘'], '在开始工作前明确可衡量的目标、成功标准与约束，避免方向跑偏。'),
    'figma': ('Figma 设计上下文', 'design', ['Figma','设计','MCP'], '从 Figma MCP 获取设计上下文、截图、变量和资源，并把设计节点转换为生产代码。'),
    'figma-code-connect-components': ('Figma 组件代码映射', 'design', ['Figma','Code Connect','组件'], '用 Code Connect 把 Figma 设计组件映射到代码组件，保持设计与实现同步。'),
    'figma-create-design-system-rules': ('Figma 设计系统规则', 'design', ['Figma','设计系统','规范'], '为代码库生成专用的设计系统规则与约束，统一设计和实现语言。'),
    'figma-create-new-file': ('新建 Figma 文件', 'design', ['Figma','设计文件'], '在 Figma 中创建空白设计或 FigJam 文件，为后续设计流程准备画布。'),
    'figma-generate-design': ('从页面生成 Figma 设计', 'design', ['Figma','页面','设计'], '把应用页面、视图或多区块布局转换并写入 Figma，生成可编辑设计稿。'),
    'figma-generate-library': ('Figma 组件库生成', 'design', ['Figma','组件库','Design Tokens'], '从代码库构建或更新专业级 Figma 设计系统，包含变量、Token、主题与组件库。'),
    'figma-implement-design': ('Figma 设计还原为代码', 'coding', ['Figma','前端','还原'], '把 Figma 设计高保真还原为生产级应用代码，关注布局、视觉与交互细节。'),
    'figma-use': ('Figma 工具调用规范', 'design', ['Figma','use_figma','规范'], '调用 Figma use_figma 工具前的必读规范，确保文件、权限与操作流程正确。'),
    'hatch-pet': ('动画宠物与精灵图制作', 'design', ['精灵图','动画','角色'], '创建、修复、验证并打包兼容 Codex 的动画宠物与精灵图素材。'),
    'linear': ('Linear 项目管理', 'productivity', ['Linear','Issue','项目管理'], '在 Linear 中查询、创建和更新 Issue、项目与团队工作流。'),
    'migrate-to-codex': ('迁移到 Codex 配置', 'coding', ['Codex','迁移','配置'], '把项目与全局的指令文件、Skill、Agent 和 MCP 配置迁移为 Codex 结构。'),
    'notion-knowledge-capture': ('Notion 知识沉淀', 'office', ['Notion','知识库','文档'], '把对话和决策整理成结构化的 Notion 页面，生成词条、指南、FAQ 并正确链接。'),
    'notion-meeting-intelligence': ('Notion 会议情报', 'office', ['Notion','会议','议程'], '结合 Notion 上下文准备会议材料、议程、预读内容和参会人定制资料。'),
    'notion-research-documentation': ('Notion 研究文档', 'research', ['Notion','调研','报告'], '跨 Notion 多来源检索信息，综合输出带引用的简报、对比和报告。'),
    'notion-spec-to-implementation': ('Notion 规格落地', 'productivity', ['Notion','PRD','任务拆解'], '把 Notion 中的产品规格转化为实施计划、任务与进度跟踪页面。'),
    'playwright-interactive': ('Playwright 交互调试', 'coding', ['Playwright','浏览器','调试'], '通过持久浏览器与 Electron 交互进行快速迭代式 UI 调试与验证。'),
    'screenshot': ('桌面与窗口截图', 'productivity', ['截图','桌面','排查'], '按需截取桌面、指定应用窗口或像素区域，辅助排查界面与文档记录。'),
    'winui-app': ('WinUI 3 桌面应用', 'coding', ['WinUI','C#','Windows'], '使用 C# 与 Windows App SDK 创建、开发和设计现代 WinUI 3 桌面应用。'),
    'yeet': ('一键提交并开 PR', 'coding', ['Git','PR','自动化'], '使用 GitHub CLI 一次性完成暂存、提交、推送并创建 Pull Request。'),
    'imagegen': ('AI 图像生成与编辑', 'design', ['生图','修图','视觉'], '在任务需要 AI 位图素材时生成或编辑照片、插画、纹理、精灵图和透明底图片。'),
    'plugin-creator': ('Codex 插件脚手架', 'coding', ['插件','脚手架','Codex'], '创建 Codex 插件目录结构、plugin.json 与占位文件，便于继续发布和维护。'),
    'skill-installer': ('Codex Skill 安装器', 'coding', ['Skill','安装','Codex'], '从精选列表或 GitHub 仓库路径把 Skill 安装到 Codex 的 skills 目录。'),
}
oai_slugs = set()
for p in sorted(oai.rglob('SKILL.md')):
    rel = p.parent.relative_to(oai).parts
    if len(rel) not in (1, 2): continue
    d = p.parent
    slug = d.name.lower()
    if slug in maple_slugs or slug in ('pdf','skill-creator') or slug in oai_slugs: continue
    if slug not in oai_meta: continue
    lics = [f for f in d.iterdir() if 'license' in f.name.lower()]
    if not lics: continue
    oai_slugs.add(slug)
    name, scenario, tags, desc = oai_meta[slug]
    dst = OUT / 'openai' / d.name
    copy_skill(d, dst, {
        'repository': 'https://github.com/openai/skills',
        'commit': oai_commit,
        'path': f'skills/{d.relative_to(oai).as_posix()}',
        'license': 'See LICENSE file inside package',
        'imported_by': 'ETA-AI official skill market',
    })
    items.append(index_entry(
        f'openai/{slug}', 'OpenAI', d.name, name, scenario, desc, tags, 'en', dst, now,
    ))

# notices
(MARKET / 'skills' / 'THIRD_PARTY_NOTICES-anthropic.md').write_text(
    (SRC / 'anthropic-skills/THIRD_PARTY_NOTICES.md').read_text(), encoding='utf-8')
(MARKET / 'skills' / 'THIRD_PARTY_NOTICES-openai.md').write_text(
    'OpenAI skills are redistributed from https://github.com/openai/skills at commit ' + oai_commit + '.\n'
    'Each skill package keeps its own LICENSE file; see README.md in the upstream repository.\n', encoding='utf-8')

items.sort(key=lambda x: (x['scenario'], x['name']))
scenarios = ['general','coding','writing','translation','study','phone','productivity','roleplay','design','office','data','research','other']
doc = {
    'schema': 1,
    'kind': 'skills',
    'generated_at': now,
    'repository': 'xiangyang122485/ETA-AI',
    'branch': 'market',
    'source': 'Eta 官方 Skill 市场',
    'count': len(items),
    'scenarios': scenarios,
    'sources': [
        {
            'id': 'maple',
            'repository': 'FengQiuFQ/Maple_Skills',
            'commit': maple_commit,
            'license': 'CC0-1.0（原创）；导入包保留各自 MIT/Apache-2.0 许可证与 NOTICE/ORIGIN',
            'count': len(maple['items']),
        },
        {
            'id': 'anthropic',
            'repository': 'anthropics/skills',
            'commit': anth_commit,
            'license': 'Apache-2.0（各包内 LICENSE.txt）',
            'count': sum(1 for x in items if x['id'].startswith('anthropic/')),
        },
        {
            'id': 'openai',
            'repository': 'openai/skills',
            'commit': oai_commit,
            'license': '各包内 LICENSE 文件',
            'count': sum(1 for x in items if x['id'].startswith('openai/')),
        },
    ],
    'items': items,
}
(OUT / 'index.json').write_text(json.dumps(doc, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
# README for provenance
lines = [
    '# Eta 官方 Skill 市场',
    '',
    f'索引文件：`skills/index.json`，当前收录 **{len(items)}** 个 Skill，覆盖 {len(scenarios)-1} 个分类。',
    '',
    '## 来源与许可',
    '',
    f'- **Maple Skills**（`FengQiuFQ/Maple_Skills` @ `{maple_commit[:10]}`）：{len(maple["items"])} 个中文/双语文 Skill；原创内容 CC0-1.0，导入内容保留原许可证与 `NOTICE.md` / `ORIGIN.json`。',
    f'- **Anthropic 官方 skills**（`anthropics/skills` @ `{anth_commit[:10]}`）：Apache-2.0，每个包内保留 `LICENSE.txt`；另附 `THIRD_PARTY_NOTICES-anthropic.md`。',
    f'- **OpenAI 官方 skills**（`openai/skills` @ `{oai_commit[:10]}`）：每个包内保留各自 `LICENSE` 文件。',
    '',
    '与上游同名的 Skill 只保留一份（优先保留中文版或 Anthropic 官方版本），避免市场里出现重复条目。',
    '所有文件按 `sha256` 写入索引，Eta 客户端下载时会逐文件校验后交给本地 Skill 安装器，不在下载阶段执行任何脚本。',
    '',
    '## 重新生成',
    '',
    '由 Eta 仓库的维护脚本 `scripts/build-skill-market.py` 从上述三个上游仓库重新抓取、去重、校验并生成索引。',
    '',
]
(OUT / 'README.md').write_text('\n'.join(lines), encoding='utf-8')
print('items', len(items))
from collections import Counter
print(Counter(x['scenario'] for x in items))
print(Counter(x['id'].split('/')[0] for x in items))
print('total bytes', sum(x['size'] for x in items))
