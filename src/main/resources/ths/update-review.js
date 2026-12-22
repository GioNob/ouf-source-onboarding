'use strict';
const byId = id => document.getElementById(id);
const labels = {
  title:'Aggiornamento',componentRef:'Componente',installationRef:'Installazione',tenantId:'Ente',
  type:'Tipo di modifica',currentVersion:'Versione attuale',targetVersion:'Versione proposta',
  affectedDependencies:'Librerie interessate',reason:'Motivazione e conseguenze del rinvio',
  severity:'Gravità',severityReason:'Valutazione del rischio',dueAt:'Termine di trattamento',
  advisoryRefs:'Bollettini',supportEndsAt:'Fine supporto',expectedImpact:'Impatto sui servizi',
  serviceInterruption:'Interruzione prevista',compatibility:'Compatibilità',migrationSummary:'Migrazioni',
  recoveryStrategy:'Recupero automatico',sourceRepository:'Repository',pullRequest:'Proposta di modifica (PR)',
  sourceCommit:'Commit sorgente',testedCommit:'Commit verificato',ciRunRef:'Controlli CI superati',
  evidenceRefs:'Evidenze e verifiche',workflowRef:'Procedura di rilascio',deployCommit:'Commit di rilascio',
  candidateExpiresAt:'Validità del candidato',artifactId:'Artefatto',artifactSha256:'Impronta artefatto',
  currentImageId:'Immagine attiva',targetImageId:'Immagine candidata',currentManifestDigest:'Manifest attivo',
  targetManifestDigest:'Manifest candidato',baselineFingerprint:'Impronta del predecessore',
  profileFingerprint:'Impronta del profilo',proposalHash:'Impronta della proposta',
  riskRef:'Rischio',incidentRef:'Incidente',firstSeenAt:'Prima rilevazione',lastSeenAt:'Ultima rilevazione',
  observedAt:'Osservazione',scanRunRef:'Controllo',noticeId:'Avviso',revision:'Revisione',
  dedupKey:'Identificativo del problema',contract:'Contratto',state:'Stato alla pubblicazione'
};
const descriptions = {
  severity:{CRITICAL:'Critica',HIGH:'Alta',MEDIUM:'Media',LOW:'Bassa',INFO:'Informativa'},
  type:{SECURITY_PATCH:'Correzione di sicurezza',LIBRARY_UPDATE:'Aggiornamento di una libreria',
    NEW_LIBRARY:'Nuova libreria',DEPRECATION:'Dismissione annunciata',ABANDONMENT:'Manutenzione interrotta',
    PLATFORM_EOL:'Fine del supporto della piattaforma',PLATFORM_UPDATE:'Aggiornamento della piattaforma'},
  state:{DETECTED:'Rilevato',PREPARING:'In preparazione',BLOCKED:'Bloccato',READY_FOR_REVIEW:'Pronto per la revisione',
    IN_REVIEW:'In revisione',APPROVED:'Approvato',REJECTED:'Respinto',EXCEPTED:'Eccezione concessa',
    CHANGES_REQUESTED:'Modifiche richieste',EXPIRED:'Scaduto',SUPERSEDED:'Sostituito da una nuova revisione',
    DISPATCH_PENDING:'In attesa di avvio',RELEASE_RUNNING:'Rilascio in corso',RELEASE_FAILED:'Rilascio fallito',
    INSTALLED:'Installato',RECOVERED:'Versione precedente ripristinata'}
};
function display(key,value) {
  if (value == null) return value;
  if (key.endsWith('At')) return new Date(value).toLocaleString('it-IT');
  return descriptions[key]?.[value] ?? value;
}
const challenge = new URLSearchParams(location.search).get('challenge');
const path = 'api/' + encodeURIComponent(challenge);
const fields = [], selections = [];
function cell(row, tag, value) {
  const item = document.createElement(tag);
  item.textContent = Array.isArray(value) ? value.join('\n') || 'Nessuna voce' : value ?? '—';
  row.append(item);
  return item;
}
function render(card) {
  const p = card.proposal;
  byId('old').hidden = !card.previous;
  byId('operation').textContent = p.componentRef + ' · ' + p.currentVersion + ' → ' + p.targetVersion
    + ' · ' + (p.dueAt ? 'Trattamento entro ' + new Date(p.dueAt).toLocaleString('it-IT') : 'Avviso senza scadenza di trattamento');
  for (const [key,label] of Object.entries(labels)) {
    if (!(key in p) && !card.previous?.hasOwnProperty(key)) continue;
    const row = document.createElement('tr');
    const changed = card.previous && JSON.stringify(card.previous[key]) !== JSON.stringify(p[key]);
    if (changed) row.className = 'changed';
    cell(row,'th',label + (changed ? ' · modificata' : ''));
    if (card.previous) cell(row,'td',display(key,card.previous[key]));
    cell(row,'td',display(key,p[key]));
    const edit = cell(row,'td','');
    if (key in p) {
      const flag = document.createElement('input'), note = document.createElement('textarea');
      flag.type = 'checkbox';
      flag.setAttribute('aria-label','Segnala ' + label);
      note.setAttribute('aria-label','Commento per ' + label);
      note.maxLength = 2048;
      note.hidden = true;
      flag.onchange = () => { note.hidden = !flag.checked; };
      edit.append(flag,note);
      selections.push({key,flag,note});
      fields.push(flag,note);
    }
    byId('rows').append(row);
  }
  ThsSession.bind(challenge + ':' + p.proposalHash,fields.concat(byId('reason'),byId('evidence'),byId('until')));
  byId('review').hidden = false;
  byId('actions').disabled = !card.canConfirm;
  if (!card.canConfirm) byId('message').textContent = 'Sola consultazione. Per decidere serve il ruolo di conferma.';
  byId('approve').disabled = !card.dispatchEnabled;
  if (!card.dispatchEnabled) byId('approve').textContent = 'Avvio del rilascio disabilitato';
}
async function load() {
  if (!/^[a-f0-9-]{36}$/.test(challenge)) throw Error();
  const response = await ThsSession.fetch(path,{cache:'no-store'});
  if (!response.ok) throw Error();
  const {card,csrfHeader,csrfToken} = await response.json();
  if (card.state !== 'IN_REVIEW') {
    byId('status').textContent = 'Scheda conclusa. Stato registrato · ' + display('state',card.state) + '. Torna alla chat per l’esito.';
    return;
  }
  byId('status').textContent = 'Decidi entro ' + new Date(card.expiresAt).toLocaleString('it-IT');
  render(card);
  const p = card.proposal;
  const message = byId('message');
  for (const button of document.querySelectorAll('button[data-action]')) button.onclick = async () => {
    const action = button.dataset.action;
    const data = {action, expectedRevision:p.revision, proposalHash:p.proposalHash, commandKey:crypto.randomUUID()};
    const selected = selections.filter(item => item.flag.checked);
    if (action === 'CHANGES_REQUESTED') {
      if (!selected.length || selected.some(item => !item.note.value.trim())) {
        message.textContent = 'Seleziona almeno una voce e commenta ogni voce selezionata.';
        return;
      }
      data.comments = Object.fromEntries(selected.map(item => [item.key,item.note.value.trim()]));
    } else if (action === 'APPROVED' && selected.length) {
      message.textContent = 'Prima di confermare rimuovi le segnalazioni o chiedi modifiche.';
      return;
    } else if (action === 'EXCEPTED') {
      data.reason = byId('reason').value.trim();
      data.evidence = byId('evidence').value.trim();
      const until = new Date(byId('until').value);
      if (!data.reason || !data.evidence || !(until > new Date())) {
        message.textContent = 'Indica motivazione, evidenza e scadenza futura.';
        return;
      }
      data.exceptionUntil = until.toISOString();
    }
    byId('actions').disabled = true;
    try {
      const result = await ThsSession.fetch(path,{method:'POST',headers:{'Content-Type':'application/json',
        [csrfHeader]:csrfToken},body:JSON.stringify(data)});
      if (!result.ok) throw Error();
      byId('review').hidden = true;
      byId('status').textContent = 'Decisione registrata. Torna alla chat per consultare lo stato del rilascio.';
      byId('status').scrollIntoView();
    } catch {
      message.textContent = 'Esito non verificato. Ricarica la scheda per controllare lo stato prima di decidere di nuovo.';
    }
  };
}
load().catch(() => { byId('status').textContent = 'Scheda scaduta, sostituita o non accessibile. Consulta gli avvisi aggiornati.'; });
