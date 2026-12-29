'use strict';

const form = document.getElementById('source-credential');
const secret = document.getElementById('credential');
const feedback = document.getElementById('source-credential-feedback');

ThsSession.turn('choices','Compila il modulo e conferma il deposito.',secret);
form.addEventListener('submit', async event => {
  event.preventDefault();
  const button = form.querySelector('button');
  button.disabled = true;
  const body = new TextEncoder().encode(secret.value);
  secret.value = '';
  try {
    const response = await ThsSession.fetch(form.action, {
      method: 'POST',
      credentials: 'same-origin',
      cache: 'no-store',
      redirect: 'error',
      headers: {
        'Content-Type': 'application/octet-stream',
        [form.dataset.csrfHeader]: form.dataset.csrfToken
      },
      body
    });
    if (response.ok || response.status === 409 || ThsTransport.temporary(response.status)) {
      location.reload();
    } else {
      feedback.textContent = 'La credenziale non è stata salvata. Riapri il modulo per verificare lo stato.';
    }
  } catch (error) {
    if (ThsTransport.interrupted(error)) return location.reload();
    feedback.textContent = 'Esito non disponibile. Riapri il modulo per verificare il deposito.';
  } finally {
    body.fill(0);
    button.disabled = false;
  }
});
