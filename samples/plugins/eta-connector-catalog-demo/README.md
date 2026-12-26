# Connector Catalog Provider Demo

一个最小的 ETAP 外部插件，用 `connectors` + `network` 能力整份接管 Eta 的 MCP「连接应用」目录。

## 行为

- 未填写 `endpoint` 时返回一条内置示例连接器。
- 填写 HTTPS `endpoint` 后，用 `hostCall("http.request")` 拉取 `{"entries":[...]}` 或数组；条目字段与 `connectorCatalog` 合同一致。
- 在「连接应用」页顶部把「连接器目录来源」切换到 `demo.connector.catalog/remote` 即生效；停用插件、卸载或脚本失败时自动回退内置目录。
