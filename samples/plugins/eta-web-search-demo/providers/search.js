(function () {
  var query = String(args.query || "").trim();
  var limit = Math.max(1, Math.min(10, Number(args.maxResults) || 5));
  if (!query) return { ok: false, code: "INVALID_QUERY", message: "query is required" };
  var url = "https://zh.wikipedia.org/w/api.php?action=query&list=search&format=json&utf8=1" +
    "&srlimit=" + encodeURIComponent(String(limit)) + "&srsearch=" + encodeURIComponent(query);
  var envelope = JSON.parse(hostCall("http.request", JSON.stringify({
    method: "GET",
    url: url,
    headers: { "Accept": "application/json" }
  })));
  if (!envelope.ok) {
    return {
      ok: false,
      code: "SEARCH_HTTP_FAILED",
      message: (envelope.error && envelope.error.message) || "network request failed"
    };
  }
  if (envelope.result.status < 200 || envelope.result.status >= 300) {
    return { ok: false, code: "SEARCH_HTTP_ERROR", message: "HTTP " + envelope.result.status };
  }
  var payload = JSON.parse(envelope.result.body);
  var rows = (payload.query && payload.query.search) || [];
  function strip(value) {
    return String(value || "")
      .replace(/<[^>]*>/g, " ")
      .replace(/&quot;/g, '"')
      .replace(/&amp;/g, "&")
      .replace(/\s+/g, " ")
      .trim();
  }
  var results = rows.slice(0, limit).map(function (row) {
    var title = String(row.title || "").trim();
    return {
      title: title,
      url: "https://zh.wikipedia.org/wiki/" + encodeURIComponent(title.replace(/ /g, "_")),
      snippet: strip(row.snippet) || "维基百科条目",
      site_name: "维基百科"
    };
  }).filter(function (item) { return item.title && item.url; });
  return { ok: true, results: results };
})()
