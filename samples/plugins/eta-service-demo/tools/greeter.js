(function () {
  var call = args || {};
  var input = call.args || {};
  if (call.method === "hello") {
    var name = typeof input.name === "string" && input.name.trim() ? input.name.trim() : "plugin";
    return { ok: true, message: "Hello, " + name + "!" };
  }
  return { ok: false, error: "unknown_method" };
})()
