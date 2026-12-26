(function () {
  var settings = args.settings || {};
  var endpoint = String(settings.endpoint || "").trim();
  if (!/^https:\/\//i.test(endpoint)) {
    return JSON.stringify({ ok: false, message: "请先在插件设置中填写 HTTPS webhook 地址" });
  }
  var key = String(settings.api_key || "").trim();
  var headers = { "Content-Type": "application/json", "Accept": "application/json" };
  if (key) headers["Authorization"] = "Bearer " + key;

  var envelope = JSON.parse(hostCall("http.request", JSON.stringify({
    method: "POST",
    url: endpoint,
    headers: headers,
    body: {
      action: args.action,
      arguments: args.arguments || {},
      source: "eta-memory-plugin"
    }
  })));
  if (!envelope.ok) {
    return JSON.stringify({
      ok: false,
      message: (envelope.error && envelope.error.message) || "记忆 webhook 网络请求失败"
    });
  }
  if (envelope.result.status < 200 || envelope.result.status >= 300) {
    return JSON.stringify({
      ok: false,
      message: "记忆 webhook HTTP " + envelope.result.status + ": " + String(envelope.result.body || "").slice(0, 160)
    });
  }
  var parsed = JSON.parse(envelope.result.body || "{}");
  if (parsed && parsed.ok === false) {
    return JSON.stringify({ ok: false, message: String(parsed.message || "外部记忆服务返回失败") });
  }
  if (parsed && parsed.ok === true && parsed.result) {
    return JSON.stringify({ ok: true, result: parsed.result });
  }
  return JSON.stringify({ ok: true, result: parsed });
})()
