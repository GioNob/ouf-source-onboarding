const { test } = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');

const script = require('./ths-asset.cjs')('source-api-credential.js').toString();

function surface(response) {
  let submit, onReturn;
  let reloaded = false;
  let body;
  const button = { disabled: false };
  const field = { value: 'fixture-' + require('node:crypto').randomUUID() };
  const feedback = { textContent: '' };
  const form = {
    action: '/trusted-human/onboarding/source-api/api/credential/fixture',
    dataset: { csrfHeader: 'X-CSRF-TOKEN', csrfToken: 'csrf-fixture' },
    addEventListener: (event, handler) => { assert.equal(event, 'submit'); submit = handler; },
    querySelector: () => button
  };
  const value = field.value;
  vm.runInNewContext(script, {
    document: { visibilityState:'visible',addEventListener:(name,fn)=>{if(name==='visibilitychange')onReturn=fn;},getElementById: key => ({
      'source-credential': form, credential: field, 'source-credential-feedback': feedback
    })[key] },
    TextEncoder,
    location: { reload: () => { reloaded = true; } },
    fetch: async (url, request) => {
      assert.equal(field.value, '');
      assert.equal(url, form.action);
      assert.equal(request.credentials, 'same-origin');
      assert.equal(request.cache, 'no-store');
      assert.equal(request.redirect, 'error');
      assert.equal(request.headers['X-CSRF-TOKEN'], form.dataset.csrfToken);
      assert.equal(request.headers['Content-Type'], 'application/octet-stream');
      assert.equal(Buffer.from(request.body).toString(), value);
      body = request.body;
      return response();
    }
  });
  return {
    value, field, feedback,form,onReturn, reloaded:()=>reloaded,
    submit: async () => {
      let prevented = false;
      await submit({ preventDefault: () => { prevented = true; } });
      assert.ok(prevented);
      assert.ok(body.every(value => value === 0));
      assert.equal(button.disabled, false);
      return reloaded;
    }
  };
}

test('THS sends the credential only in the bounded secure request body', async () => {
  const page = surface(() => ({ ok: true, status: 204 }));
  assert.equal(await page.submit(), true);
  assert.equal(page.field.value, '');
  assert.equal(page.feedback.textContent, '');
});

test('riconcilia il deposito dopo un guasto senza ripetere la scrittura', async()=>{
  for(const status of [500,507,599]) {
    const page=surface(()=>({ok:false,status}));
    assert.equal(await page.submit(),true);
    assert.equal(page.field.value,'');
  }
  assert.equal(await surface(()=>{throw new TypeError('offline');}).submit(),true);
});

test('a lost custody response clears the field and does not display the exception', async () => {
  const page = surface(() => { throw new Error(page.value); });
  assert.equal(await page.submit(), false);
  assert.equal(page.field.value, '');
  assert.match(page.feedback.textContent, /Esito non disponibile/);
  assert.ok(!page.feedback.textContent.includes(page.value));
});

test('al ritorno cancella la credenziale prima della rilettura HTML',()=>{
  const page=surface(()=>assert.fail('Nessuna trasmissione'));
  page.onReturn();
  assert.equal(page.field.value,'');
  assert.ok(page.form.hidden && page.form.inert);
  assert.ok(page.reloaded());
});
