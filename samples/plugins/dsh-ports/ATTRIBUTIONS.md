# DSH → Eta V8 插件移植说明

以下插件移植自 npm 上的 DeepSeek Harness (DSH) 插件，并重写为 Eta 原生 V8 ETAP 包。上游代码未直接作为 Node 运行时执行；本目录中的插件为功能语义移植与适配，保留上游名称、版本、仓库与许可证信息。

- **DSH 移植 · 计算器** (`dsh.port.calculator`)：移植自 `@qqiqiq/dsh-calculator`@1.2.1，仓库 https://github.com/QqiqiQ/dsh-calculator，许可证 MIT。
- **DSH 移植 · 学术与网页检索** (`dsh.port.fff_search`)：移植自 `@fffangchenghao/dsh-web-search`@0.25.0，仓库 https://github.com/fangchenghao/dsh-web-search，许可证 MIT。
- **DSH 移植 · 插件发现** (`dsh.port.find_plugin`)：移植自 `dsh-find-plugin`@0.4.0，仓库 https://github.com/awesome-dsh-plugin/dsh-find-plugin，许可证 MIT。
- **DSH 移植 · GitHub 趋势** (`dsh.port.github_trending`)：移植自 `@morehao/dsh-github-trending`@0.9.38，仓库 https://github.com/morehao/dsh-github-trending，许可证 MIT。
- **DSH 移植 · 空气质量** (`dsh.port.glass_weather`)：移植自 `dsh-glass-weather`@0.3.0，仓库 https://github.com/w-j-y-wjy/dsh-glass-weather，许可证 MIT。
- **DSH 移植 · HackerTube** (`dsh.port.hackertube`)：移植自 `dsh-hackertube`@0.5.0，仓库 https://github.com/chow651/dsh-hackertube，许可证 MIT。
- **DSH 移植 · 快讯** (`dsh.port.kuaixun`)：移植自 `dsh-rss-news-flash-kuaixun`@0.3.0，仓库 https://github.com/terry2010/dsh-rss-news-flash-kuaixun，许可证 Apache-2.0。
- **DSH 移植 · 实时数据** (`dsh.port.live_data`)：移植自 `dsh-live-data`@0.1.1，仓库 https://github.com/uckkk/dsh-live-data，许可证 MIT。
- **DSH 移植 · 行情** (`dsh.port.market_watching`)：移植自 `dsh-market-watching`@0.2.3，仓库 https://github.com/Leni-More/dsh-market-watching，许可证 MIT。
- **DSH 移植 · 梗百科** (`dsh.port.memewiki`)：移植自 `dsh-memewiki`@0.1.20，仓库 https://github.com/thawline/dsh-memewiki，许可证 MIT。
- **DSH 移植 · 学术检索** (`dsh.port.mimir`)：移植自 `dsh-mimir`@0.24.2，仓库 https://github.com/1692775560/dsh-Mimir-Academic-research，许可证 MIT。
- **DSH 移植 · npm 模块搜索** (`dsh.port.modsearch`)：移植自 `@liustack/modsearch`@5.10.19，仓库 https://github.com/liustack/modsearch，许可证 MIT。
- **DSH 移植 · 网络诊断** (`dsh.port.net_doctor`)：移植自 `dsh-net-doctor`@0.3.4，仓库 https://github.com/Lh1314-China/dsh-net-doctor，许可证 MIT。
- **DSH 移植 · 网络助手** (`dsh.port.netassist`)：移植自 `dsh-netassist`@0.2.1，仓库 https://github.com/Edge-Echo/dsh-netassist，许可证 MIT。
- **DSH 移植 · 论文网页阅读** (`dsh.port.paper_reader`)：移植自 `dsh-paper-reader`@1.5.0，仓库 https://www.npmjs.com/package/dsh-paper-reader，许可证 MIT。
- **DSH 移植 · 程序员速查** (`dsh.port.quickref`)：移植自 `dsh-quickref`@0.1.0，仓库 https://github.com/worksAssistant/dsh-quickref，许可证 MIT。
- **DSH 移植 · 网页读取** (`dsh.port.read_url`)：移植自 `dsh-read-url`@1.9.4，仓库 https://github.com/2672243194/dsh-read-url，许可证 MIT。
- **DSH 移植 · 参考文献核验** (`dsh.port.reference_checker`)：移植自 `dsh-reference-checker`@1.3.1，仓库 https://github.com/Yu-tao-Li/dsh-reference-checker，许可证 MIT。
- **DSH 移植 · 正则解释** (`dsh.port.regex_explain`)：移植自 `dsh-regex-explain`@0.1.1，仓库 https://github.com/liuhange789/dsh-regex-explain，许可证 MIT。
- **DSH 移植 · RSS 阅读器** (`dsh.port.rss`)：移植自 `dsh-rss`@0.15.2，仓库 https://github.com/STARDUSTLC666/dsh-rss，许可证 MIT。
- **DSH 移植 · RSS 日报** (`dsh.port.rss_daily`)：移植自 `dsh-rss-daily`@0.7.0，仓库 https://github.com/shangjian2023/dsh-rss-daily，许可证 MIT。
- **DSH 移植 · 新闻日报** (`dsh.port.rss_news_daily`)：移植自 `dsh-rss-news-daily`@1.5.0，仓库 https://github.com/terry2010/dsh-rss-news-daily，许可证 MIT。
- **DSH 移植 · 密钥脱敏** (`dsh.port.secret_scrub`)：移植自 `dsh-secret-scrub`@0.1.4，仓库 https://github.com/jkt-check/dsh-secret-scrub，许可证 MIT。
- **DSH 移植 · 提示词安全审计** (`dsh.port.secure_audit`)：移植自 `dsh-secure-audit`@0.3.0，仓库 https://github.com/PensiveFei/dsh-secure-audit，许可证 MIT。
- **DSH 移植 · 股票均线分析** (`dsh.port.stock_analysis`)：移植自 `@weaxs/dsh-stock-analysis`@0.2.23，仓库 https://github.com/Weaxs/stock-analysis-plugin，许可证 MIT。
- **DSH 移植 · 翻译与词典** (`dsh.port.translate`)：移植自 `dsh-smart-selection-translate`@0.1.3，仓库 https://github.com/Sunshine334419520/smart-selection-translate，许可证 MIT。
- **DSH 移植 · 联合搜索** (`dsh.port.union_search`)：移植自 `dsh-union-search`@0.41.95，仓库 https://github.com/drscrewdriver/dsh-union-search，许可证 MIT。
- **DSH 移植 · 天气** (`dsh.port.weather`)：移植自 `dsh-weather`@0.1.0，仓库 https://github.com/sunshine-lang/dsh-weather，许可证 MIT。
- **DSH 移植 · 台风监测** (`dsh.port.weather_panel`)：移植自 `dsh-weather-panel`@1.9.0，仓库 https://github.com/python3603/dsh-weather-panel，许可证 MIT。
- **DSH 移植 · 网页搜索** (`dsh.port.web_search`)：移植自 `dsh-web-search`@0.1.2，仓库 https://github.com/haibinwang9/dsh-web-search，许可证 MIT。
- **DSH 移植 · 多引擎搜索** (`dsh.port.web_search_multi`)：移植自 `dsh-web-search-multi`@0.2.3，仓库 https://github.com/zmh2000829/dsh-web-search-multi，许可证 MIT。
- **DSH 移植 · 专业搜索** (`dsh.port.web_search_pro`)：移植自 `dsh-web-search-pro`@0.3.2，仓库 https://github.com/anweat/dsh-web-search-pro，许可证 MIT。

> 许可证合规：每个 `.etap` 包的 `manifest.json` 内 `upstream.licenseText` 字段均内嵌上游完整许可证文本及版权声明；本文件与包内 `license`、`upstream.name/version/repository` 字段共同构成归属说明。

## 第二批：DSH Market-Pro 精选移植（20 个）

以下插件从 DSH Market-Pro 高星/高下载索引中筛选（优先 MIT / Apache-2.0 等宽松许可），按功能语义在 V8 中重写或抽取为 Eta 原生 ETAP 包；完整上游许可证文本同样内嵌在各包 `manifest.json` 的 `upstream.licenseText` 字段。

- **DSH 移植 · Draw.io 制图** (`dsh.port.drawio`)：移植自 `@next-ai-drawio/dsh`@0.1.2，仓库 https://github.com/DayuanJiang/next-ai-draw-io，许可证 Apache-2.0。适配说明：上游通过 npx/Node 调用 draw.io MCP；Eta 版为纯 V8 ETAP，实现节点/边与 Mermaid 子集到 draw.io XML 的确定性生成，不运行 Node。
- **DSH 移植 · 命令安全护栏** (`dsh.port.safety_net`)：移植自 `cc-safety-net`@2.12.7，仓库 https://github.com/kenryu42/cc-safety-net，许可证 MIT。适配说明：上游为 Node CLI 钩子；Eta 版在 V8 中重写命令分段与规则分析，提供只读 safety_check 工具（不执行命令）。
- **DSH 移植 · 近 30 天研究** (`dsh.port.last30days`)：移植自 `last30days-skill-cn`@0.1.0，仓库 https://github.com/Jesseovo/last30days-skill-cn，许可证 MIT。适配说明：上游完整研究流程需 Python 爬虫；按 Eta 规则识别为 V8 插件，使用公开热榜接口与 AnySearch 匿名索引实现并内嵌研究技能。
- **DSH 移植 · AnySearch 搜索** (`dsh.port.anysearch`)：移植自 `@anysearch/anysearch-dsh`@0.2.0，仓库 https://github.com/anysearch-team/anysearch-dsh，许可证 MIT。适配说明：Eta V8 原生移植版：按上游功能语义与技能内容重写为 ETAP 包，不依赖 Node/Cordis 运行时；保留上游署名与许可证。
- **DSH 移植 · B 站浏览** (`dsh.port.bili_scroll`)：移植自 `dsh-bili-scroll`@2.5.5，仓库 https://github.com/c1overzz/dsh-bili-scroll，许可证 MIT。适配说明：上游依赖 Python ASR 的部分作为可选说明不打包；V8 版实现搜索、视频信息、字幕读取与评论，并自动携带 buvid3 与 Referer。
- **DSH 移植 · 模型费用** (`dsh.port.cost_meter`)：移植自 `dsh-cost-meter`@1.9.146，仓库 https://github.com/Han-1413141/dsh-cost-meter，许可证 MIT。适配说明：从上游 VERIFIED_PROVIDER_PRICES 提取精简价格库 prices.json；V8 版实现查价、费用计算与多模型比价。
- **DSH 移植 · 番剧搜索** (`dsh.port.anime_find`)：移植自 `@cocofhu/anime-find`@0.1.12，仓库 https://github.com/cocofhu/anime-find，许可证 MIT。适配说明：Bangumi 日历接口在云端不稳定，未打包 calendar 工具；保留搜索与回退。
- **DSH 移植 · 数据质量** (`dsh.port.data_quality`)：移植自 `dsh-data-quality`@0.3.44，仓库 https://github.com/PerryLink/dsh-data-quality，许可证 Apache-2.0。适配说明：V8 重写 CSV 解析、画像、清洗与规则校验；不依赖 Node/Python。
- **DSH 移植 · 基金研究** (`dsh.port.fund_research`)：移植自 `dsh-fund-research`@0.6.6，仓库 https://github.com/PerryLink/dsh-fund-research，许可证 Apache-2.0。适配说明：只使用体积可控的公开接口；不读取 400–700KB 的 pingzhongdata，V8 内完成搜索、详情、净值与指标计算。
- **DSH 移植 · HTML 可视化解答** (`dsh.port.answer_html`)：移植自 `answer-me-with-html`@1.0.0，仓库 https://github.com/QingYunA/answer-me-with-html，许可证 MIT。适配说明：上游依赖 Node CLI am.mjs 与脚本目录生成页面；Eta 版用纯 V8 渲染器 answer_html_create 重写，并内嵌适配后的技能说明。
- **DSH 移植 · 100x 交付工作流** (`dsh.port.skills_100x`)：移植自 `100x-engineer-skill`@0.2.1，仓库 https://github.com/DeadInternetStudios/100x-engineer-skill，许可证 MIT。适配说明：上游技能要求 100x CLI（Node 22/git）；Eta 便携版移除 CLI 依赖，保留交付纪律与方法论，使用 Eta 原生工具与 Agent Team。
- **DSH 移植 · StudyMate 教学法** (`dsh.port.studymate`)：移植自 `@yunmiao/studymate`@2.2.1，仓库 https://github.com/Miaotofu01/Study-Mate，许可证 MIT。适配说明：上游完整系统依赖 studymate_* 工作区工具与角色预设；Eta 版抽取四份自包含教学法技能并去除宿主编排工具依赖。
- **DSH 移植 · Brooks-Lint 代码体检** (`dsh.port.brooks_lint`)：移植自 `brooks-lint`@3.0.0，仓库 https://github.com/hyhmrright/brooks-lint，许可证 MIT。适配说明：上游依赖 ../_shared 文件与 checks.mjs；Eta 版将共享框架内联进技能文本、去除 Node 脚本依赖，保留证据先行的诊断法。
- **DSH 移植 · Bloom 学习法** (`dsh.port.bloom_learning`)：移植自 `bloomtutor-dsh`@0.1.0，仓库 https://github.com/BaronCyrus/bloomtutor-dsh，许可证 MIT。适配说明：抽取六个自包含 learn-* 技能；不包含依赖 references/ 的主控苏格拉底课程技能。
- **DSH 移植 · 工程实践技能组** (`dsh.port.mattpocock`)：移植自 `dsh-mattpocock-skills-deck`@1.9.0-beta.33，仓库 https://github.com/FeatherHunter/dsh-mattpocock-skills-deck，许可证 MIT。适配说明：选取七份自包含中文技能，移除外部脚本模板引用；保留核心方法。
- **DSH 移植 · 提示词改写** (`dsh.port.prompt_rewriter`)：移植自 `dsh-prompt-rewriter`@1.14.0，仓库 https://github.com/huaguoxingkong/dsh-prompt-rewriter，许可证 MIT。适配说明：上游为输入框改写按钮（调用宿主模型）；Eta 版抽取 intent-first 与 workbuddy 规则集为技能，在用户要求时由当前模型执行改写。
- **DSH 移植 · 深度阅读** (`dsh.port.deepread`)：移植自 `dsh-deepread`@1.0.1，仓库 https://github.com/xiehuan123/dsh-deepread，许可证 MIT。适配说明：抽取自包含主技能，去除未打包 references 模板行的引用。
- **DSH 移植 · 交付质检** (`dsh.port.doublecheck`)：移植自 `dsh-doublecheck`@0.10.2，仓库 https://github.com/PerryLink/dsh-doublecheck，许可证 Apache-2.0。适配说明：Eta V8 原生移植版：按上游功能语义与技能内容重写为 ETAP 包，不依赖 Node/Cordis 运行时；保留上游署名与许可证。
- **DSH 移植 · 数据分析大师** (`dsh.port.huashu_excel`)：移植自 `huashu-excel`@1.1.1，仓库 https://github.com/alchaincyf/huashu-excel，许可证 MIT。适配说明：上游依赖 scripts/*.py 与 references/*.md；Eta 版改写为调用 data_profile/data_clean/data_validate、sheet 与 answer_html_create 的原生流程。
- **DSH 移植 · Superpowers 工程纪律** (`dsh.port.superpowers`)：移植自 `superpowers-dsh`@0.6.0，仓库 https://github.com/LayneChai/superpowers-dsh，许可证 MIT。适配说明：技能内容改编自 obra/superpowers（MIT，© Jesse Vincent）；Eta 版选取六份自包含技能并移除未打包参考文件引用。

> 本批全部为纯 V8 ETAP 包：工具脚本不启动 Node/Python/Java 子进程；技能型插件只包含 `manifest.json` 与内嵌技能文本。原版需要外部运行时或 CLI 的能力，已在 V8 侧原地重写或降级为可独立执行的技能说明。

