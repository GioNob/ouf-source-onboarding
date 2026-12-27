'use strict';
const form = document.getElementById('upload');
ThsSession.turn?.('file');
const status = document.getElementById('status');
const result = document.getElementById('result');
const handoff = new URLSearchParams(window.location.search).get('handoff');
const handoffValid = handoff === null || /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(handoff);
async function reportRejection(code) {
  if (!handoff || !handoffValid) return;
  ThsSession.turn?.('blocked');
  try {
    const session = await ThsSession.fetch('/trusted-human/managed-files/session', {credentials: 'same-origin', cache: 'no-store'});
    if (!session.ok) return;
    const {csrfToken, csrfHeader} = await session.json();
    if (!csrfToken || !/^X-[A-Za-z-]+$/.test(csrfHeader)) return;
    await ThsSession.fetch('/trusted-human/managed-files/rejection?handoff=' + encodeURIComponent(handoff), {
      method: 'POST', credentials: 'same-origin', cache: 'no-store',
      headers: {'Content-Type': 'application/json', [csrfHeader]: csrfToken}, body: JSON.stringify({code})
    });
  } catch (_) { /* The local error remains visible if the handoff is unavailable. */ }
}
form.addEventListener('submit', async event => {
  event.preventDefault();
  const file = document.getElementById('file').files?.[0];
  if (!handoffValid || !file) {
    status.textContent = 'Seleziona un file valido.';
    return;
  }
  const formats = JSON.parse(document.getElementById('file').dataset.formats);
  const extension = /\.([^.]+)$/.exec(file.name)?.[1].toLowerCase();
  const format = Object.hasOwn(formats, extension) && formats[extension];
  if (!format) {
    status.textContent = 'Formato non ancora gestito per il caricamento: ' + (file.name.split('.').pop() || 'sconosciuto').slice(0, 16) +
      '. Formati ammessi: ' + Object.keys(formats).join(', ') + '.' + (handoff ? ' Per riprovare, avvia un nuovo caricamento dalla chat.' : '');
    await reportRejection('FORMAT_UNSUPPORTED');
    if (handoff) document.getElementById('send').disabled = true;
    return;
  }
  if (file.size < 1 || file.size > format.maxBytes) {
    status.textContent = 'Il file deve essere non vuoto e non superare ' + format.maxBytes + ' byte.' +
      (handoff ? ' Per riprovare, avvia un nuovo caricamento dalla chat.' : '');
    await reportRejection('SIZE_INVALID');
    if (handoff) document.getElementById('send').disabled = true;
    return;
  }
  const button = document.getElementById('send');
  let refused = false;
  button.disabled = true;
  result.hidden = true;
  ThsSession.turn?.('uploading');
  status.textContent = 'Caricamento in corso…';
  try {
    const session = await ThsSession.fetch('/trusted-human/managed-files/session', { credentials: 'same-origin', cache: 'no-store' });
    if (!session.ok) throw new Error('SESSION');
    const { csrfToken, csrfHeader } = await session.json();
    if (!csrfToken || !/^X-[A-Za-z-]+$/.test(csrfHeader)) throw new Error('SESSION');
    const digest = await crypto.subtle.digest('SHA-256', await file.arrayBuffer());
    const hash = 'sha256:' + Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('');
    const uploadPath = '/trusted-human/managed-files/upload' + (handoff ? '?handoff=' + encodeURIComponent(handoff) : '');
    // The Gateway removes X-OUF-* from browser requests: the name chosen by the person is not one of its headers.
    const response = await ThsSession.fetch(uploadPath, {
      method: 'POST', credentials: 'same-origin', cache: 'no-store',
      headers: { 'Content-Type': format.mediaType, 'X-File-Name': encodeURIComponent(file.name), 'X-Content-SHA256': hash, [csrfHeader]: csrfToken }, body: file,
    });
    if (response.status === 422) {
      const problem = await response.json().catch(() => null);
      if (problem?.limit === 'csv.counts' && typeof problem.detail === 'string') {
        status.textContent = problem.detail + (handoff ? ' Per riprovare, avvia un nuovo caricamento dalla chat.' : '');
        await reportRejection('SIZE_INVALID');
        refused = !!handoff;
        ThsSession.turn?.(refused?'blocked':'file');
        return;
      }
    }
    if (!response.ok) throw new Error('HTTP_' + response.status);
    const uploaded = await response.json();
    const assetId = uploaded.assetId;
    if (!/^[0-9a-f-]{36}$/.test(assetId ?? '')) throw new Error('RESPONSE');
    result.textContent = handoff ? '' : 'File registrato. Asset ID: ' + assetId;
    result.hidden = !!handoff;
    ThsSession.turn?.('uploaded',handoff ? null : 'Aggiungi anche l’Asset ID mostrato qui sotto. L’agente avvierà l’analisi.');
    status.textContent = 'File caricato.';
  } catch (error) {
    ThsSession.turn?.('unknown');
    status.textContent = handoff ? 'Non ho potuto confermare il caricamento. Controlla lo stato nella chat.' : 'Caricamento non riuscito: ' + (error.message ?? 'ERRORE');
  } finally {
    button.disabled = refused;
  }
});
