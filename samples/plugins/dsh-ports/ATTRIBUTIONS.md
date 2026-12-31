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
