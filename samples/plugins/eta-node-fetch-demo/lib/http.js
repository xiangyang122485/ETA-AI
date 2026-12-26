var timers = require("node:timers/promises");

async function getJson(url, delayMs) {
  if (delayMs > 0) {
    await timers.setTimeout(delayMs);
  }
  var controller = new AbortController();
  var response = await fetch(url, {
    method: "GET",
    headers: { "Accept": "application/json" },
    signal: controller.signal
  });
  var contentType = response.headers.get("content-type") || "";
  if (!response.ok) {
    var error = new Error("HTTP status " + response.status);
    error.code = "HTTP_STATUS_" + response.status;
    error.status = response.status;
    throw error;
  }
  if (contentType.indexOf("json") < 0) {
    return { status: response.status, contentType: contentType, text: (await response.text()).slice(0, 2000) };
  }
  return { status: response.status, contentType: contentType, data: await response.json() };
}

module.exports = { getJson: getJson };
