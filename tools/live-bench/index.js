// Node resolves an explicit directory as a module in `node --test tools/live-bench/`.
const { readdirSync } = require('node:fs');
const { pathToFileURL } = require('node:url');
const { join } = require('node:path');

async function loadTests() {
  for (const name of readdirSync(__dirname, { recursive: true }).sort()) {
    if (name.endsWith('.test.mjs')) await import(pathToFileURL(join(__dirname, name)));
  }
}

if (require.main === module) loadTests().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
