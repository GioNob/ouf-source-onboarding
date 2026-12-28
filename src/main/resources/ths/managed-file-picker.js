'use strict';
const form = document.getElementById('upload');
ThsSession.turn?.('file');
const status = document.getElementById('status');
const result = document.getElementById('result');
const handoff = new URLSearchParams(window.location.search).get('handoff');
const handoffValid = handoff === null || /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(handoff);
const sendFile=document.getElementById('send');
ThsSession.command?.(sendFile);
const sessionUrl='/trusted-human/managed-files/session';
const receiptKey='ouf-ths-upload-v1:'+handoff;
let uncertain=false, completed=false, direct;
try {
  const saved=sessionStorage.getItem(receiptKey);
  if (!handoff && /^[a-f0-9-]{36}$/.test(saved)) direct=saved;
  uncertain=handoff ? saved==='pending' : !!direct;
} catch { /* Tab only. */ }
let follow;
function receipt(pending) {
  uncertain=pending;
  if (!pending) direct=null;
  try {
    if (pending) sessionStorage.setItem(receiptKey,handoff?'pending':direct);
    else sessionStorage.removeItem(receiptKey);
  } catch { /* No file or credentials are stored. */ }
}
function uploaded(assetId) {
  if (!handoff && !/^[0-9a-f-]{36}$/.test(assetId ?? '')) throw new Error('RESPONSE');
  receipt(false);
  completed=true;
  result.textContent = handoff ? '' : 'File registrato. Asset ID: ' + assetId;
  result.hidden = !!handoff;
  ThsSession.turn?.('uploaded',handoff ? null : 'Aggiungi anche l’Asset ID mostrato qui sotto. L’agente avvierà l’analisi.');
  status.textContent = 'File caricato.';
}
async function checkUpload() {
  if (!handoffValid || completed) return;
  ThsSession.turn('reading','Verifico lo stato del caricamento.');
  try {
    const query=handoff?'?handoff='+handoff:direct?'?receipt='+direct:'';
    const response=await ThsSession.read(sessionUrl+query,{cache:'no-store'});
    if (!response.ok) return ThsSession.turn('unknown');
    const {uploadStatus,assetId}=await response.json();
    if (uncertain) {
      follow ??= ThsSession.observe(handoff || direct);
      if (uploadStatus==='PENDING') return follow(true,'Attendo la ricevuta del file. Non ripeto il caricamento.');
      follow(false);
    }
    if (uploadStatus==='STAGED') return uploaded(assetId);
    if ((handoff || direct) && uploadStatus!=='PENDING') {
      if (uploadStatus==='EXPIRED' || uploadStatus==='REJECTED') receipt(false);
      return ThsSession.turn(uploadStatus==='EXPIRED'?'expired':'blocked');
    }
    if (uncertain) return ThsSession.turn('unknown','Manca la ricevuta del file. Verifica nella chat prima di caricare di nuovo.');
    return ThsSession.turn('file');
  } catch { ThsSession.turn('unknown'); }
}
ThsSession.monitor?.(checkUpload);
if ((handoff || direct) && handoffValid && ThsSession.read) checkUpload();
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
  if (sendFile.disabled || uncertain || completed) return;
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
  sendFile.disabled=true;
  result.hidden = true;
  ThsSession.turn?.('uploading');
  status.textContent = 'Caricamento in corso…';
  try {
    const session = await (ThsSession.read || ThsSession.fetch)(sessionUrl,{credentials:'same-origin',cache:'no-store'});
    if (!session.ok) throw new Error('SESSION');
    const { csrfToken, csrfHeader } = await session.json();
    if (!csrfToken || !/^X-[A-Za-z-]+$/.test(csrfHeader)) throw new Error('SESSION');
    const digest = await crypto.subtle.digest('SHA-256', await file.arrayBuffer());
    const hash = 'sha256:' + Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('');
    const uploadPath = '/trusted-human/managed-files/upload' + (handoff ? '?handoff=' + encodeURIComponent(handoff) : '');
    // The Gateway removes X-OUF-* from browser requests: the name chosen by the person is not one of its headers.
    if (!handoff) direct=crypto.randomUUID();
    receipt(true);
    const response = await ThsSession.fetch(uploadPath, {
      method: 'POST', credentials: 'same-origin', cache: 'no-store',
      headers: { ...(direct?{'X-Upload-Receipt':direct}:{}), 'Content-Type': format.mediaType, 'X-File-Name': encodeURIComponent(file.name), 'X-Content-SHA256': hash, [csrfHeader]: csrfToken }, body: file,
    });
    if (response.status === 422) {
      const problem = await response.json().catch(() => null);
      if (problem?.limit === 'csv.counts' && typeof problem.detail === 'string') {
        status.textContent = problem.detail + (handoff ? ' Per riprovare, avvia un nuovo caricamento dalla chat.' : '');
        await reportRejection('SIZE_INVALID');
        receipt(false);
        ThsSession.turn?.(handoff?'blocked':'file');
        return;
      }
    }
    if (!response.ok) {
      if ([400,413,415,422].includes(response.status) || response.headers?.get('X-OUF-Startup')==='waiting') {
        receipt(false);
        status.textContent='File non accettato. Verifica il file prima di riprovare.';
        return ThsSession.turn('file');
      }
      throw new Error('HTTP_' + response.status);
    }
    const {assetId}=await response.json();
    if (!/^[0-9a-f-]{36}$/.test(assetId ?? '')) throw new Error('RESPONSE');
    uploaded(assetId);
  } catch (error) {
    ThsSession.turn?.('unknown');
    status.textContent=uncertain?'Caricamento da verificare. Non inviare di nuovo il file.':'Non ho inviato il file. Verifica la sessione.';
    if (uncertain && !['HTTP_401','HTTP_403'].includes(error.message)) return checkUpload();
    if (!uncertain && !handoff) ThsSession.turn?.('file');
  }
});
