(function () {
  var settings = args.settings || {};
  var endpoint = String(settings.endpoint || "").trim();
  if (!endpoint) {
    return JSON.stringify({
      ok: true,
      entries: [
        {
          id: "demo_remote_notes",
          name: "Demo Remote Notes",
          description: "由外部插件动态目录提供的示例连接器（未填写远端目录地址时的回退示例）。",
          category: "office",
          auth: "bearer",
          keywords: ["demo remote notes", "远程笔记"],
          endpoint: "https://mcp.example.com/mcp",
          monogram: "DR",
          color: "#5B6CFF",
          tokenUrl: "https://example.com/account/tokens",
          hint: "填写服务商颁发的个人访问令牌后保存。"
        }
      ]
    });
  }
  if (!/^https:\/\//i.test(endpoint)) {
    return JSON.stringify({ ok: false, message: "目录地址必须是 HTTPS" });
  }
  var headers = { "Accept": "application/json" };
  var key = String(settings.api_key || "").trim();
  if (key) headers["Authorization"] = "Bearer " + key;
  var envelope = JSON.parse(hostCall("http.request", JSON.stringify({
    method: "GET",
    url: endpoint,
    headers: headers
  })));
  if (!envelope.ok) {
    return JSON.stringify({
      ok: false,
      message: (envelope.error && envelope.error.message) || "目录请求失败"
    });
  }
  if (envelope.result.status < 200 || envelope.result.status >= 300) {
    return JSON.stringify({ ok: false, message: "目录 HTTP " + envelope.result.status });
  }
  var parsed;
  try {
    parsed = JSON.parse(envelope.result.body || "[]");
  } catch (error) {
    return JSON.stringify({ ok: false, message: "目录响应不是合法 JSON" });
  }
  if (Array.isArray(parsed)) return JSON.stringify({ ok: true, entries: parsed });
  if (parsed && parsed.ok === false) {
    return JSON.stringify({ ok: false, message: String(parsed.message || "目录服务返回失败") });
  }
  if (parsed && Array.isArray(parsed.entries)) {
    return JSON.stringify({ ok: true, entries: parsed.entries });
  }
  return JSON.stringify({ ok: false, message: "目录响应缺少 entries 数组" });
})()
