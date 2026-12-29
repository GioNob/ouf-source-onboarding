'use strict';
(() => {
  const $ = id => document.getElementById(id);
  const id = new URLSearchParams(location.search).get('tableReviewId');
  const api = 'api/' + encodeURIComponent(id);
  const disabledCode = 'SEM_REVIEW_BATCH_DISABLED';
  const disabledMessage = 'Il lotto Semantic è disattivato. La mappatura è conservata. Chiedi all’operatore di verificare la disponibilità del servizio.';
  const dispositions = {
    PUBLISHED: 'Termine già pubblicato', CANDIDATE: 'Termine candidato', GROUP: 'Parte di un gruppo',
    NATIVE_KEY: 'Identificativo della riga', CODELIST: 'Valori da un vocabolario',
    PROPOSE: 'Nuovo termine da proporre', EXCLUDE: 'Colonna esclusa dalla mappatura', OPEN: 'Scelta aperta'
  };
  const decisions = {APPROVED: 'Approva e pubblica', REJECTED: 'Rifiuta', CHANGES_REQUESTED: 'Chiedi modifiche all’agente'};
  const outcomes = {APPROVED: 'Approvato', REJECTED: 'Rifiutato', CHANGES_REQUESTED: 'Modifiche richieste'};
  const conflictMessages = {
    TABLE_REVIEW_ALREADY_OPEN: 'Un’altra scheda di revisione è già aperta per questa analisi.',
    TABLE_REVIEW_REVISION_CONFLICT: 'La mappatura è stata aggiornata durante la revisione.',
    THS_REVIEW_STALE_CARD: 'Il contenuto del lotto Semantic è cambiato.',
    THS_TABLE_REVIEW_NOT_SUBMITTED: 'La mappatura non è più in attesa di decisioni Semantic.',
    THS_TABLE_REVIEW_SEMANTIC_NOT_OPEN: 'Il lotto Semantic è già stato deciso o non è più aperto.'
  };
  let card, csrf, semantic, decisionBytes, page = 0, cursors = [null], busy = false, reloadRequired = false;

  function add(parent, tag, value) {
    const node = document.createElement(tag);
    if (value != null) node.textContent = value;
    parent.append(node);
    return node;
  }

  function status(message, error = false) {
    $('status').textContent = message;
    $('status').classList.toggle('error', error);
  }

  function button(parent, label, action) {
    const result = add(parent, 'button', label);
    result.type = 'button';
    result.onclick = action;
    return ThsSession.command(result);
  }

  function control(parent, tag, label) {
    return add(add(parent, 'label', label), tag);
  }

  function option(select, value, label) {
    add(select, 'option', label).value = value;
  }

  function summary(value) {
    if (value == null) return '';
    if (typeof value !== 'object') return String(value);
    const text = [value.message, value.summary, value.label?.it, value.label, value.description, value.definition,
      value.semanticId, value.classRef, value.termRef, value.code].find(part => typeof part === 'string' && part);
    return text || JSON.stringify(value);
  }

  function facts(parent, label, values) {
    if (!Array.isArray(values) || !values.length) return;
    add(parent, 'strong', label);
    const list = add(parent, 'ul');
    for (const value of values) add(list, 'li', summary(value));
  }

  function detail(parent, title, value) {
    if (value == null) return;
    const disclosure = add(parent, 'details');
    add(disclosure, 'summary', title);
    add(disclosure, 'pre', JSON.stringify(value, null, 2));
  }

  function apply(action, changes) {
    if (busy || reloadRequired || !allows(action)) return;
    const body = {expectedRevision: card.revision, commandKey: crypto.randomUUID()};
    if (action === 'patch') body.changes = changes;
    if (action === 'confirm') body.mappingHash = card.mappingHash;
    return write(action, body);
  }

  function renderClass() {
    const root = $('class-content');
    root.replaceChildren();
    const rowClass = card.rowClass || {};
    const preferred = rowClass.preferred;
    if (rowClass.status === 'ABSTAIN') {
      add(root, 'p', 'Classe da scegliere').className = 'warning';
      if (preferred || rowClass.recommendedRef)
        add(root, 'p', 'Classe raccomandata · ' + summary(preferred || rowClass.recommendedRef));
    } else {
      const selected = preferred || rowClass.classRef;
      add(root, 'p', selected ? 'Classe preferita · ' + summary(selected) : 'Classe da definire.');
    }
    if (rowClass.status === 'TENTATIVE' || preferred?.status === 'TENTATIVE')
      add(root, 'p', 'Classe da verificare').className = 'warning';
    if (rowClass.reason) add(root, 'p', rowClass.reason);
    if (card.truncated) add(root, 'p', 'Dettagli della classe abbreviati dal servizio.');
    facts(root, 'Prove', [...(rowClass.evidence || []), ...(preferred?.evidence || [])]);
    facts(root, 'Lacune', [...(rowClass.gaps || []), ...(preferred?.gaps || [])]);
    const alternatives = rowClass.alternatives || [];
    for (const alternative of alternatives) {
      const entry = add(root, 'details');
      add(entry, 'summary', 'Alternativa · ' + summary(alternative));
      if (alternative.definition) add(entry, 'p', summary(alternative.definition));
      facts(entry, 'Prove', alternative.evidence);
      facts(entry, 'Lacune', alternative.gaps);
    }
    const choices = new Map(alternatives.filter(candidate => candidate.classRef)
      .map(candidate => [candidate.classRef, summary(candidate)]));
    if (rowClass.status === 'ABSTAIN' && rowClass.recommendedRef) {
      const ref = rowClass.recommendedRef;
      const label = preferred?.classRef === ref ? summary(preferred) : choices.get(ref) || ref;
      choices.set(ref, label + ' (raccomandata)');
    }
    if (!allows('patch') || !choices.size) return;
    const select = control(root, 'select', 'Classe alternativa');
    option(select, '', 'Scegli una classe');
    for (const [ref, label] of choices) option(select, ref, label);
    const save = button(root, 'Cambia classe', () => apply('patch', [{action: 'SELECT_ROW_CLASS', classRef: select.value}]));
    select.onchange = () => { ThsSession.limit(save,!select.value); };
    select.onchange();
    ThsSession.bind(id + ':' + card.revision + ':class', [select]);
  }

  function renderGroup(parent, group) {
    add(parent, 'p', 'Gruppo · ' + group.groupRef + ' (' + group.kind + ')');
    facts(parent, 'Colonne e ruoli del gruppo', group.members.map(member =>
      `Colonna ${member.ordinal + 1} · ${member.role}` + (member.reader ? ' · ' + member.reader : '')));
    facts(parent, 'Prove del gruppo', group.evidence);
  }

  function renderColumn(item) {
    const row = add($('columns'), 'tr'), proposed = item.disposition;
    const col = add(row, 'th', item.name);
    col.scope = 'row';
    add(col, 'small', item.dataType);
    facts(col, 'Esempi ammessi', item.examples?.map(value => value === null ? 'Valore nullo' : JSON.stringify(value)));
    const use = add(row, 'td');
    add(use, 'strong', dispositions[proposed.kind] || proposed.kind);
    const selected = proposed.preferred || proposed.publicationRef || proposed.proposal ||
      proposed.groupRef || proposed.keyRef || proposed.codelistRef;
    if (selected) add(use, 'p', summary(selected));
    const grouped = proposed.kind === 'GROUP';
    const group = proposed.group || proposed.preferred?.group;
    if (grouped && proposed.role) add(use, 'p', 'Ruolo nel gruppo · ' + proposed.role);
    if (group) renderGroup(use, group);
    const target = group || proposed.preferred || proposed;
    if (target.subjectRef) add(use, 'p', 'Oggetto descritto · ' + summary(target.subjectRef));
    if (Array.isArray(target.path) && target.path.length) add(use, 'p', 'Percorso · ' + target.path.map(summary).join(' → '));
    if (target.transform?.id) add(use, 'p', 'Trasformazione · ' + target.transform.id +
      (target.transform.version ? ' · versione ' + target.transform.version : ''));
    if (proposed.kind === 'CODELIST' && proposed.unmatched != null)
      add(use, 'p', `Valori associati ${proposed.matched ?? '—'}, scoperti ${proposed.unmatched}, ambigui ${proposed.ambiguous ?? '—'}.`);
    const reason = proposed.reason || item.reason || proposed.question || proposed.reasonCode || item.reasonCode;
    if (reason) add(use, 'p', summary(reason));
    if (Array.isArray(proposed.targetOrdinals) && proposed.targetOrdinals.length)
      add(use, 'p', 'Colonne di destinazione · ' + proposed.targetOrdinals.map(ordinal => ordinal + 1).join(', '));
    detail(use, 'Dettagli della mappatura', proposed);

    const evidence = add(row, 'td');
    const gaps = [...(item.gaps || []), ...(proposed.gaps || []), ...(proposed.preferred?.gaps || [])];
    const verdict = proposed.preferred?.verdict;
    if (proposed.kind === 'OPEN' || gaps.length || item.uncertain || proposed.uncertain ||
        (verdict && verdict !== 'FIT') || proposed.ambiguous > 0)
      add(evidence, 'strong', 'Voce da verificare').className = 'warning';
    if (item.truncated) add(evidence, 'p', 'Dettagli abbreviati dal servizio.');
    facts(evidence, 'Prove', [...(item.evidence || []), ...(proposed.evidence || []),
      ...(proposed.preferred?.evidence || []), ...(item.evidenceRefs || [])]);
    facts(evidence, 'Lacune', gaps);
    const alternatives = proposed.alternatives || [];
    for (const alternative of alternatives) {
      const entry = add(evidence, 'details');
      add(entry, 'summary', 'Alternativa · ' + summary(alternative));
      facts(entry, 'Prove', alternative.evidence);
      facts(entry, 'Lacune', alternative.gaps);
      if (alternative.verdict) add(entry, 'p', alternative.verdict);
      if (alternative.group) renderGroup(entry, alternative.group);
    }
    const edit = add(row, 'td');
    if (!allows('patch')) return;
    const patch = (action, other = {}) => apply('patch', [{ordinal: item.ordinal, action, ...other}]);
    const fields = [];
    const fits = candidate => candidate?.assessRef && candidate.verdict === 'FIT';
    const preferred = proposed.preferred;
    if (!grouped && preferred?.group && fits(preferred))
      button(edit, 'Applica il gruppo proposto', () => patch('SELECT_ALTERNATIVE', {assessRef: preferred.assessRef}));
    const alternativesFit = grouped ? [] : alternatives.filter(fits);
    if (alternativesFit.length) {
      const select = control(edit, 'select', 'Termine alternativo');
      option(select, '', 'Scegli un termine');
      for (const candidate of alternativesFit) option(select, candidate.assessRef,
        summary(candidate) + (candidate.group ? ' · gruppo ' + candidate.group.groupRef : ''));
      const save = button(edit, 'Applica l’alternativa', () => patch('SELECT_ALTERNATIVE', {assessRef: select.value}));
      select.onchange = () => { ThsSession.limit(save,!select.value); };
      select.onchange();
      fields.push(select);
    }
    const reasonField = control(edit, 'input', 'Motivo o modifica da chiedere');
    reasonField.maxLength = 500;
    if (proposed.kind !== 'OPEN') button(edit, grouped ? 'Riapri il gruppo' : 'Riapri la voce', () => patch('REOPEN'));
    const exclude = grouped ? null : button(edit, 'Escludi la colonna',
      () => patch('EXCLUDE', {reason: reasonField.value.trim()}));
    const changes = button(edit, grouped ? 'Chiedi modifiche al gruppo' : 'Chiedi modifiche all’agente',
      () => patch('REOPEN', {reason: reasonField.value.trim()}));
    reasonField.oninput = () => {
      ThsSession.limit(changes,!reasonField.value.trim());
      if (exclude) ThsSession.limit(exclude,ThsSession.limited(changes));
    };
    reasonField.oninput();
    ThsSession.bind(id + ':' + card.revision + ':column:' + item.ordinal, [...fields, reasonField]);
  }

  function receipt(parent, item) {
    add(parent, 'strong', outcomes[item.decision] || item.decision);
    add(parent, 'small', 'Ricevuta · revisione ' + (item.revision_id || item.revisionId));
    if (item.lifecycleStatus) add(parent, 'small', 'Stato · ' + item.lifecycleStatus);
    if (item.publicationSetId || item.publication?.publicationSetId)
      add(parent, 'small', 'Insieme di pubblicazione · ' + (item.publicationSetId || item.publication.publicationSetId));
    if (item.comment) add(parent, 'p', item.comment);
  }

  function renderSemantic(error) {
    const section = $('semantic'), root = $('semantic-content');
    root.replaceChildren();
    section.hidden = card.semanticReviewRequired !== true;
    if (section.hidden) return;
    if (error) {
      add(root, 'p', error.message).className = 'warning';
      return;
    }
    const batch = semantic?.card;
    if (!batch) {
      add(root, 'p', 'Le revisioni Semantic necessarie saranno visibili qui quando il lotto sarà disponibile.');
      return;
    }
    const current = () => card.phase === 'SUBMITTED' && batch.status === 'OPEN' &&
      semantic.state === 'UNDER_REVIEW' && semantic.allowedActions?.includes('WAIT_HUMAN_DECISION') && Date.parse(batch.expires_at) > Date.now();
    const editable = current();
    if (editable) add(root, 'p', 'Scegli una decisione per ogni termine. I termini approvati vengono pubblicati al momento dell’invio. Per chiedere modifiche, usa almeno 10 caratteri non spaziali nel commento.');
    else if (batch.status !== 'DECIDED') add(root, 'p', 'Stato del lotto · ' + batch.status + '. Le decisioni non sono disponibili.');
    const region = add(root, 'div');
    region.className = 'table-scroll';
    region.tabIndex = 0;
    region.setAttribute('role', 'region');
    region.setAttribute('aria-label', 'Termini da esaminare');
    const table = add(region, 'table');
    add(table, 'caption', 'Decisione e ricevuta per ciascun termine');
    const header = add(add(table, 'thead'), 'tr');
    for (const name of ['Termine e contenuto', 'Prove e dipendenze', 'Decisione e commento'])
      add(header, 'th', name).scope = 'col';
    const rows = add(table, 'tbody'), forms = [];
    for (const item of batch.items) {
      const row = add(rows, 'tr'), term = add(row, 'th', item.label_json?.it || item.local_name || item.semantic_id);
      term.scope = 'row';
      add(term, 'small', [item.artifact_type, item.semantic_version, item.semantic_id].filter(Boolean).join(' · '));
      if (item.description_json?.it) add(term, 'p', item.description_json.it);
      detail(term, 'Contenuto della revisione', item);
      const evidence = add(row, 'td');
      facts(evidence, 'Avvisi', item.validationFindings);
      facts(evidence, 'Dipendenze da approvare', item.dependsOnPositions);
      facts(evidence, 'Dipendenze esterne', item.externalDependencies);
      const result = add(row, 'td');
      if (item.decision) receipt(result, item);
      else if (!editable) add(result, 'p', item.lifecycleStatus || 'In attesa di decisione');
      if (!editable) continue;
      const select = control(result, 'select', 'Decisione per la voce ' + item.position);
      option(select, '', 'Scegli una decisione');
      for (const [value, label] of Object.entries(decisions)) option(select, value, label);
      const comment = control(result, 'textarea', 'Commento per la voce ' + item.position);
      comment.rows = 2;
      forms.push({item, select, comment});
    }
    if (!editable) return;
    const guidance = add(root, 'p');
    const save = button(root, 'Invia le decisioni Semantic', () => {
      const request = selection();
      if (request) write('semantic/decision', request);
    });
    function selection() {
      const selected = new Map(forms.map(({item, select}) => [item.position, select.value]));
      let problem = '';
      let commentBytes = 0;
      const items = forms.map(({item, select, comment}) => {
        const note = comment.value.trim();
        if (select.value === 'APPROVED' && item.dependsOnPositions?.some(position => selected.get(position) !== 'APPROVED'))
          problem ||= 'Per approvare una voce, approva anche tutte le sue dipendenze nel lotto.';
        if ([...note].length > 500 || /\p{Cc}/u.test(note))
          problem ||= 'Usa al massimo 500 caratteri per commento, senza caratteri di controllo.';
        if (select.value === 'CHANGES_REQUESTED' && [...note.replace(/\s/gu, '')].length < 10)
          problem ||= 'Descrivi le modifiche richieste con almeno 10 caratteri non spaziali.';
        commentBytes += new Blob([note]).size;
        const result = {position: item.position, revisionId: item.revision_id, decision: select.value};
        return note ? {...result, comment: note} : result;
      });
      const request = {expectedContentHash: batch.target_content_hash, items};
      const decisionLimit = decisionBytes;
      if (commentBytes > 32 * 1024 || new Blob([JSON.stringify(request)]).size > decisionLimit)
        problem ||= 'Riduci i commenti. La decisione supera il limite del lotto.';
      guidance.textContent = problem;
      ThsSession.limit(save,!!problem || !current() || items.some(item => !item.decision));
      return save.disabled ? null : request;
    }
    for (const {select, comment} of forms) select.onchange = comment.oninput = selection;
    selection();
    ThsSession.bind(id + ':' + batch.challenge_id + ':' + batch.target_content_hash,
      forms.flatMap(({select, comment}) => [select, comment]));
  }

  function allows(action) {
    return card.allowedActions?.includes(action) === true;
  }

  function renderMapping() {
    const batch = semantic?.card;
    const published = batch?.status === 'DECIDED' && batch.items.every(item =>
      item.decision === 'APPROVED' && (item.publicationSetId || item.publication?.publicationSetId));
    const canConfirm = allows('confirm') && !!card.mappingHash && (card.semanticReviewRequired === false || published);
    $('submit').hidden = !allows('submit');
    ThsSession.limit($('submit'),$('submit').hidden);
    $('confirm').hidden = !allows('confirm');
    ThsSession.limit($('confirm'),!canConfirm);
    const phase = {
      DRAFT: 'Bozza da rivedere. La sottomissione fissa la selezione.',
      SUBMITTED: 'Selezione fissata. La conferma è disponibile quando le eventuali revisioni Semantic sono pubblicate.',
      CONFIRMED: 'Mappatura confermata. Torna nella conversazione OUF per proseguire.'
    };
    let message = phase[card.phase] || 'Stato della mappatura · ' + card.phase;
    if (card.semanticReviewRequired === true && (card.code === disabledCode || card.next?.reasonCode === disabledCode))
      message = disabledMessage;
    else if (batch?.status === 'DECIDED' && !published)
      message = 'Il lotto contiene modifiche richieste o rifiuti. Controlla gli esiti e torna dall’agente per una nuova proposta.';
    else if (card.next?.action === 'POLL')
      message += ' Il servizio sta preparando la scheda. La pagina si aggiornerà da sola.';
    else if (card.next?.action === 'BLOCKED' && card.next.reasonCode)
      message += ' Avanzamento sospeso · ' + card.next.reasonCode + '.';
    $('mapping-state').textContent = message;
  }

  async function request(url, options) {
    const response = await (options?.method ? ThsSession.fetch : ThsSession.read)(url, {credentials: 'same-origin', cache: 'no-store', ...options});
    if ([401,403].includes(response.status)) {
      card=semantic=csrf=null;
      $('view').hidden=true;
      for (const id of ['class-content','columns','semantic-content','receipt','page-label']) $(id).replaceChildren();
    }
    const data = await response.json().catch(() => null);
    if (response.ok && data) return data;
    if (response.ok) throw new Error('Risposta incompleta.');
    const code = data?.code || data?.detail;
    let message = conflictMessages[code] || 'Operazione non completata (HTTP ' + response.status + ').';
    if (code === disabledCode) message = disabledMessage;
    else if (!conflictMessages[code] && [409, 412].includes(response.status))
      message = 'La revisione è cambiata o è già aperta in un’altra scheda.';
    else if ([401, 403].includes(response.status)) message = 'Accesso alla scheda o all’azione negato.';
    const retryAfter = response.headers.get('Retry-After');
    if (retryAfter) message += ' Tempo di attesa indicato dal servizio · ' + retryAfter + '.';
    throw Object.assign(new Error(message), {code, httpStatus: response.status, retryAfter,
      permanent:data?.retryable===false || response.headers.get('X-OUF-Startup')==='invalid'});
  }

  async function load(index, options, refreshSemantic = index === 0, skipped = 0) {
    const forward=index>=page || index===0;
    const cursor = cursors[index];
    const payload = await request(api + (cursor ? '?cursor=' + encodeURIComponent(cursor) : ''), options);
    const fresh = payload.card;
    if (!Number.isSafeInteger(fresh.revision)) throw new Error('Il numero di revisione della scheda non è valido.');
    if (index && fresh.revision !== card.revision) {
      const message = 'La mappatura è stata aggiornata. Scheda riletta dalla prima pagina.';
      await load(0);
      status(message, true);
      return;
    }
    refreshSemantic ||= card?.semanticReviewRequired !== fresh.semanticReviewRequired;
    card = fresh;
    csrf = {[payload.csrfHeader]: payload.csrfToken};
    page = index;
    cursors.length = page + 1;
    if (fresh.nextCursor && !cursors.includes(fresh.nextCursor)) cursors.push(fresh.nextCursor);
    else if (fresh.nextCursor) throw new Error('Il cursore della scheda non avanza.');
    if (forward && !fresh.items.length && fresh.nextCursor && skipped<8) {
      status('Pagina vuota. Continuo a cercare colonne visibili…');
      return load(index+1,options,refreshSemantic,skipped+1);
    }
    $('previous').disabled = !page;
    $('next').disabled = !fresh.nextCursor;
    const total = Number.isSafeInteger(card.counts?.total) ? ` · ${card.counts.total} colonne nella tabella` : '';
    $('page-label').textContent = 'Pagina '+(page+1)+' · '+card.items.length+' colonne'+total
      + (skipped ? ' · Lettura continuata dopo una pagina vuota.' : '')
      + (!card.items.length && fresh.nextCursor ? '. Nessuna colonna visibile qui. Continua con la pagina successiva.' : '');
    $('columns').replaceChildren();
    renderClass();
    for (const item of card.items) renderColumn(item);
    let error;
    if (refreshSemantic) {
      semantic = null;
      if (card.semanticReviewRequired === true) {
        try {
          const result = await request(api + '/semantic');
          if (result.tableRevision !== card.revision) throw new Error('La mappatura è cambiata. Aggiorna la scheda.');
          semantic = result.semantic;
          decisionBytes = result.decisionBytes;
        } catch (failure) { if ([401,403].includes(failure.httpStatus)) throw failure; error = failure; }
      }
      renderSemantic(error);
      if (semantic?.card?.status === 'DECIDED' || card.semanticReviewRequired === false) $('receipt').hidden = true;
    }
    renderMapping();
    $('view').hidden = false;
    const action=[$('confirm'),$('submit')].find(field=>!field.hidden && !ThsSession.limited(field));
    const waiting=error ? error.code==='SEM_REVIEW_BATCH_CHANGED' :
      card.next?.action==='POLL' || (card.phase==='SUBMITTED' && !action &&
        card.next?.action!=='BLOCKED' && ['NONE','COLLECTING'].includes(semantic?.state));
    follow(waiting,'Il servizio sta preparando la mappatura.');
    if (waiting) { reloadRequired=false; return; }
    if (card.phase==='CONFIRMED') ThsSession.turn('approved');
    else if (semantic?.card?.status==='OPEN' && $('semantic-content').querySelector('select'))
      ThsSession.turn('terms','Decidi per ogni voce, poi premi «Invia le decisioni Semantic».',
        ()=>[...$('semantic-content').querySelectorAll('select')].find(field=>!field.value) || $('semantic-content').querySelector('button'));
    else if (action) ThsSession.turn('mapping','Controlla la mappatura, poi premi «'+action.textContent+'».',action);
    else {
      const field=$('view').querySelector('select:not([disabled]),input:not([disabled])');
      const save=field?.closest('section,tr,fieldset')?.querySelector('button');
      if (field && save) ThsSession.turn('mapping','Completa le scelte, poi premi «'+save.textContent+'».',field);
      else ThsSession.turn('unknown');
    }
    reloadRequired = false;
    status('Revisione della mappatura · ' + card.revision + '.');
  }

  const follow=ThsSession.observe(id);
  async function run(task,writing=false) {
    if (busy) return;
    ThsSession.turn(writing?'saving':'reading');
    busy = true;
    status('Aggiornamento della scheda in corso…');
    try { await task(); }
    catch (error) {
      if ([401,403,404].includes(error.httpStatus)) {
        $('view').hidden=true;
        $('page-label').textContent='';
        for (const id of ['columns','class-content','semantic-content']) $(id).replaceChildren();
        cursors=[null];
        page=0;
        card=semantic=null;
      }
      reloadRequired = true;
      ThsSession.turn('unknown');
      status(error.message, true);
    }
    finally { busy = false; ThsSession.idle(); $('view').disabled = reloadRequired; }
  }

  function read(index, refreshSemantic) {
    return run(async () => {
      try { await load(index, undefined, refreshSemantic); }
      catch (error) {
        if (!index || ![409, 410, 412].includes(error.httpStatus) || error.retryAfter) throw error;
        await load(0);
        status('La pagina non è più attuale. Scheda riletta dalla prima pagina.', true);
      }
    });
  }

  function write(action, body) {
    if (busy || reloadRequired) return;
    return run(async () => {
      $('receipt').hidden = true;
      let result;
      try {
        result = await request(api + '/' + action, {
          method: 'POST', headers: {'Content-Type': 'application/json', ...csrf}, body: JSON.stringify(body)
        });
      } catch (error) {
        if (error.code === disabledCode) throw error;
        const conflict = [409, 412].includes(error.httpStatus);
        const ambiguous = !error.permanent && (!error.httpStatus || ThsSession.temporary(error.httpStatus));
        if (!conflict && !ambiguous) throw error;
        const message = ambiguous ? 'Esito non confermato. Controlla la scheda aggiornata prima di decidere ancora.' : error.message;
        status(message);
        try { await load(0, {afterWrite:true, reconcileAfter:error.retryAfter || undefined}); }
        catch { throw new Error(message + ' Aggiorna la scheda per verificare lo stato.'); }
        status(message + ' Scheda riletta.', true);
        return;
      }
      if (action === 'semantic/decision' && result.items?.length) {
        const section = $('receipt');
        section.replaceChildren();
        add(section, 'h2', 'Ricevute appena registrate');
        const list = add(section, 'ol');
        for (const item of result.items) {
          const row = add(list, 'li', 'Voce ' + item.position + ' · ');
          receipt(row, item);
        }
        section.hidden = false;
      }
      try { await load(0, {afterWrite:true}); }
      catch { throw new Error('Il servizio ha ricevuto la decisione. Aggiorna la scheda per verificarne lo stato.'); }
      const rejected = result.outcomes?.filter(item => item.status === 'REJECTED') || [];
      if (action === 'patch' && rejected.length) {
        const details = rejected.map(item => `Colonna ${item.ordinal + 1} · ${item.reasonCode}`).join(', ');
        status('Modifiche respinte dal servizio. ' + details + '. Scheda riletta.', true);
      } else {
        status(action === 'semantic/decision' ? 'Decisioni Semantic registrate.' : 'Mappatura aggiornata.');
      }
    },true);
  }

  ThsSession.monitor(()=>read(page, true),{busy:()=>busy});
  $('refresh').onclick = () => read(0);
  $('previous').onclick = () => read(page - 1);
  $('next').onclick = () => read(page + 1);
  $('submit').onclick = () => apply('submit');
  $('confirm').onclick = () => apply('confirm');
  if (id && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(id)) read(0);
  else {
    $('refresh').disabled = true;
    ThsSession.turn('unknown');
    status('Riapri il collegamento alla revisione dalla conversazione OUF.', true);
  }
})();
