'use strict';
const form = document.getElementById('upload');
ThsSession.turn?.('file');
const status = document.getElementById('status');
const result = document.getElementById('result');
const query = new URLSearchParams(window.location.search);
const handoff = query.get('handoff');
const attached = query.has('profileId');
const handoffValid = handoff === null || /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(handoff);
const sendFile=document.getElementById('send');
ThsSession.command?.(sendFile);
const sessionUrl='/trusted-human/managed-files/session';
const receiptKey='ouf-ths-upload-v1:'+handoff;
// Same phases as ManagedFileChatHandoff.UploadState. Only a confirmed refusal or
// a fenced cancellation permits replacing a choice whose outcome was unknown.
const phases=new Set(['NOT_STARTED','IN_PROGRESS','UNKNOWN','STAGED','REJECTED','EXPIRED']);
let observation=0;
let phase='NOT_STARTED', uncertain=false, completed=false, direct, retrying=false, follow;
const field=id=>document.getElementById(id);
function transition(next) {
  if (!phases.has(next)) throw Error('UPLOAD_STATE');
  observation++;
  phase=next;
  uncertain=phase==='IN_PROGRESS' || phase==='UNKNOWN';
  completed=phase==='STAGED';
  if (!uncertain) {
    follow?.(false);
    follow=undefined;
    if (field('abandon')) field('abandon').hidden=true;
    if (!completed) direct=null;
  }
  try {
    if (uncertain) sessionStorage.setItem(receiptKey,handoff?'pending':direct);
    else sessionStorage.removeItem(receiptKey);
  } catch { /* No file or credentials are stored. */ }
}
try {
  const saved=sessionStorage.getItem(receiptKey);
  if (!handoff && /^[a-f0-9-]{36}$/.test(saved)) direct=saved;
  if (handoff ? saved==='pending' : direct) transition('UNKNOWN');
} catch { /* Tab only. */ }

function unlock(message) {
  field('file').disabled=false;
  if (excel) excel.disabled=false;
  if (message) status.textContent=message;
  ThsSession.turn('file',message);
  if (ThsSession.limit) ThsSession.limit(sendFile,false);
  else sendFile.disabled=false;
}

function showIsolations(selector) {
  const panel=field('isolations');
  if (!panel) return;
  panel.hidden=false;
  const previous=field('previousIssues'),next=field('nextIssues'),list=field('isolationList');
  const label=field('isolationStatus');
  const reasons={COLUMN_COUNT:'numero di colonne diverso dall’intestazione',
    HEADER_REPEATED:'intestazione ripetuta',DBF_RECORD:'record DBF illeggibile',
    DBF_CELL_ENCODING:'codifica della cella DBF non valida',GEOMETRY_SIZE:'geometria troppo grande'};
  async function page(offset,back=[],skipped=0) {
    previous.disabled=next.disabled=true;
    list.replaceChildren();
    try {
      const response=await ThsSession.read(sessionUrl+'?isolations=1&'+selector+'&offset='+offset,{cache:'no-store'});
      if ([401,403,404,410].includes(response.status)) {
        previous.hidden=next.hidden=true;
        label.textContent='Dettaglio non più accessibile.';
        return;
      }
      if (!response.ok) throw Error('PAGE');
      const data=await response.json();
      const pinned=selector.get('pinned');
      const after=data.nextOffset ?? offset+data.items.length;
      if ((pinned && pinned!==data.profileId) || (data.offset!=null && data.offset!==offset)
          || !Number.isSafeInteger(data.total) || data.total<data.items.length
          || (data.hasMore && (!Number.isSafeInteger(after) || after<=offset))) throw Error('PAGE');
      if (data.profileId) selector.set('pinned',data.profileId);
      if (!data.items.length && data.hasMore && skipped<8) {
        label.textContent='Pagina vuota. Continuo a cercare anomalie visibili…';
        return await page(after,back,skipped+1);
      }
      for (const item of data.items) {
        const where=(item.layer?'Layer '+item.layer+', ':'')+'riga '+item.row+(item.column?', colonna '+item.column:'');
        list.append(element('li',where+' — '+(reasons[item.reason] || item.reason)));
      }
      label.textContent=!data.items.length && data.hasMore
        ? 'Nessuna anomalia visibile in questa pagina. Continua con Successive.'
        : data.partial ? 'Anomalie visibili · almeno '+data.total+'.'
        : data.items.length ? 'Anomalie da '+(offset+1)+' a '+(offset+data.items.length)+' di '+data.total+'.'
        : offset ? 'Nessun’altra anomalia visibile.'
        : data.profileId?'Nessuna anomalia registrata.':'Il profilo non è ancora disponibile. Riprova dopo l’analisi.';
      if (skipped) label.textContent+=' Lettura continuata dopo una pagina vuota.';
      previous.hidden=!back.length;
      previous.onclick=()=>page(back.at(-1),back.slice(0,-1));
      next.hidden=!data.hasMore && !!data.profileId;
      next.textContent=data.hasMore?'Successive':'Verifica di nuovo';
      next.onclick=()=>data.hasMore?page(after,[...back,offset]):page(0);
    } catch {
      label.textContent='Dettaglio non disponibile. Verifica la sessione e riprova.';
      next.hidden=false;
      next.textContent='Riprova';
      next.onclick=()=>page(offset,back);
    } finally { previous.disabled=next.disabled=false; }
  }
  next.onclick=()=>page(0);
}

function uploaded(assetId) {
  if (!handoff && !/^[0-9a-f-]{36}$/.test(assetId ?? '')) throw new Error('RESPONSE');
  transition('STAGED');
  showIsolations(new URLSearchParams(handoff?{handoff}:{assetId}));
  result.textContent = handoff ? '' : 'File registrato. Asset ID: ' + assetId;
  result.hidden = !!handoff;
  ThsSession.turn?.('uploaded',handoff ? null : 'Aggiungi anche l’Asset ID mostrato qui sotto. L’agente avvierà l’analisi.');
  status.textContent = 'File caricato.';
}
async function checkUpload() {
  if (!handoffValid) return;
  const reading=++observation;
  ThsSession.turn('reading','Verifico lo stato del caricamento.');
  try {
    const query=handoff?'?handoff='+handoff:direct?'?receipt='+direct:'';
    const response=await ThsSession.read(sessionUrl+query,{cache:'no-store'});
    if (reading!==observation) return;
    if (!response.ok) return ThsSession.turn('unknown');
    const data=await response.json();
    const {uploadStatus,assetId,uploadVersion}=data;
    if (reading!==observation) return;
    if (completed && uploadStatus!=='STAGED') return ThsSession.turn('unknown');
    if (uploadStatus==='STAGED') return uploaded(assetId);
    if (uploadStatus==='EXPIRED') {
      transition('EXPIRED');
      if (handoff) {
        if(field('expiredChoice')) field('expiredChoice').hidden=false;
        return ThsSession.turn('expired','Collegamento scaduto. Puoi caricare direttamente e proseguire nella stessa chat.');
      }
      return unlock('Ricevuta scaduta. Scegli il file da caricare.');
    }
    if (uploadStatus==='NOT_STARTED' && uncertain) {
      transition('NOT_STARTED');
      return unlock('Il file non risulta inviato. Controlla il file e conferma di nuovo il caricamento.');
    }
    if (uploadStatus==='REJECTED') {
      transition('REJECTED');
      return unlock('File non registrato. Puoi scegliere il file corretto.');
    }
    if (uncertain || uploadStatus==='IN_PROGRESS' || uploadStatus==='UNKNOWN') {
      transition(uploadStatus==='IN_PROGRESS'?'IN_PROGRESS':'UNKNOWN');
      const abandon=field('abandon');
      if(abandon && uploadVersion!=null) {
        abandon.hidden=false;
        abandon.onclick=async()=>{
          abandon.disabled=true;
          try {
            const response=await ThsSession.fetch('/trusted-human/managed-files/upload'+query+'&abandon=1&version='+uploadVersion,
              {method:'POST',credentials:'same-origin',cache:'no-store',headers:{[data.csrfHeader]:data.csrfToken}});
            if(response.status===204) {
              transition('REJECTED');
              return unlock('Invio annullato. Puoi scegliere un altro file.');
            }
          } catch { /* Reconcile cancellation too. */ }
          finally { abandon.disabled=false; }
          await checkUpload();
        };
      }
      follow ??= ThsSession.observe(handoff || direct);
      return follow(true,'Verifico la ricevuta senza ripetere l’invio. Puoi annullare il tentativo ancora aperto.');
    }
    return unlock();
  } catch { if(reading===observation) ThsSession.turn('unknown'); }
}

const excel=field('excel'), sheet=field('sheet'), header=field('header');
let proposal;
function showNames(columns) {
  const list=field('csvHeader');
  list.replaceChildren(...columns.map(name=>element('li',name)));
  list.hidden=false;
}

if (attached) {
  showIsolations(new URLSearchParams({assetId:query.get("assetId"),pinned:query.get("profileId")}));
  field('title').textContent='Controlla la prima riga del CSV allegato';
  field('instructions').textContent='Se vedi dati, non confermare. Aggiungi i nomi delle colonne e allega il file corretto.';
  field('fileLabel').hidden=field('file').hidden=field('file').disabled=true;
  sendFile.textContent='Conferma i nomi';
  const selection='?assetId='+encodeURIComponent(query.get('assetId'))+'&profileId='+encodeURIComponent(query.get('profileId'));
  let decision;
  async function readHeader(afterWrite=false) {
    decision=null;
    field('csvHeader').replaceChildren();
    ThsSession.turn('reading','Verifico i nomi delle colonne.');
    try {
      const response=await ThsSession.read(sessionUrl+selection,{cache:'no-store',afterWrite});
      if (!response.ok) return ThsSession.turn('blocked','Intestazione non disponibile. Controlla il file e la sessione.');
      const {header,csrfToken,csrfHeader}=await response.json();
      if (header.confirmed===true) {
        sendFile.hidden=true;
        status.textContent='Nomi confermati. L’agente può proseguire con lo stesso file.';
        return ThsSession.turn('done',status.textContent);
      }
      if (header.confirmed!==false || !header.columns?.length || !/^sha256:[0-9a-f]{64}$/.test(header.fingerprint)
          || !csrfToken || !/^X-[A-Za-z-]+$/.test(csrfHeader)) throw new Error('HEADER');
      showNames(header.columns);
      decision={[csrfHeader]:csrfToken,'X-Confirmed-CSV':header.fingerprint};
      status.textContent='La prima riga contiene solo nomi di colonne?';
      ThsSession.turn('preview',status.textContent,()=>sendFile);
    } catch { ThsSession.turn('unknown'); }
  }
  form.addEventListener('submit',async event=>{
    event.preventDefault();
    if (!decision || sendFile.disabled) return;
    const headers=decision;
    decision=null;
    ThsSession.turn('saving');
    try {
      const response=await ThsSession.fetch('/trusted-human/managed-files/upload'+selection,
        {method:'POST',credentials:'same-origin',cache:'no-store',headers});
      if (response.status===401 || response.status===403) return ThsSession.turn('blocked');
    } catch { /* Reconcile a lost response by reading the same profile. */ }
    await readHeader(true);
  });
  ThsSession.monitor(()=>readHeader(),{suspend:clearIsolations});
  readHeader();
} else {
  ThsSession.monitor?.(checkUpload,{suspend(){
    clearIsolations();
    result.textContent=status.textContent='';
    result.hidden=true;
    field('abandon').hidden=true;
  }});
  if ((handoff || direct) && handoffValid && ThsSession.read) checkUpload();
}
function clearIsolations() {
  field('isolationList').replaceChildren();
  field('isolationStatus').textContent='';
  field('previousIssues').hidden=true;
  field('nextIssues').onclick=null;
  field('isolations').hidden=true;
  if (attached) showIsolations(new URLSearchParams({assetId:query.get("assetId"),pinned:query.get("profileId")}));
}


let names={};
const notes={
  HIDDEN_SHEET:'Hai scelto un foglio nascosto.',
  HIDDEN_ROWS:'La tabella comprende anche le righe nascoste.',
  HIDDEN_COLUMNS:'La tabella comprende anche le colonne nascoste.',
  FORMULA_PRECISION:'Sono stati rimossi residui di calcolo dai risultati salvati delle formule.',
  INHERITED_NAMES:'Per alcune colonne è stato usato il titolo della riga sopra.',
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
  XLSX_TIME_GAP:'ora inesistente al cambio dell’ora',
  XLSX_TIME_AMBIGUOUS:'ora ambigua al cambio dell’ora',
  XLSX_TIME_ZONE_UNDECLARED:'fuso orario non dichiarato',
  XLSX_DATE_OUT_OF_RANGE:'data fuori dal calendario ammesso',
  XLSX_NUMBER_OUT_OF_RANGE:'numero fuori dai limiti di lettura',
  XLSX_FORMULA_WITHOUT_CACHED_VALUE:'formula senza risultato salvato valido',
  XLSX_CELL_ERROR:'errore nella cella Excel',
  CELL_ERROR:'valore o formato non leggibile',
  EMPTY_SHEET:'Il foglio è vuoto. Scegline un altro.',
  NO_VISIBLE_SHEET:'Scegli un foglio. Nessun foglio è visibile.',
  UNCERTAIN_HEADER:'La proposta di intestazione è incerta. Controlla la riga indicata e correggila se necessario.',
  INVALID_HEADER:'Guarda l’anteprima e inserisci il numero della riga con i nomi delle colonne.',
  MERGED_CELLS:'Ci sono celle unite nell’intestazione o nei dati. Controlla la riga scelta o separa le celle.',
  NO_DATA:'Non ci sono righe di dati dopo l’intestazione.'
};
function element(tag,text) {
  const node=document.createElement(tag);
  node.textContent=text;
  return node;
}
function changed() {
  names={};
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
  const list=field('csvHeader');
  if (list) { list.hidden=true; list.replaceChildren(); }
  header.value='';
  if (!/\.(xlsx?|csv)$/i.test(field('file').files?.[0]?.name || '')) sendFile.textContent='Carica file';
  ThsSession.turn('file','Premi «'+sendFile.textContent+'».',()=>sendFile);
});
if (excel) {
  sheet.onchange=()=>{ changed(); header.value=''; return form.requestSubmit(); };
  header.oninput=changed;
  header.onchange=()=>form.requestSubmit();
}
// Preview is read-only. Confirmed uploads never repeat on a timer.
async function readerRequest(path,options,key,confirming=!!options.headers['X-Excel-Choice']) {
  const slot='ouf-file-reader-v1:'+key;
  let job;
  try { job=JSON.parse(sessionStorage.getItem(slot)); } catch { /* Tab only. */ }
  job ??= {start:Date.now(),attempt:0,due:0};
  const cancel=field('cancelRetry');
  // Reselecting the same bytes after a startup refusal resumes the command and deadline.
  if (confirming && direct) {
    job.receipt ??= direct;
    options.headers['X-Upload-Receipt']=job.receipt;
  }
  const directKey=job.receipt || direct;
  const selection=field('file').files;
  for (;;) {
    if (job.due>Date.now()) {
      retrying=true;
      status.textContent='Lettore occupato o non disponibile. Riprovo automaticamente.';
      ThsSession.turn('retry',status.textContent);
      const resume=await new Promise(resolve=>{
        const timer=setTimeout(()=>resolve(true),job.due-Date.now());
        if (cancel) {
          cancel.hidden=false;
          cancel.onclick=()=>{clearTimeout(timer);resolve(false);};
        }
      });
      retrying=false;
      if (cancel) cancel.hidden=true;
      if (!resume || field('file').files!==selection || completed) {
        status.textContent='Tentativi interrotti.';
        ThsSession.turn('file',status.textContent);
        return null;
      }
    }
    if (ThsSession.state==='stale') return null;
    if (job.attempt) {
      status.textContent=confirming?'Riprovo il caricamento…':'Riprovo la lettura…';
      ThsSession.turn(confirming?'uploading':'reading',status.textContent);
    }
    if (confirming) {
      direct=directKey;
      transition('IN_PROGRESS');
    }
    job.attempt++;
    try { sessionStorage.setItem(slot,JSON.stringify(job)); } catch { /* Tab only. */ }
    let response, data;
    try {
      response=await ThsSession.fetch(path,{...options,observation:!confirming,
        signal:globalThis.AbortSignal?.timeout(65000)},true);
      if (!confirming && response.ok) data=await response.json();
    } catch (error) {
      if (confirming || !ThsSession.interrupted(error)) throw error;
      response=undefined;
    }
    if (response?.status===503 && response.headers?.get?.('X-OUF-Startup')==='invalid') {
      if(confirming) transition('NOT_STARTED');
      status.textContent='Il servizio non è configurato correttamente. Contatta l’amministratore.';
      ThsSession.turn('file',status.textContent);
      return null;
    }
    // Even a startup refusal returns to the receipt check and the person.
    const wait=!confirming && (!response || ThsSession.temporary(response.status));
    if (!wait) {
      // Standalone readers without the session scheduler wait here before checking the receipt.
      if (confirming && !ThsSession.resumption && (response.status===429 || response.status===503)) {
        const hint=response.headers?.get?.('Retry-After');
        const delay=/^\d+$/.test(hint)?1000*Number(hint):Date.parse(hint)-Date.now();
        if (delay>0) await new Promise(resolve=>setTimeout(resolve,delay));
      }
      try { sessionStorage.removeItem(slot); } catch { /* Tab only. */ }
      return confirming || !response.ok ? response : {ok:true,status:response.status,data};
    }
    const hint=response?.headers?.get('Retry-After');
    const after=/^\d+$/.test(hint)?Date.now()+1000*Number(hint):Date.parse(hint)||0;
    job.alertOpen=job.attempt>=128 || Date.now()>=job.start+86400000;
    job.due=Math.max(after,Date.now()+(job.alertOpen?900000:Math.ceil(ThsSession.backoff(job.attempt-1))));
    try { sessionStorage.setItem(slot,JSON.stringify(job)); } catch { /* Tab only. */ }
  }
}
async function showPreview(file,format,csrfHeader,csrfToken,edits,hash) {
  proposal=null;
  const params=new URLSearchParams({preview:'1'});
  if (handoff) params.set('handoff',handoff);
  if (!excel.hidden && sheet.value!=='-1') {
    params.set('sheet',sheet.value);
    if (header.value) params.set('header',header.value);
  }
  const response=await readerRequest('/trusted-human/managed-files/upload?'+params,{
    method:'POST',credentials:'same-origin',cache:'no-store',
    headers:{...edits,'Content-Type':format.mediaType,[csrfHeader]:csrfToken},body:file
  },'preview:'+hash);
  if (!response) return;
  const data=response.ok ? response.data : await response.json().catch(()=>({}));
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
    const label=line.row===data.headerRow?' (intestazione)':line.row<data.headerRow?' (esclusa)':'';
    tr.append(element('th',line.row+label));
    for (const text of line.cells) {
      const cell=element(tag,'');
      if (/\s{2}|^\s|\s$|[\r\n\t]/.test(text)) cell.append(element('pre',text));
      else cell.textContent=text;
      tr.append(cell);
    }
    field('lines').append(tr);
  }
  field('columns').textContent=data.columns.length?'Colonne proposte — '+data.columns.map(c=>c.name).join(' · '):'';
  for (const column of data.columns) if (!column.raw?.trim() || names[column.column]) {
    const label=element('label',' Nome colonna '+column.column+' ');
    const input=element('input','');
    input.value=column.name;
    input.maxLength=256;
    input.oninput=()=>{
      proposal=null;
      if (input.value.trim()) names[column.column]=input.value.trim();
      else delete names[column.column];
      sendFile.textContent='Mostra anteprima';
      ThsSession.turn('file','Controlla il nuovo nome con «Mostra anteprima».',()=>sendFile);
    };
    label.append(input);
    field('columns').append(label);
  }
  field('warnings').replaceChildren(...data.warnings.map(code=>element('li',notes[code] || code)));
  if (data.issues?.length) field('warnings').append(element('li','Celle da verificare (fino a 12 esempi)'));
  for (const issue of data.issues || []) field('warnings').append(element('li',
    'Riga '+issue.row+', colonna '+issue.column+' — '+(notes[issue.code] || issue.code)+'.'));
  if (data.headerRow) {
    const skipped=data.headerRow-1;
    const before=skipped===1?'Una riga precedente esclusa':skipped+' righe precedenti escluse';
    field('warnings').append(element('li',before+'. La riga '+data.headerRow+' dà i nomi alle colonne.'));
  }
  const limits=data.limits;
  if (limits) field('warnings').append(element('li','Limiti della tabella CSV — '+limits.columns+' colonne, '+limits.rows+' righe, '+limits.cells+' celle, '+limits.bytes+' byte.'));
  excel.hidden=false;
  if (data.choice) proposal={file,...data.choice};
  sendFile.textContent=proposal?'Conferma e carica':'Mostra anteprima';
  status.textContent=data.detail || notes[data.rejection] || '';
  ThsSession.turn('preview',status.textContent || 'Controlla foglio, intestazione e nomi delle colonne, poi premi «Conferma e carica».',
    ()=>proposal?sendFile:data.rejection==='INVALID_HEADER'?header:sheet);
}
if (!attached) form.addEventListener('submit', async event => {
  event.preventDefault();
  if (sendFile.disabled || uncertain || completed || retrying) return;
  const selection=document.getElementById('file').files;
  let file=selection?.[0];
  if (!handoffValid || !file) {
    status.textContent = 'Seleziona un file valido.';
    return;
  }
  const formats = JSON.parse(document.getElementById('file').dataset.formats);
  if (file && (selection.length>1 || /\.(shp|shx|dbf|prj|cpg)$/i.test(file.name))) {
    if (!formats.zip) {
      status.textContent='Seleziona un solo file. Il caricamento Shapefile non è abilitato.';
      return;
    }
    sendFile.disabled=true;
    try {
      file=await shapeZip(Array.from(selection),formats.zip.maxBytes);
      if (selection!==field('file').files) return;
    } catch (error) {
      status.textContent=error.message;
      return;
    } finally { sendFile.disabled=false; }
  }
  const extension = /\.([^.]+)$/.exec(file.name)?.[1].toLowerCase();
  const format = Object.hasOwn(formats, extension) && formats[extension];
  if (!format) {
    status.textContent = 'Formato non ancora gestito per il caricamento: ' + (file.name.split('.').pop() || 'sconosciuto').slice(0, 16) +
      '. Formati ammessi: ' + Object.keys(formats).join(', ') + '.';
    transition('REJECTED');
    unlock(status.textContent);
    return;
  }
  if (file.size < 1 || file.size > format.maxBytes) {
    status.textContent = 'Il file deve essere non vuoto e non superare ' + format.maxBytes + ' byte.';
    transition('REJECTED');
    unlock(status.textContent);
    return;
  }
  sendFile.disabled=true;
  result.hidden = true;
  const workbook=extension==='xls'||extension==='xlsx';
  const csv=extension==='csv';
  const preview=csv?proposal?.file!==file:workbook && (!proposal || proposal.file!==file || String(proposal.sheetIndex)!==sheet.value ||
    String(proposal.headerRow)!==header.value);
  ThsSession.turn?.(preview?'reading':'uploading');
  status.textContent = preview?'Leggo il foglio…':'Caricamento in corso…';
  field('file').disabled=true;
  if (excel) excel.disabled=true;
  try {
    const session = await (ThsSession.read || ThsSession.fetch)(sessionUrl+(handoff && ThsSession.read?'?handoff='+handoff:''),{credentials:'same-origin',cache:'no-store'});
    if (!session.ok) throw new Error('SESSION');
    const { csrfToken, csrfHeader, uploadVersion, uploadStatus } = await session.json();
    if (handoff && ['IN_PROGRESS','UNKNOWN','EXPIRED','STAGED'].includes(uploadStatus)) return await checkUpload();
    if (!csrfToken || !/^X-[A-Za-z-]+$/.test(csrfHeader)) throw new Error('SESSION');
    const edits=Object.keys(names).length?{'X-Excel-Names':encodeURIComponent(JSON.stringify(names))}:{};
    if (edits['X-Excel-Names']?.length>4096) {
      status.textContent='Troppi nomi modificati insieme. Abbrevia i nomi o modifica il foglio.';
      return ThsSession.turn('file',status.textContent);
    }
    const digest = await crypto.subtle.digest('SHA-256', await file.arrayBuffer());
    const hash = 'sha256:' + Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('');
    if (csv && (preview || hash!==proposal?.hash)) {
      const url='/trusted-human/managed-files/upload?preview=1'+(handoff?'&handoff='+encodeURIComponent(handoff):'');
      const response=await readerRequest(url,{method:'POST',credentials:'same-origin',cache:'no-store',
        headers:{'Content-Type':format.mediaType,[csrfHeader]:csrfToken},body:file},'preview:'+hash);
      if (!response) return;
      const data=response.data;
      if (!data?.columns?.length) {
        status.textContent='Non riesco a leggere i nomi delle colonne. Controlla la prima riga del CSV.';
        return ThsSession.turn('file',status.textContent);
      }
      showNames(data.columns);
      proposal={file,hash};
      sendFile.textContent='Conferma e carica';
      status.textContent='La prima riga contiene solo nomi di colonne? Se contiene dati, correggi il file prima di caricarlo.';
      return ThsSession.turn('preview',status.textContent,()=>sendFile);
    }
    if (preview) return await showPreview(file,format,csrfHeader,csrfToken,edits,hash);
    const choice=csv?{'X-Confirmed-CSV':hash}:workbook?{...edits,'X-Excel-Choice':[proposal.sheetIndex,proposal.headerRow,proposal.fingerprint].join(':')}:{};
    const uploadPath = '/trusted-human/managed-files/upload' + (handoff ? '?handoff=' + encodeURIComponent(handoff) : '');
    // The Gateway removes X-OUF-* from browser requests: the name chosen by the person is not one of its headers.
    if (!handoff) direct=crypto.randomUUID();
    const options = {
      method: 'POST', credentials: 'same-origin', cache: 'no-store',
      headers: { ...choice, ...(uploadVersion?{'X-Upload-Version':uploadVersion}:{}), ...(direct?{'X-Upload-Receipt':direct}:{}), 'Content-Type': format.mediaType, 'X-File-Name': encodeURIComponent(file.name), 'X-Content-SHA256': hash, [csrfHeader]: csrfToken }, body: file,
    };
    const response=await readerRequest(uploadPath,options,'confirm:'+(handoff || 'direct')+':'+hash+':'+(proposal?.fingerprint || ''),true);
    if (!response) return;
    if (response.status === 422) {
      const problem = await response.json().catch(() => null);
      if (/^ONB_SHP_[A-Z_]+$/.test(problem?.code) && typeof problem.detail==='string') {
        transition('REJECTED');
        const reasons={
          ZIP_INVALID:'Lo ZIP è danneggiato o incompleto. Crea un nuovo archivio con i componenti originali.',
          EXPANDED_SIZE:'Lo ZIP supera i limiti di espansione. Dividi i layer in più archivi.',
          ENTRY_LIMIT:'Lo ZIP contiene più di 512 voci.',
          LAYER_LIMIT:'Lo ZIP contiene più di 64 layer.',
          OUTPUT_LIMIT:'Il GeoPackage o la sua provenienza superano i limiti di caricamento.',
          INDEX_MISMATCH:'L’indice .shx non corrisponde al file .shp.',
          RECORD_COUNT_MISMATCH:'Verifica che .shx e .dbf abbiano lo stesso numero di righe, fino a 10.000 per layer.',
          SHAPE_TYPE:'Tipo di geometria non gestito o diverso tra .shp e .shx.',
          HEADER_INVALID:'Intestazione .shp, .shx o .dbf incompleta.',
          LENGTH_INVALID:'La lunghezza di .shp o .shx non corrisponde a quella dichiarata.',
          DBF_HEADER:'Intestazione della tabella .dbf non valida.',
          DBF_FIELD:'Tipo o larghezza di un campo .dbf non gestiti.',
          DBF_LENGTH:'La lunghezza delle righe .dbf non corrisponde ai campi dichiarati.',
          DBF_COLUMN:'Nome di colonna .dbf non valido.',
          DBF_RECORD:'Riga .dbf non leggibile. Verifica anche la codifica.',
          CPG_SIZE:'Il file .cpg supera 256 byte.',
          CRS_SIZE:'Il file .prj supera 16 KiB.',
          CRS_CATALOG:'Catalogo EPSG locale non disponibile.',
          GPKG_WRITE:'Scrittura del GeoPackage non riuscita.'
        };
        status.textContent=reasons[problem.code.slice(8)] || problem.detail;
        return ThsSession.turn('file',status.textContent);
      }
      if (workbook && problem?.code?.startsWith('ONB_EXCEL_') && typeof problem.detail === 'string') {
        transition('REJECTED');
        changed();
        status.textContent=problem.detail;
        return ThsSession.turn('file');
      }
      if (problem?.limit === 'csv.counts' && typeof problem.detail === 'string') {
        if (workbook) changed();
        status.textContent = problem.detail;
        transition('REJECTED');
        ThsSession.turn?.('file');
        return;
      }
    }
    if (!response.ok) {
      if ([400,413,415,422].includes(response.status)) {
        transition('REJECTED');
        if (workbook) changed();
        status.textContent='File non accettato. Verifica il file prima di riprovare.';
        return ThsSession.turn('file');
      }
      throw new Error('HTTP_' + response.status);
    }
    const {assetId,spatialNotice}=await response.json();
    if (!/^[0-9a-f-]{36}$/.test(assetId ?? '')) throw new Error('RESPONSE');
    uploaded(assetId);
    if (spatialNotice) status.textContent+=' '+spatialNotice;
  } catch (error) {
    if (uncertain) transition('UNKNOWN');
    ThsSession.turn?.('unknown');
    status.textContent=uncertain?'Caricamento da verificare. Non inviare di nuovo il file.':'Non ho inviato il file. Verifica la sessione.';
    if (uncertain && !['HTTP_401','HTTP_403'].includes(error.message)) return checkUpload();
    if (!uncertain) ThsSession.turn?.('file');
  } finally {
    if (!completed && !uncertain) {
      field('file').disabled=false;
      if (excel) excel.disabled=false;
      if (ThsSession.limit) ThsSession.limit(sendFile,false);
      else sendFile.disabled=false;
    }
  }
});

// ZIP32, stored entries, UTF-8 names, fixed DOS date. Check sizes before allocating.
async function shapeZip(files,limit) {
  const groups=new Map(), entries=[];
  let size=22, offset=0;
  if (files.length>320) throw Error('Superato il limite di componenti.');
  for (const file of files) {
    const match=/^([^/\\:]+)\.(shp|shx|dbf|prj|cpg)$/i.exec(file.name);
    if (!match) throw Error('Seleziona solo componenti Shapefile oppure un unico ZIP.');
    const stem=match[1].toLowerCase(), ext=match[2].toLowerCase();
    if (!groups.has(stem)) groups.set(stem,new Set());
    if (groups.get(stem).has(ext)) throw Error('Componente duplicato: .'+ext);
    groups.get(stem).add(ext);
    const name=new TextEncoder().encode(file.name);
    size+=76+2*name.length+file.size;
    if (name.length>255 || size>limit) throw Error('Lo ZIP supera il limite consentito.');
    entries.push({name,file});
  }
  for (const [stem,parts] of groups) {
    const missing=['shp','shx','dbf','prj'].filter(ext=>!parts.has(ext));
    if (missing.length) throw Error('Aggiungi '+missing.map(ext=>stem+'.'+ext).join(', ')+'.');
  }
  entries.sort((a,b)=>a.file.name<b.file.name?-1:1);
  const bytes=new Uint8Array(size), view=new DataView(bytes.buffer);
  function short(n) { view.setUint16(offset,n,true); offset+=2; }
  function word(n) { view.setUint32(offset,n,true); offset+=4; }
  function append(array) { bytes.set(array,offset); offset+=array.length; }
  function fields(entry) {
    short(20); short(2048); short(0); short(0); short(33);
    word(entry.crc); word(entry.file.size); word(entry.file.size);
    short(entry.name.length); short(0);
  }
  for (const entry of entries) {
    const data=new Uint8Array(await entry.file.arrayBuffer());
    let crc=-1;
    for (const value of data) {
      crc^=value;
      for(let bit=0;bit<8;bit++) crc=(crc>>>1)^((crc&1)?0xedb88320:0);
    }
    entry.crc=~crc;
    entry.start=offset;
    word(0x04034b50); fields(entry); append(entry.name); append(data);
  }
  const directory=offset;
  for (const entry of entries) {
    word(0x02014b50); short(20); fields(entry);
    short(0); short(0); short(0); word(0); word(entry.start); append(entry.name);
  }
  const length=offset-directory;
  word(0x06054b50); short(0); short(0); short(entries.length); short(entries.length);
  word(length); word(directory); short(0);
  return new File([bytes],entries[0].file.name.slice(0,-4)+'.zip',{type:'application/zip'});
}
// End Shapefile
