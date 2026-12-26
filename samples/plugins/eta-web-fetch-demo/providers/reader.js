(function () {
  var target = String(args.url || "").trim();
  if (!/^https?:\/\//i.test(target)) {
    return { ok: false, code: "INVALID_URL", message: "url must use http or https" };
  }
  var envelope = JSON.parse(hostCall("http.request", JSON.stringify({
    method: "GET",
    url: "https://r.jina.ai/" + target,
    headers: { "Accept": "text/markdown" }
  })));
  if (!envelope.ok) {
    return {
      ok: false,
      code: "READER_HTTP_FAILED",
      message: (envelope.error && envelope.error.message) || "network request failed"
    };
  }
  if (envelope.result.status < 200 || envelope.result.status >= 300) {
    return { ok: false, code: "READER_HTTP_ERROR", message: "HTTP " + envelope.result.status };
  }
  var content = String(envelope.result.body || "").trim();
  if (!content) return { ok: false, code: "EMPTY_CONTENT", message: "reader returned empty content" };
  var title = "";
  var firstLine = content.split("\n")[0].trim();
  if (/^Title:\s*/i.test(firstLine)) title = firstLine.replace(/^Title:\s*/i, "").trim();
  return { ok: true, content: content, format: "markdown", title: title || undefined };
})()
