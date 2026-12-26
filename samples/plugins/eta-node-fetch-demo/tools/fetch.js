var http = require("./lib/http");

module.exports = async function (args) {
  var url = typeof args.url === "string" ? args.url.trim() : "";
  if (!url) return { ok: false, error: "url is required" };
  var delayMs = typeof args.delayMs === "number" && args.delayMs >= 0 ? args.delayMs : 0;
  try {
    var result = await http.getJson(url, delayMs);
    return { ok: true, status: result.status, contentType: result.contentType, data: result.data, text: result.text };
  } catch (error) {
    return { ok: false, code: error.code || "FETCH_FAILED", message: error.message };
  }
};
