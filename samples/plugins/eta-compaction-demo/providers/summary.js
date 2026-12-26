(function () {
  var transcript = String(args.transcript || "");
  if (!transcript.trim()) {
    return JSON.stringify({ ok: false, message: "没有可压缩的对话历史" });
  }
  var previous = String(args.previousSummary || "").trim();
  var target = Math.max(200, Math.min(Number(args.targetChars) || 2000, 12000));
  var sections = transcript.split(/\n\n(?=\[[a-z_]+\]\n)/);
  var bullets = [];
  var seen = {};
  for (var i = 0; i < sections.length; i++) {
    var section = sections[i];
    var match = /^\[([a-z_]+)\]\n([\s\S]*)$/.exec(section);
    if (!match) continue;
    var role = match[1];
    if (role === "system" || role === "developer") continue;
    var text = match[2].replace(/\s+/g, " ").trim();
    if (!text) continue;
    var line = "- " + (role === "user" ? "用户：" : role === "assistant" ? "助手：" : "工具：") + text.slice(0, 220);
    if (seen[line]) continue;
    seen[line] = true;
    bullets.push(line);
  }
  if (!bullets.length) {
    return JSON.stringify({ ok: false, message: "没有可摘要的用户或工具内容" });
  }
  var summary = "";
  if (previous) {
    summary += "已有摘要：\n" + previous.slice(-Math.floor(target * 0.35)) + "\n\n";
  }
  summary += "本轮压缩摘要（本地规则插件生成）：\n" + bullets.slice(-40).join("\n");
  if (summary.length > target) summary = summary.slice(0, target);
  return JSON.stringify({ ok: true, summary: summary });
})()
