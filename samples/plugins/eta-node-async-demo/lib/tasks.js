function delay(ms, value) {
  return new Promise(function (resolve) {
    setTimeout(function () { resolve(value); }, ms);
  });
}

async function run(text, delayMs) {
  var before = await Promise.resolve("start");
  var delayed = await delay(delayMs, text);
  await new Promise(function (resolve) { setImmediate(resolve); });
  return {
    phase: before,
    text: delayed,
    waitedMs: delayMs
  };
}

module.exports = { delay: delay, run: run };
