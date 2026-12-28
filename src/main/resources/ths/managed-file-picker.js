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
const field=id=>document.getElementById(id);
const excel=field('excel'), sheet=field('sheet'), header=field('header');
let proposal;
const notes={
  HIDDEN_SHEET:'Hai scelto un foglio nascosto.',
  HIDDEN_ROWS:'La tabella comprende anche le righe nascoste.',
  FILTERS:'I filtri non escludono righe.',
  CACHED_FORMULAS:'Le formule usano solo il risultato salvato, che potrebbe essere vecchio.',
  DUPLICATE_NAMES:'I nomi ripetuti sono numerati. Controlla i nomi proposti.',
  MISSING_NAMES:'Alle colonne senza nome è stata aggiunta la lettera della colonna. Controlla i nomi proposti.',
  COLORS:'I colori non entrano nella tabella. Se hanno un significato, riportalo in una colonna prima di caricare il file.',
  SHEET_LIMIT:'Il foglio supera i limiti di lettura. Scegli un altro foglio o dividi il file.',
  SHORTENED_NAMES:'Alcuni nomi sono stati abbreviati.',
  PADDED_NUMBERS:'I codici mantengono gli zeri iniziali mostrati nel foglio.',
  TOTALS:'Possibili totali o subtotali inclusi. Puoi escluderli durante la verifica delle righe.',
  QUARANTINE:'Ci sono righe con celle non leggibili. Saranno isolate nella verifica.',
  EMPTY_SHEET:'Il foglio è vuoto. Scegline un altro.',
  NO_VISIBLE_SHEET:'Scegli un foglio. Nessun foglio è visibile.',
  INVALID_HEADER:'Indica una riga con un nome per ogni colonna.',
  MERGED_CELLS:'Ci sono celle unite nell’intestazione o nei dati. Controlla la riga scelta o separa le celle.',
  NO_DATA:'Non ci sono righe di dati dopo l’intestazione.'
};
function element(tag,text) {
  const node=document.createElement(tag);
  node.textContent=text;
  return node;
}
function changed() {
  proposal=null;
  sendFile.textContent='Mostra anteprima';
  field('columns').textContent='';
  field('warnings').replaceChildren();
  field('lines').replaceChildren();
  status.textContent='';
}
field('file').addEventListener?.('change',()=>{
  if (uncertain || completed) return;
  changed();
  excel.hidden=true;
  header.value='';
  if (!/\.xlsx?$/i.test(field('file').files?.[0]?.name || '')) sendFile.textContent='Carica file';
  ThsSession.turn('file','Premi «'+sendFile.textContent+'».',()=>sendFile);
});
if (excel) {
  sheet.onchange=()=>{ changed(); header.value=''; return form.requestSubmit(); };
  header.oninput=changed;
  header.onchange=()=>form.requestSubmit();
}
async function showPreview(file,format,csrfHeader,csrfToken) {
  proposal=null;
  const params=new URLSearchParams({preview:'1'});
  if (handoff) params.set('handoff',handoff);
  if (!excel.hidden && sheet.value!=='-1') {
    params.set('sheet',sheet.value);
    if (header.value) params.set('header',header.value);
  }
  const response=await ThsSession.fetch('/trusted-human/managed-files/upload?'+params,{
    method:'POST',credentials:'same-origin',cache:'no-store',
    headers:{'Content-Type':format.mediaType,[csrfHeader]:csrfToken},body:file
  });
  const data=await response.json();
  if (!response.ok) {
    status.textContent=([422,429].includes(response.status) && data.detail) || 'Non posso leggere il file. Verifica la sessione e il formato.';
    ThsSession.turn('file',status.textContent);
    return;
  }
  sheet.replaceChildren();
  if (data.sheetIndex<0) {
    const empty=element('option','Scegli un foglio');
    empty.value='-1';
    sheet.append(empty);
  }
  for (const info of data.sheets) {
    const option=element('option',info.name+(info.hidden?' (nascosto)':''));
    option.value=String(info.index);
    option.disabled=!info.selectable;
    sheet.append(option);
  }
  sheet.value=String(data.sheetIndex);
  header.value=data.headerRow==null?'':String(data.headerRow);
  field('lines').replaceChildren();
  for (const line of data.lines) {
    const tr=document.createElement('tr');
    const tag=line.row===data.headerRow?'th':'td';
    tr.append(element('th',String(line.row)),...line.cells.map(text=>element(tag,text)));
    field('lines').append(tr);
  }
  field('columns').textContent=data.columns.length?'Colonne proposte — '+data.columns.map(c=>c.name).join(' · '):'';
  field('warnings').replaceChildren(...data.warnings.map(code=>element('li',notes[code] || code)));
  excel.hidden=false;
  if (data.choice) proposal={file,...data.choice};
  sendFile.textContent=proposal?'Conferma e carica':'Mostra anteprima';
  status.textContent=notes[data.rejection] || '';
  ThsSession.turn('preview',status.textContent || 'Controlla foglio, intestazione e nomi delle colonne, poi premi «Conferma e carica».',
    ()=>proposal?sendFile:sheet);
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
  const workbook=extension==='xls'||extension==='xlsx';
  const preview=workbook && (!proposal || proposal.file!==file || String(proposal.sheetIndex)!==sheet.value ||
    String(proposal.headerRow)!==header.value);
  ThsSession.turn?.(preview?'reading':'uploading');
  status.textContent = preview?'Leggo il foglio…':'Caricamento in corso…';
  field('file').disabled=true;
  if (excel) excel.disabled=true;
  try {
    const session = await (ThsSession.read || ThsSession.fetch)(sessionUrl,{credentials:'same-origin',cache:'no-store'});
    if (!session.ok) throw new Error('SESSION');
    const { csrfToken, csrfHeader } = await session.json();
    if (!csrfToken || !/^X-[A-Za-z-]+$/.test(csrfHeader)) throw new Error('SESSION');
    if (preview) return await showPreview(file,format,csrfHeader,csrfToken);
    const choice=workbook?{'X-Excel-Choice':[proposal.sheetIndex,proposal.headerRow,proposal.fingerprint].join(':')}:{};
    const digest = await crypto.subtle.digest('SHA-256', await file.arrayBuffer());
    const hash = 'sha256:' + Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('');
    const uploadPath = '/trusted-human/managed-files/upload' + (handoff ? '?handoff=' + encodeURIComponent(handoff) : '');
    // The Gateway removes X-OUF-* from browser requests: the name chosen by the person is not one of its headers.
    if (!handoff) direct=crypto.randomUUID();
    receipt(true);
    const response = await ThsSession.fetch(uploadPath, {
      method: 'POST', credentials: 'same-origin', cache: 'no-store',
      headers: { ...choice, ...(direct?{'X-Upload-Receipt':direct}:{}), 'Content-Type': format.mediaType, 'X-File-Name': encodeURIComponent(file.name), 'X-Content-SHA256': hash, [csrfHeader]: csrfToken }, body: file,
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
        if (workbook) changed();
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
  } finally {
    if (!completed && !uncertain) {
      field('file').disabled=false;
      if (excel) excel.disabled=false;
      if (ThsSession.limit) ThsSession.limit(sendFile,false);
      else sendFile.disabled=false;
    }
  }
});
