(function () {
  var prompt = typeof args.prompt === "string" ? args.prompt.trim() : "";
  if (!prompt) {
    return { ok: false, code: "PROMPT_REQUIRED" };
  }

  var settings = args.settings || {};
  var model = typeof args.model === "string" && args.model.trim()
    ? args.model.trim()
    : (typeof settings.default_model === "string" && settings.default_model.trim() ? settings.default_model.trim() : "flux");
  var width = Number.isFinite(args.width) ? Math.max(256, Math.min(2048, Math.round(args.width))) : 1024;
  var height = Number.isFinite(args.height) ? Math.max(256, Math.min(2048, Math.round(args.height))) : 1024;
  var seed = Number.isFinite(args.seed) ? Math.round(args.seed) : null;
  var encodedPrompt = encodeURIComponent(prompt);
  var url = "https://image.pollinations.ai/prompt/" + encodedPrompt +
    "?width=" + width + "&height=" + height + "&model=" + encodeURIComponent(model);
  if (seed !== null) url += "&seed=" + seed;

  return {
    ok: true,
    plugin: "eta.pollinations.image",
    mode: settings.api_key ? "authenticated-capability-available" : "anonymous-compatible-url",
    image_request: {
      url: url,
      prompt: prompt,
      model: model,
      width: width,
      height: height,
      seed: seed
    },
    url: url,
    prompt: prompt,
    model: model,
    width: width,
    height: height,
    seed: seed
  };
})()
