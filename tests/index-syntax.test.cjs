const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");

const html = fs.readFileSync("index.html", "utf8");
const scripts = [...html.matchAll(/<script\\b(?![^>]*\\bsrc=)[^>]*>([\\s\\S]*?)<\\/script>/gi)]
  .map(match => match[1])
  .filter(source => source.trim());

assert.ok(scripts.length > 0, "Expected at least one inline script");
scripts.forEach((source, index) => {
  new vm.Script(source, { filename: `index.inline.${index + 1}.js` });
});
console.log(`${scripts.length} inline dashboard scripts passed syntax checks`);
