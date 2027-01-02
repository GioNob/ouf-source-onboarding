import {deepStrictEqual} from 'node:assert/strict';
import {appendFileSync, readdirSync, readFileSync} from 'node:fs';
import {relative, sep} from 'node:path';
import {run} from 'node:test';
import {spec} from 'node:test/reporters';

// The pages show local time and the expected texts are Italian: do not depend on the runner's clock zone.
process.env.TZ = 'Europe/Rome';

// Include new test directories too. Browser fixtures using only node:vm need no browser.
const inventory = readdirSync('tests', {recursive:true})
  .filter(name => /\.test\.[cm]?js$/.test(name))
  .map(name => 'tests/' + name.split(sep).join('/')).sort();

function usesPlaywright(file) {
  return /\b(?:(?:require|import)\s*\(\s*|(?:from|import)\s*)['"]playwright['"]/.test(readFileSync(file, 'utf8'));
}

const group = process.argv[2];
if (group === 'verify') {
  // Compare actual results, independently of the selection predicate in either job.
  const actual = [...JSON.parse(process.env.NODE_FILES || '[]'), ...JSON.parse(process.env.BROWSER_FILES || '[]')];
  deepStrictEqual(actual.sort(), inventory);
  console.log(`All ${inventory.length} Node test files ran exactly once.`);
} else {
  if (!['node','browser'].includes(group)) throw new Error('Expected node, browser or verify');
  const files = inventory.filter(file => usesPlaywright(file) === (group === 'browser'));
  if (!files.length) throw new Error(`No test files for ${group}`);
  console.log(files.join('\n'));
  const completed = new Set();
  const tests = run({files, concurrency:true});
  tests.on('test:fail', () => { process.exitCode = 1; });
  tests.on('test:pass', ({file}) => {
    if (file) completed.add(relative('.',file).split(sep).join('/'));
  });
  tests.compose(spec).pipe(process.stdout);
  tests.on('end', () => {
    if (process.exitCode) return;
    const ran = files.filter(file => completed.has(file));
    deepStrictEqual(ran, files, 'Node did not report every selected test file');
    if (process.env.GITHUB_OUTPUT)
      appendFileSync(process.env.GITHUB_OUTPUT, 'files=' + JSON.stringify(ran) + '\n');
  });
}
