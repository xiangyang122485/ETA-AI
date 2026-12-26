var crypto = require("node:crypto");

module.exports = function (args) {
  var text = typeof args.text === "string" ? args.text : "";
  var algorithm = typeof args.algorithm === "string" && args.algorithm ? args.algorithm : "sha256";
  var hash = args.hmacKey
    ? crypto.createHmac(algorithm, String(args.hmacKey)).update(text)
    : crypto.createHash(algorithm).update(text);
  return {
    ok: true,
    algorithm: algorithm,
    hex: hash.copy().digest("hex"),
    base64: hash.digest("base64")
  };
};
