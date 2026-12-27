const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const asset = require('./ths-asset.cjs');

test('THS riprende la lettura dopo il blocco iniziale senza ripetere una decisione', async () => {
  const calls = [], timers = [], notices = [];
  let ready = false;
  const session = vm.runInNewContext(asset('session.js').toString() + '\nThsSession', {
    location: {pathname: '/trusted-human/onboarding/', search: ''},
    document: {createElement: () => ({setAttribute(){}, remove(){ notices.pop(); }}),
      body: {prepend: element => notices.push(element)}},
    setTimeout: fn => timers.push(fn),
    fetch: async (url, options) => {
      calls.push(options?.method || 'GET');
      return ready ? new Response('ok') : new Response('', {status: 503, headers: {'X-OUF-Startup': 'waiting'}});
    }
  });
  const read = session.fetch('api/card');
  const write = await session.fetch('api/confirm', {method: 'POST'});
  assert.equal(write.status, 503);
  assert.equal(notices.length, 1);
  assert.match(notices[0].textContent, /attesa/);
  ready = true;
  timers.shift()();
  assert.equal((await read).status, 200);
  assert.deepEqual(calls, ['GET', 'POST', 'GET']);
  assert.equal(notices.length, 0);
});
