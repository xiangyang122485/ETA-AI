var path = require("node:path");
var labels = require("./labels.json");

module.exports = {
  title: function () {
    return labels.title;
  },
  summary: function (text) {
    return path.basename("notes/" + text.trim().replace(/\s+/g, "-")) + " · " + labels.title;
  }
};
