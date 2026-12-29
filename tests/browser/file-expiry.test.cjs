const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const {chromium} = require('playwright');
const asset = require('./ths-asset.cjs');

const history = [{version: 1, from: 45, to: 30, by: '7f3c<b>admin</b>', at: '2026-12-01T09:30:00Z'}];
const term = {days: 30, version: 1, defaultDays: 30, noticeDays: 7, minDays: 7, maxDays: 365, changes: history};
const read = {term, csrfHeader: 'X-CSRF', csrfToken: 'token'};
const preview = {days: 10, files: 12, expiringNow: 1, expiringThen: 5, earliest: '2027-01-08T09:30:00Z'};

async function open(use, width = 1100) {
  const server = http.createServer((request, response) => {
    const name = request.url.endsWith('.js') ? 'file-expiry.js' : request.url.endsWith('.css') ? 'file-expiry.css' : 'file-expiry.html';
    response.setHeader('Content-Type', name.endsWith('.js') ? 'text/javascript' : name.endsWith('.css') ? 'text/css' : 'text/html;charset=UTF-8');
    response.end(asset(name));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const browser = await chromium.launch({headless: true});
  try {
    const page = await browser.newPage({viewport: {width, height: 900}, timezoneId: 'America/New_York'});
    const calls = [], errors = [], replies = {'GET term': [read], 'GET preview': [preview], 'POST term': []};
    page.on('pageerror', error => errors.push(error.message));
    await page.route('**/api/**', route => {
      const request = route.request(), url = new URL(request.url()), key = request.method() + ' ' + url.pathname.split('/').pop();
      calls.push({key, query: url.search, body: request.postDataJSON(), csrf: request.headers()['x-csrf']});
      const queue = replies[key], reply = queue.length > 1 ? queue.shift() : queue[0];
      return route.fulfill(typeof reply.status === 'number' ? reply : {json: reply,headers:{'X-OUF-Review-Actor':'a'.repeat(64)}});
    });
    const start = () => page.goto('http://127.0.0.1:' + server.address().port + '/trusted-human/managed-files/expiry/');
    await use({page, calls, replies, start});
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
    server.close();
  }
}
async function picture(page, name) {
  fs.mkdirSync('target/browser-evidence', {recursive: true});
  await page.screenshot({path: 'target/browser-evidence/file-expiry-' + name + '.png', fullPage: true});
}
const said = (page, text) => page.locator('#status').filter({hasText: text}).waitFor();

test('mostra il termine, i limiti e chi lo ha cambiato, senza interpretare i testi', () => open(async ({page, calls, start}) => {
  await start();
  await page.getByRole('heading', {name: 'Termine attuale: 30 giorni'}).waitFor();
  assert.match(await page.locator('#limits').textContent(), /Da 7 a 365 giorni/);
  const cells = await page.locator('#rows td').allTextContents();
  assert.match(cells[0], /^1 dicembre 2026.*10:30$/); // The Italian time, whatever the zone of the browser.
  assert.deepEqual(cells.slice(1), ['7f3c<b>admin</b>', '45 giorni', '30 giorni']);
  assert.equal(await page.locator('#confirm').isVisible(), false);
  assert.deepEqual(calls.map(call => call.key), ['GET term']);
  await picture(page, 'termine');
}));

test('prima mostra quanti file scadrebbero e salva solo dopo la conferma', () => open(async ({page, calls, replies, start}) => {
  const changed = {...term, days: 10, version: 2, changes: [{version: 2, from: 30, to: 10, by: 'admin', at: '2027-01-01T09:30:00Z'}, ...history]};
  replies['POST term'] = [{status: 503, headers: {'Retry-After': '1'}, body: ''}, {term: changed}];
  await start();
  await page.getByLabel('Nuovo termine, in giorni').fill('10');
  await page.getByRole('button', {name: 'Mostra che cosa cambia'}).click();
  await page.getByRole('heading', {name: 'Da 30 giorni a 10 giorni'}).waitFor();
  assert.equal(calls.at(-1).query, '?days=10');
  assert.equal(await page.locator('#soon').textContent(), 'Scadono entro il giorno 8 gennaio 2027');
  assert.equal(await page.locator('#before').textContent(), '1 su 12');
  assert.equal(await page.locator('#after').textContent(), '5 su 12');
  assert.match(await page.locator('#effect').textContent(), /non cancella nulla subito.*almeno 7 giorni di preavviso/);
  assert.ok(!calls.some(call => call.key === 'POST term'));
  await picture(page, 'anteprima');
  await page.getByRole('button', {name: 'Conferma il nuovo termine'}).click();
  await said(page, 'non risulta applicato');
  assert.deepEqual(calls.map(c=>c.key),['GET term','GET preview','POST term','GET term']);
  await page.getByRole('button', {name:'Mostra che cosa cambia'}).click();
  await said(page, 'stessa richiesta');
  await page.getByRole('button', {name:'Conferma il nuovo termine'}).click();
  await said(page, 'Nuovo termine salvato: 10 giorni.');
  const posts = calls.filter(call => call.key === 'POST term');
  assert.equal(posts.length, 2); // The identical command, with the same key.
  assert.deepEqual(posts[0], posts[1]);
  assert.equal(posts[0].csrf, 'token');
  assert.deepEqual({...posts[0].body, commandKey: ''}, {days: 10, expectedVersion: 1, commandKey: '', confirmed: true});
  assert.equal(await page.locator('#rows tr').count(), 2);
  assert.equal(await page.locator('#confirm').isVisible(), false);
  await picture(page, 'salvato');
}));

test('un valore diverso da quello mostrato non si può confermare', () => open(async ({page, calls, start}) => {
  await start();
  const days = page.getByLabel('Nuovo termine, in giorni'), check = page.getByRole('button', {name: 'Mostra che cosa cambia'});
  for (const wrong of ['6', '366', '10.5', '']) {
    await days.fill(wrong);
    await check.click();
    await said(page, 'Il termine deve essere fra 7 e 365 giorni.');
  }
  await days.fill('30');
  await check.click();
  await said(page, 'Il termine è già di 30 giorni.');
  assert.equal(calls.length, 1);
  await days.fill('10');
  await check.click();
  await page.locator('#confirm').waitFor();
  await days.fill('20');
  assert.equal(await page.locator('#confirm').isVisible(), false);
}));

test('se un’altra persona ha cambiato il termine rilegge e non sovrascrive', () => open(async ({page, calls, replies, start}) => {
  replies['GET term'] = [read, {...read, term: {...term, days: 60, version: 2}}];
  replies['POST term'] = [{status: 409, json: {code: 'ONB_FILE_TERM_STALE'}}];
  await start();
  await page.getByLabel('Nuovo termine, in giorni').fill('10');
  await page.getByRole('button', {name: 'Mostra che cosa cambia'}).click();
  await page.getByRole('button', {name: 'Conferma il nuovo termine'}).click();
  await said(page, 'qualcuno ha cambiato il termine');
  await page.getByRole('heading', {name: 'Termine attuale: 60 giorni'}).waitFor();
  assert.equal(calls.filter(call => call.key === 'POST term').length, 1);
}));

test('senza il permesso la pagina non mostra né valori né comandi', () => open(async ({page, replies, start}) => {
  replies['GET term'] = [{status: 403, json: {code: 'ONB_CAPABILITY_DENIED'}}];
  await start();
  await page.locator('#ths-turn').filter({hasText:'Accesso negato'}).waitFor();
  for (const id of ['edit', 'confirm', 'history']) assert.equal(await page.locator('#' + id).isVisible(), false);
  await picture(page, 'senza-permesso');
}, 390));

test('la scheda della pratica mostra la data, il preavviso e poi perché non si apre più', async () => {
  const browser = await chromium.launch({headless: true});
  try {
    const page = await browser.newPage({viewport: {width: 900, height: 900}});
    const id = '00000000-0000-4000-8000-000000000002', errors = [];
    const scheduled = 'Il file scade il giorno 24 gennaio 2027 se nessuno lo approva.';
    const notice = 'Attenzione: il file scade il giorno 24 gennaio 2027. Se nessuno lo approva prima, ouf ne cancella il contenuto e dovrai caricarlo di nuovo.';
    const expired = 'Il file è scaduto il giorno 24 gennaio 2027 perché nessuno lo ha approvato in tempo. Per riprendere chiedi alla chat un nuovo collegamento e carica di nuovo il file.';
    const card = {challenge_id: id, onboarding_version_id: id, source_id: 'luoghi', source_name: 'Luoghi civici', version: 1,
      configuration_hash: 'sha256:' + 'a'.repeat(64), status: 'CREATED', onboardingState: 'IN_REVIEW', lockVersion: 1,
      expires_at: new Date(Date.now() + 600_000).toISOString(), progress: {workflowState: 'IN_REVIEW', allowedActions: []},
      fileExpiry: {phase: 'SCHEDULED', at: '2027-01-24T09:30:00Z', note: scheduled}};
    let reply = {json: {card, csrfHeader: 'X-CSRF-TOKEN', csrfToken: 'fixture'}};
    page.on('pageerror', error => errors.push(error.message));
    await page.route('**/*', route => {
      const url = new URL(route.request().url());
      assert.equal(url.hostname, 'ths.test');
      if (url.pathname.includes('/api/')) return route.fulfill(reply);
      const name = url.pathname.endsWith('.js') ? 'workflow-review.js' : url.pathname.endsWith('.css') ? 'workflow-review.css' : 'workflow-review.html';
      return route.fulfill({body: asset(name), contentType: name.endsWith('.js') ? 'text/javascript' : name.endsWith('.css') ? 'text/css' : 'text/html'});
    });
    await page.goto('https://ths.test/trusted-human/onboarding/?challenge=' + id);
    await page.getByText(scheduled).waitFor();
    card.fileExpiry = {...card.fileExpiry, phase: 'NOTICE', note: notice};
    await page.reload();
    await page.locator('p.warnings').filter({hasText: notice}).waitFor();
    await picture(page, 'preavviso-scheda');
    reply = {status: 410, json: {code: 'ONB_FILE_EXPIRED', detail: expired}};
    await page.reload();
    await page.getByText(expired).waitFor();
    assert.equal(await page.locator('#approve').isDisabled() || !await page.locator('#approve').isVisible(), true);
    await picture(page, 'scaduto-scheda');
    assert.deepEqual(errors, []);
  } finally { await browser.close(); }
});
