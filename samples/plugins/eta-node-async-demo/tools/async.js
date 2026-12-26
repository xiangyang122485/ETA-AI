var tasks = require("./lib/tasks");

module.exports = async function (args) {
  var text = typeof args.text === "string" ? args.text.trim() : "";
  if (!text) return { ok: false, error: "text is required" };
  var delayMs = typeof args.delayMs === "number" && args.delayMs >= 0 ? args.delayMs : 50;
  var result = await tasks.run(text, delayMs);
  return { ok: true, phase: result.phase, text: result.text, waitedMs: result.waitedMs };
};
