(function () {
  var settings = args.settings || {};
  var key = String(settings.api_key || "").trim();
  if (!key) {
    return JSON.stringify({ ok: false, code: "MISSING_KEY", message: "请先在插件设置中填写 Groq API Key" });
  }
  var model = String(settings.model || "whisper-large-v3-turbo").trim() || "whisper-large-v3-turbo";
  var fields = { model: model, response_format: "json" };
  var language = String(args.language || "").trim();
  if (language) fields.language = language;

  var envelope = JSON.parse(hostCall("http.request", JSON.stringify({
    method: "POST",
    url: "https://api.groq.com/openai/v1/audio/transcriptions",
    headers: { "Authorization": "Bearer " + key, "Accept": "application/json" },
    audio: {
      handle: args.audio.handle,
      field: "file",
      filename: "speech.wav",
      contentType: "audio/wav",
      fields: fields
    }
  })));
  if (!envelope.ok) {
    return JSON.stringify({
      ok: false,
      code: "ASR_HTTP_FAILED",
      message: (envelope.error && envelope.error.message) || "网络请求失败"
    });
  }
  if (envelope.result.status < 200 || envelope.result.status >= 300) {
    return JSON.stringify({
      ok: false,
      code: "ASR_HTTP_ERROR",
      message: "HTTP " + envelope.result.status + ": " + String(envelope.result.body || "").slice(0, 160)
    });
  }
  var parsed = JSON.parse(envelope.result.body || "{}");
  var text = String(parsed.text || "").trim();
  if (!text) {
    return JSON.stringify({ ok: false, code: "EMPTY_TEXT", message: "识别服务没有返回文本" });
  }
  return JSON.stringify({ ok: true, text: text });
})()
