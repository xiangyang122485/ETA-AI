var path = require("node:path");
var util = require("util");

module.exports = function (args) {
  var raw = typeof args.path === "string" ? args.path.trim() : "";
  if (!raw) return { ok: false, error: "path is required" };
  var normalized = path.normalize(raw);
  var segments = normalized.split("/").filter(function (part) { return part.length > 0; });
  return {
    ok: true,
    normalized: normalized,
    dirname: path.dirname(normalized),
    basename: path.basename(normalized),
    extname: path.extname(normalized),
    segments: segments.length,
    base64: Buffer.from(normalized, "utf8").toString("base64"),
    summary: util.format("%s (%d chars)", path.basename(normalized), normalized.length)
  };
};
