(function () {
  var name = typeof args.name === "string" ? args.name : "";
  var envelope = JSON.parse(hostCall("services.call", JSON.stringify({
    service: "demo.greeter",
    method: "hello",
    args: { name: name }
  })));
  return { ok: envelope.ok === true, response: envelope };
})()
