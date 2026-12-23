(function () {
  var text = typeof args.text === "string" ? args.text : "";
  var lines = text.split(/\r?\n/);
  var unchecked = 0;
  var checked = 0;
  var headings = [];
  var uncheckedItems = [];

  for (var i = 0; i < lines.length; i += 1) {
    var line = lines[i];
    var task = /^\s*[-*+]\s+\[([ xX])\]\s+(.+)$/.exec(line);
    if (task) {
      if (task[1].toLowerCase() === "x") {
        checked += 1;
      } else {
        unchecked += 1;
        uncheckedItems.push(task[2].trim());
      }
    }
    var heading = /^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$/.exec(line);
    if (heading) {
      headings.push({ level: heading[1].length, title: heading[2].trim() });
    }
  }

  return {
    ok: true,
    plugin: "eta.text.checklist",
    uncheckedCount: unchecked,
    checkedCount: checked,
    uncheckedItems: uncheckedItems,
    headings: headings
  };
})()
