// Serve THS assets exactly as the owner does: page scripts carry the shared session code.
const fs = require('fs'), path = require('path');
const ROOT = path.resolve(__dirname, '../../src/main/resources/ths');
// A duplicated allow-list can hide a missing session prefix on a newly shipped page.
const java=fs.readFileSync(path.resolve(__dirname,'../../src/main/java/it/comune/trieste/ouf/onboarding/api/ThsAssets.java'),'utf8');
const scripts=java.match(/PAGE_SCRIPTS\s*=\s*Set\.of\(([^)]+)\)/)[1];
const PAGE_SCRIPTS=new Set([...scripts.matchAll(/"([^"]+\.js)"/g)].map(m=>m[1]));
module.exports = (name,{references=false}={}) => {
  let body = fs.readFileSync(path.join(ROOT, name));
  const join=prefix=>Buffer.concat([prefix,Buffer.from([10,59,10]),body]);
  if (name==='references-page.js' || references && name==='workflow-review.js') body=join(module.exports('references.js'));
  if (PAGE_SCRIPTS.has(name)) return join(module.exports('session.js'));
  if (name==='session.js') return join(module.exports('transport.js'));
  return body;
};
