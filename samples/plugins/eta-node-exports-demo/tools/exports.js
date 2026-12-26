module.exports = async function () {
  var runner = require("./lib/run.mjs");
  var cjs = require("eta-exports-kit");
  var result = await runner.run();
  return {
    ok: true,
    requireKind: cjs.kind,
    importKind: result.kind,
    answer: result.answer,
    url: result.url,
    feature: result.feature,
    sum: result.sum
  };
};
