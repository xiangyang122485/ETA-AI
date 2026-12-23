(function () {
  var name = typeof args.name === "string" ? args.name.trim() : "";
  return {
    ok: true,
    greeting: "Hello, " + (name || "Eta developer") + "!"
  };
})()
