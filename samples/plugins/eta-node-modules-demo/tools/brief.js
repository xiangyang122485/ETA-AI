var format = require("./lib/format");
var slug = require("eta-mini-slug");

module.exports = function (args) {
  var text = typeof args.text === "string" ? args.text.trim() : "";
  if (!text) return { ok: false, error: "text is required" };
  return {
    ok: true,
    title: format.title(),
    slug: slug.slugify(text),
    chars: text.length,
    summary: format.summary(text)
  };
};
