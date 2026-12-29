// Serve THS assets exactly as the owner does: page scripts carry the shared session code.
const fs = require('fs'), path = require('path');
const ROOT = path.resolve(__dirname, '../../src/main/resources/ths');
const PAGE_SCRIPTS = new Set(['workflow-review.js','r2f.js', 'permissions.js', 'managed-file-picker.js', 'profile-recovery.js', 'resolution.js', 'ingestion-run-recovery.js', 'table-review.js', 'published-data.js', 'codelist-doubts.js', 'file-expiry.js', 'certificate-settings.js', 'recoveries.js']);
module.exports = name => {
  const body = fs.readFileSync(path.join(ROOT, name));
  const join=prefix=>Buffer.concat([prefix,Buffer.from([10,59,10]),body]);
  if (PAGE_SCRIPTS.has(name)) return join(module.exports('session.js'));
  if (name==='session.js' || name==='source-api-credential.js') return join(module.exports('transport.js'));
  return body;
};
