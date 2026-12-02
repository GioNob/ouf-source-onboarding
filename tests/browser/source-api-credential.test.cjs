const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const script = fs.readFileSync(path.resolve(__dirname, '../../src/main/resources/ths/source-api-credential.js'), 'utf8');

function surface(response) {
  let submit;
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
    document: { getElementById: key => ({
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
    value, field, feedback,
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

test('a lost custody response clears the field and does not display the exception', async () => {
  const page = surface(() => { throw new Error(page.value); });
  assert.equal(await page.submit(), false);
  assert.equal(page.field.value, '');
  assert.match(page.feedback.textContent, /Esito non disponibile/);
  assert.ok(!page.feedback.textContent.includes(page.value));
});
