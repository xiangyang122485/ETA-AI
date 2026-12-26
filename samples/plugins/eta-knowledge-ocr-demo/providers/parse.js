(function () {
  var settings = args.settings || {};
  var key = String(settings.api_key || "").trim();
  if (!key) {
    return JSON.stringify({ ok: false, code: "MISSING_KEY", message: "请先在插件设置中填写 OCR.Space API Key" });
  }
  var doc = args.document || {};
  var formatHint = String(doc.formatHint || "text").trim();
  var extension = formatHint === "pdf" ? "pdf"
    : formatHint === "word" ? "docx"
    : formatHint === "presentation" ? "pptx"
    : formatHint === "spreadsheet" ? "xlsx"
    : "txt";
  var mime = String(doc.mimeType || "").trim();
  if (!/^[A-Za-z0-9.+\/-]+$/.test(mime)) mime = extension === "pdf" ? "application/pdf" : "application/octet-stream";
  var fields = {
    apikey: key,
    language: String(settings.language || "chi_sim+eng").trim() || "chi_sim+eng",
    filetype: extension,
    OCREngine: "2",
    scale: "true",
    isTable: "false"
  };

  var envelope = JSON.parse(hostCall("http.request", JSON.stringify({
    method: "POST",
    url: "https://api.ocr.space/parse/image",
    headers: { "Accept": "application/json" },
    document: {
      handle: doc.handle,
      field: "file",
      filename: "document." + extension,
      contentType: mime,
      fields: fields
    }
  })));
  if (!envelope.ok) {
    return JSON.stringify({
      ok: false,
      code: "OCR_HTTP_FAILED",
      message: (envelope.error && envelope.error.message) || "网络请求失败"
    });
  }
  if (envelope.result.status < 200 || envelope.result.status >= 300) {
    return JSON.stringify({
      ok: false,
      code: "OCR_HTTP_ERROR",
      message: "HTTP " + envelope.result.status + ": " + String(envelope.result.body || "").slice(0, 160)
    });
  }
  var parsed = JSON.parse(envelope.result.body || "{}");
  if (parsed.IsErroredOnProcessing) {
    var errorList = parsed.ErrorMessage || [];
    return JSON.stringify({
      ok: false,
      code: "OCR_FAILED",
      message: String(Array.isArray(errorList) ? errorList.join("; ") : errorList).slice(0, 200) || "OCR 服务解析失败"
    });
  }
  var results = parsed.ParsedResults || [];
  var segments = [];
  for (var i = 0; i < results.length; i++) {
    var text = String(results[i] && results[i].ParsedText || "").trim();
    if (text) segments.push({ locator: "第" + (i + 1) + "页", text: text });
  }
  if (!segments.length) {
    return JSON.stringify({ ok: false, code: "EMPTY_TEXT", message: "OCR 服务没有返回文字" });
  }
  return JSON.stringify({
    ok: true,
    format: formatHint,
    segments: segments,
    notes: ["由插件 OCR.Space 解析；扫描页文字由 OCR 识别，可能有个别错字"]
  });
})()
