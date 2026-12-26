var format = require("./lib/format.mjs");
var esmKit = require("eta-esm-kit");
var slugify = esmKit.default;

module.exports = function (args) {
  var text = typeof args.text === "string" ? args.text.trim() : "";
  if (!text) return { ok: false, error: "text is required" };
  return {
    ok: true,
    title: format.title,
    summary: format.summarize(text),
    slug: slugify(text),
    exports: Object.keys(esmKit).sort()
  };
};
