'use strict';
(() => {
  const byId = id => document.getElementById(id);
  const practice = new URLSearchParams(location.search).get('practice');
  const more = byId('more'), rows = byId('rows'), head = byId('head');
  // Rows may already be gone while visibility still carries the withdrawal receipt.
  const rowScope={id:'rows',optional:true,roots:[],contents:[rows,head],fields:[]};
  const messages = {
    400: 'La richiesta non è valida. Riapri il collegamento della pratica.',
    401: 'Sessione scaduta. Accedi di nuovo.',
    403: 'Non hai il permesso di leggere questi dati.',
    404: 'Nessun dato leggibile per questa pratica.',
    409: 'I dati sono stati sostituiti nel frattempo. Riapri la pratica per vedere quelli aggiornati.',
    422: 'Questa riga è troppo grande per la pagina. Riprovare non serve. I dati restano pubblicati.',
    503: 'Il servizio non è disponibile. Riprova più tardi.'
  };
  // A continuation proves progress, even after filtering. Bound work per gesture.
  const visited=new Set(), maxSkips=8;
  let cursor, identity, verified, loading=false, linkedPage=false, withdrawn=false;
  function child(parent, tag, text) {
    const node=document.createElement(tag);
    if (text!==undefined) node.textContent=text;
    parent.append(node);
    return node;
  }
  // A cell carries names only for the values recognised in an official vocabulary.
  function showValue(node, cell) {
    if (!cell?.names) {
      node.textContent = Array.isArray(cell) ? cell.join('\n') : cell ?? '';
      return;
    }
    const names = new Map(cell.names.map(name => [name[0], name]));
    for (const value of [].concat(cell.value)) {
      const name = names.get(value);
      if (!name) {
        child(node, 'div', value);
        continue;
      }
      const line = child(node, 'div');
      const label = child(line, 'span', name[1]);
      if (name[2]) label.lang = name[2];
      child(line, 'small', 'Riferimento: ' + value);
    }
  }
  function showObjects(list,objects,headings) {
    let first;
    for (const properties of objects) {
      const item=child(list,'li');
      first??=item;
      const fields=child(item,'dl');
      for (const [label,value] of properties) {
        child(fields,'dt',headings?headings[label]:label);
        showValue(child(fields,'dd'),value);
      }
    }
    return first;
  }
  function waitUntil(response) {
    const after=response.headers?.get('Retry-After');
    if (!after) return 0;
    return /^\d+$/.test(after)?Date.now()+1000*Number(after):Date.parse(after)||0;
  }
  let revision=0;
  const continuations=new Set();
  // Reattach a paused continuation only when a fresh grid proves the same cursor.
  const pausedGroups=new Map();
  function release(advance) {
    loading=false;
    if (!advance) ThsSession.idle();
  }
  function continuation(run,delay,minimum) {
    const job=ThsSession.resumption(()=>{
      continuations.delete(job);
      return run();
    },{busy:()=>loading});
    continuations.add(job);
    job.schedule(Date.now()+delay,minimum);
    return job;
  }
  function showGroup(cell,group,row,headings) {
    const title=child(cell,'h3',group.title);
    const list=child(cell,'ol');
    showObjects(list,group.objects,headings);
    if (!group.nextCursor) return;
    const button=child(cell,'button','Mostra altri');
    button.type='button';
    button.setAttribute('aria-label','Mostra altri elementi di '+group.title+' per la riga '+row);
    const seen=new Set([group.nextCursor]);
    const view=revision;
    let next=group.nextCursor, failures=0, retryGroup, after=0;
    const key=()=>JSON.stringify([identity,group.path,next]);
    const paused=pausedGroups.get(key());
    if (paused) {
      ({after,failures}=paused);
      retryGroup=continuation(()=>loadGroup(paused.skipped),paused.due-Date.now(),after);
    }
    button.onclick=()=>loadGroup(0);
    async function loadGroup(skipped) {
      if (view!==revision || loading || !next || withdrawn || Date.now()<after) return;
      retryGroup?.cancel();
      continuations.delete(retryGroup);
      loading=button.disabled=true;
      const status=byId('status');
      let failed=false,advance=false;
      status.textContent='Caricamento degli elementi collegati…';
      try {
        const query=new URLSearchParams({practice,groupCursor:next});
        const response=await ThsSession.fetch('api/rows?'+query,{accessScope:rowScope,cache:'no-store',redirect:'error'});
        if (view!==revision) return;
        if (response.status===422) {
          pausedGroups.delete(key());
          status.textContent='Un elemento è troppo grande per la pagina. I dati restano pubblicati.';
          next=null;
          button.hidden=true;
          title.tabIndex=-1;
          title.focus();
          return;
        }
        if (!response.ok) {
          if (ThsSession.temporary(response.status)) {
            after=waitUntil(response);
            throw new Error();
          }
          return stop(response.status);
        }
        const data=await response.json();
        if (view!==revision) return;
        if (withdrawn || data.identity!==identity || data.group?.path!==group.path ||
            !Array.isArray(data.group.objects) || seen.has(data.group.nextCursor))
          return stop(409);
        const first=showObjects(list,data.group.objects,data.headings);
        pausedGroups.delete(key());
        failures=0;
        next=data.group.nextCursor;
        button.hidden=!next;
        if (next) seen.add(next);
        if (!first) {
          advance=next && skipped<maxSkips;
          status.textContent=next ? 'Nessun elemento visibile in questa pagina. Continua con Mostra altri.'
            : 'Fine degli elementi collegati per la riga '+row+'.';
          if (!next) { title.tabIndex=-1; title.focus(); }
        } else {
          first.tabIndex=-1;
          first.focus();
          status.textContent=(skipped?'Lettura continuata dopo una pagina vuota. ':'')+'Altri elementi caricati per la riga '+row+'.';
        }
      } catch (error) {
        if (view!==revision || ThsSession.denied) return;
        failed=true;
        status.textContent='Gruppo incompleto. Caricamento in pausa. Riprovo automaticamente.';
        const delay=ThsSession.backoff(failures++);
        pausedGroups.set(key(),{after,failures,skipped,due:Date.now()+delay});
        retryGroup=continuation(()=>loadGroup(skipped),delay,after);
      } finally {
        if (view===revision) {
          button.disabled=false;
          if (failed) button.focus();
          release(advance);
        }
      }
      if (advance) return loadGroup(skipped+1);
    }
  }
  // Public columns that are not here, with the reason known since the approval. A missing permission is another matter.
  function linksText(outside) {
    if (!outside) return 'Per vedere alcuni collegamenti con le righe serve un permesso specifico.';
    const names=(list,more)=>more ? list.join(', ')+(more>1 ? ' e altre '+more : ' e un’altra') :
      list.length>1 ? list.slice(0,-1).join(', ')+' e '+list.at(-1) : list.join('');
    const sentences=outside.causes.map(cause=>{
      const one=cause.columns.length===1 && !cause.columnsMore, single=cause.missing.length===1 && !cause.missingMore;
      const why=[cause.missing.length && names(cause.missing,cause.missingMore)+(single?' è riservata':' sono riservate'),
        cause.local && 'nessuna colonna che descrive la riga è pubblica'].filter(Boolean).join(' e ');
      return names(cause.columns,cause.columnsMore)+(one?' è pubblica':' sono pubbliche')+', ma qui non si '+(one?'vede: ':'vedono: ')+
        ({UNLINKED:'non si '+(one?'può':'possono')+' collegare alla riga.',
          APPROVED:'il collegamento con la riga è riservato.'}[cause.reason] ||
          'il collegamento con la riga resta riservato perché '+why+'.');
    });
    if (outside.more) sentences.push('Lo stesso vale per altre colonne pubbliche.');
    if (outside.permission) sentences.push('Per vedere altri collegamenti con le righe può servire un permesso specifico.');
    return sentences.join(' ');
  }
  let keys;
  function heading(th, data, i) {
    th.textContent = data.columns[i];
    const description = data.descriptions?.[i];
    if (description) {
      th.title = description;
      th.setAttribute('aria-description', description);
    }
  }
  let rowRetry, rowFailures=0, resumeAt=0;
  ThsSession.monitor(()=>{ if (practice && !withdrawn) return load(); },{
    independent:true, suspend:stop
  });
  function retry(skipped=0) {
    if (withdrawn || ThsSession.denied) return stop();
    ThsSession.publication('rows','retry');
    rowRetry=continuation(()=>load(skipped),ThsSession.backoff(rowFailures++),resumeAt);
    byId('status').textContent = 'Caricamento in pausa. La pagina riprova da sola.';
    more.textContent = 'Riprova';
    more.hidden = false;
  }
  function stop(status) {
    revision++;
    if (status || withdrawn) pausedGroups.clear();
    for (const job of continuations) job.cancel();
    continuations.clear();
    loading=more.disabled=false;
    cursor=identity=verified=keys=undefined;
    linkedPage=false;
    visited.clear();
    byId('held').hidden=true;
    byId('held').replaceChildren();
    byId('linked').textContent = '';
    byId('held').textContent = '';
    rows.replaceChildren();
    head.replaceChildren();
    byId('grid').hidden = more.hidden = true;
    ThsSession.publication('rows',withdrawn || visibility?.dataset?.enabled==='true'?null:'unknown');
    byId('title').textContent = 'I tuoi dati pubblicati';
    byId('status').textContent = withdrawn ? '' : messages[status] || messages[503];
  }
  async function load(skipped=0) {
    let advance=false;
    const view=revision;
    if (more.disabled || loading || withdrawn) return;
    if (Date.now()<resumeAt) {
      if (!continuations.has(rowRetry)) rowRetry=continuation(()=>load(skipped),0,resumeAt);
      return;
    }
    rowRetry?.cancel();
    continuations.delete(rowRetry);
    loading=more.disabled=true;
    ThsSession.publication('rows','loading');
    byId('status').textContent = skipped ? 'Pagina vuota. Continuo a cercare righe visibili…' : 'Caricamento in corso…';
    try {
      const query = new URLSearchParams({practice});
      if (cursor) query.set('cursor', cursor);
      if (cursor && linkedPage) query.set('version','2');
      const response = await ThsSession.fetch('api/rows?' + query, {accessScope:rowScope,cache:'no-store', redirect:'error'});
      if (view!==revision) return;
      if (response.status === 422) {
        more.hidden = true;
        cursor = undefined;
        ThsSession.publication('rows','published');
        byId('status').textContent = messages[422];
        return;
      }
      if (!response.ok) {
        if (ThsSession.temporary(response.status)) {
          resumeAt=waitUntil(response);
          return retry(skipped);
        }
        return stop(response.status);
      }
      const data = await response.json();
      if (view!==revision) return;
      if (withdrawn) return stop(); // The answer left before the withdrawal.
      if (data.nextCursor && visited.has(data.nextCursor)) return stop(409);
      if (!data.nextCursor && !rows.children.length && !data.rows.length && !data.count) return stop(404);
      if (!data.groups && !data.columns.length && data.rows.length) return stop(404);
      if (cursor && linkedPage!==!!data.groups) return stop(409);
      if (!data.identity || data.verified.length !== data.columns.length) return retry();
      if (cursor && identity !== data.identity) return stop(409);
      if (!cursor) {
        identity = data.identity;
        linkedPage=!!data.groups;
        keys=data.keys?.slice();
        verified = [...data.verified];
        byId('title').textContent = 'I tuoi dati pubblicati · ' + data.name;
        byId('linked').textContent = linkedPage ? (data.linksRestricted ?
          linksText(data.outside) : '') :
          (data.linkedColumns || []).map(field =>
          field + ' è pubblica, ma appartiene a un elemento collegato alla riga. Qui non è ancora mostrata.'
        ).join(' ');
        if (data.heldRows) {
          const held=byId('held');
          held.textContent=data.heldRows===1 ? 'Una riga del file è ferma in quarantena e qui non compare. ' :
            data.heldRows.toLocaleString('it-IT')+' righe del file sono ferme in quarantena e qui non compaiono. ';
          child(held,'a',data.heldRows===1 ? 'Leggi il motivo nella scheda' : 'Leggi i motivi nella scheda')
            .href='../onboarding/?'+new URLSearchParams({practice});
          held.hidden=false;
        }
        for (const i of data.columns.keys()) {
          const th = document.createElement('th');
          th.scope = 'col';
          heading(th, data, i);
          head.append(th);
        }
        if (linkedPage) child(head,'th','Elementi collegati').scope='col';
      } else {
        // Only columns actually returned by UDP have a heading. Align sparse pages by key.
        data.columns.forEach((label, i) => {
          if (keys && !keys.includes(data.keys[i])) {
            keys.push(data.keys[i]);
            verified.push(false);
            const th=document.createElement('th');
            th.scope='col';
            heading(th,data,i);
            head.insertBefore(th,head.lastElementChild);
            for (const tr of rows.children) tr.insertBefore(document.createElement('td'),tr.lastElementChild);
          }
          const column=keys?keys.indexOf(data.keys[i]):i;
          if (!verified[column] && data.verified[i]) {
            heading(head.children[column], data, i);
            verified[column] = true;
          }
        });
      }
      if (linkedPage && (rows.children.length+data.rows.length>data.count ||
          data.groups.length!==data.rows.length)) return stop(409);
      const order=keys?.map(key=>data.keys.indexOf(key));
      for (const [index,row] of data.rows.entries()) {
        const tr = document.createElement('tr');
        for (const value of order?order.map(i=>row[i]):row) {
          const td = document.createElement('td');
          showValue(td, value);
          tr.append(td);
        }
        if (linkedPage) {
          const cell=child(tr,'td');
          const groups=data.groups[index];
          if (!groups.length) cell.textContent='—';
          for (const group of groups) showGroup(cell,group,rows.children.length+1,data.headings);
        }
        rows.append(tr);
      }
      rowFailures=0;
      ThsSession.publication('rows','published');
      cursor = data.nextCursor;
      if (cursor) visited.add(cursor);
      byId('grid').hidden = false;
      more.textContent = 'Mostra altre righe';
      more.hidden = !cursor;
      const shown=rows.children.length;
      advance=!data.rows.length && cursor && skipped<maxSkips;
      const incomplete=cursor && shown>=data.count;
      byId('status').textContent = 'Righe mostrate ' + shown + (incomplete ? ' · almeno '+shown : ' di '+data.count)
        + (skipped && data.rows.length ? '. Lettura continuata dopo una pagina vuota.' : '')
        + (!data.rows.length && cursor ? '. Nessuna riga visibile in questa pagina. Continua con Mostra altre righe.' : '')
        + (!cursor && shown<data.count ? '. Lettura incompleta. Riapri la pratica per aggiornare i dati.' : '');
    } catch { if (view===revision) retry(skipped); }
    finally { if (view===revision) { more.disabled=more.hidden; release(advance); } }
    if (advance) return load(skipped+1);
  }
  more.onclick = ()=>load();
  const visibility=byId('visibility');
  if (visibility?.dataset?.enabled!=='true') {
    load();
    return;
  }
  const panel=byId('visibility-body'), note=byId('visibility-status');
  const endpoint='api/visibility', WITHDRAW='/withdraw';
  const address=path=>path===WITHDRAW ? 'api/withdraw' : endpoint+path;
  const leaving=byId('withdrawal'), leavingBody=byId('withdrawal-body'), leavingNote=byId('withdrawal-status');
  let spot=note, leavingOpen=false, reason='', leavingShown;
  let page, slot, submitting=false, shown, timer, polls=0, read, deliveryTimer;
  const draft=new Map();
  let chooseOpening, stableVisibility, returnToInternet=false;
  document.addEventListener('ouf-open-column',event=>{
    const iri=event.detail.iri;
    if (submitting || !page?.owner || page.busy || page.withdrawn || page.confirmation || !chooseOpening) {
      message('L’apertura richiede la scheda disponibile e il permesso di chi ha approvato i dati.');
      return;
    }
    returnToInternet=chooseOpening(iri);
  });
  const when=stamp=>new Date(stamp).toLocaleString('it-IT');
  // The history can name a column of an earlier version. A person never reads a technical address.
  const listed=(ids,known,other)=>[...new Set(ids.flatMap(id=>known?.[id]?.length ? known[id] : [other]))].join(', ');
  const names=ids=>listed(ids,page.fields,'una colonna di una versione precedente') || 'nessuna';
  const links=ids=>listed(ids,page.links,'un collegamento di una versione precedente') || 'nessuno';
  const person=(name,id)=>name ? name+' (utenza '+id+')' : id ? 'utenza '+id : '';
  function button(parent,text,action) {
    const b=child(parent,'button',text);
    b.type='button';
    b.onclick=action;
    return b;
  }
  function decision(parent,text,action) {
    return ThsSession.command(button(parent,text,action));
  }
  function message(text) {
    spot.textContent=text;
    spot.focus();
  }
  function summary(parent,open) {
    child(parent,'p','Colonne pubbliche · '+names(open.columns));
    child(parent,'p','Collegamenti pubblici delle colonne · '+links(open.links));
  }
  function decisions() {
    const card=page.card;
    if (!card) return;
    const block=child(panel,'section');
    child(block,'h3',card.confirm?'Conferma dopo il ripristino':'Controlla prima di aprire');
    if (card.confirm) child(block,'p','I dati restano nascosti finché confermi queste colonne e questi collegamenti.');
    else {
      child(block,'p','Si aprono queste colonne · '+names(card.opened.columns));
      child(block,'p','Si aprono i collegamenti di queste colonne · '+links(card.opened.links));
      child(block,'p','Diventano riservate · '+names(card.state.open.columns.filter(id=>!card.open.columns.includes(id))));
    }
    summary(block,card.open);
    const warnings=card.open.columns.flatMap(id=>card.fields[id] || []).filter(field=>Object.hasOwn(card.warnings,field));
    if (warnings.length) {
      child(block,'strong','Verifica che tu possa rendere pubblici questi dati personali.');
      for (const field of warnings) child(block,'p',field+' · '+card.warnings[field]);
    }
    child(block,'p','Puoi decidere fino al '+when(card.expiresAt)+'.');
    const proof={cardId:card.cardId,cardHash:card.cardHash};
    if (card.confirm) decision(block,'Conferma le colonne pubbliche',()=>send('/confirm',proof));
    else {
      decision(block,'Approva l’apertura',()=>send('/decide',{...proof,decision:'APPROVE'}));
      decision(block,'Rifiuta',()=>send('/decide',{...proof,decision:'REJECT'}));
    }
  }
  function choices() {
    const form=child(panel,'fieldset');
    child(form,'legend','Quali colonne vuoi lasciare aperte alle persone autorizzate?');
    child(form,'p',page.owner?'Togli la spunta per chiudere. Per aprire, controlla la scheda e approvala. Anche con le stesse spunte puoi chiedere di aprire i collegamenti.':
      'Puoi chiudere le colonne di questa pubblicazione. Solo chi aveva approvato i dati può riaprirle.');
    const checks=new Map();
    const selected=new Set(page.selected);
    for (const [id,fields] of Object.entries(page.fields)) {
      const row=child(form,'label');
      const box=child(row,'input');
      box.type='checkbox';
      box.checked=selected.has(id);
      box.disabled=!box.checked && (!page.owner || page.confirmation || page.busy);
      if (draft.has(id) && !box.disabled) box.checked=draft.get(id);
      checks.set(id,box);
      const current=page.state.open.columns.includes(id);
      const since=page.history.find(item=>item.after.withdrawn===false && item.before?.open?.columns.includes(id)
          && !item.after.open.columns.includes(id));
      const status=current?(selected.has(id)?'pubblica':'chiusura in corso'):selected.has(id)?'apertura in corso':since?'riservata dal '+when(since.at):'riservata';
      child(row,'span',fields.join(', ')+' · '+status);
      child(row,'small','1. Chi lavora in ouf e ha il permesso. 2. Le persone autorizzate, anche attraverso il chatbot. 3. Tutti, su internet, dopo una pubblicazione separata.');
      if (fields.length>1) child(row,'small','Queste colonne descrivono la stessa proprietà e cambiano insieme.');
    }
    if (page.review) decision(form,'Riprendi le aperture da controllare',()=>{
      for (const [id,box] of checks) if (!box.disabled && page.review.includes(id)) box.checked=true;
      form.onchange();
    });
    const details=child(form,'div');
    details.setAttribute('role','status');
    function effect() {
      const wanted=new Set([...checks].filter(([,box])=>box.checked).map(([id])=>id));
      let removed;
      do {
        removed=false;
        for (const id of wanted) if (page.dependencies[id].some(dep=>!wanted.has(dep))) {
          wanted.delete(id);
          removed=true;
        }
      } while (removed);
      const closing=[...selected].filter(id=>!wanted.has(id));
      details.replaceChildren();
      const opening=[...wanted].filter(id=>!selected.has(id));
      if (opening.length) child(details,'p','Le persone autorizzate potranno consultare anche queste colonne attraverso il chatbot · '+names(opening)+'. Ciò che è già uscito non torna indietro.');
      if (closing.length) {
        child(details,'p','Diventeranno riservate queste colonne, comprese quelle calcolate a partire dalle altre · '+names(closing));
        child(details,'p','Le leggerà solo chi ha il permesso sui dati riservati. Ciò che qualcuno ha già letto o scaricato non si può ritirare.');
        child(details,'p','Chiudi le colonne solo in questa pubblicazione. Se le stesse righe sono anche in un altro file, tuo o di un collega, lì restano com’erano.');
      }
      return {closing,openColumns:[...wanted].sort()};
    }
    form.onchange=()=>{
      // The page reads itself again during a delivery. The choices of the person are not lost.
      draft.clear();
      for (const [id,box] of checks) if (box.checked!==selected.has(id)) draft.set(id,box.checked);
      effect();
    };
    if (draft.size) effect();
    chooseOpening=iri=>{
      const box=checks.get(iri);
      if (!box || box.disabled) {
        message('Questa colonna non è disponibile per l’apertura. Aggiorna lo stato.');
        return false;
      }
      box.checked=true;
      form.onchange();
      const missing=page.dependencies[iri].filter(id=>!checks.get(id)?.checked);
      message(missing.length?'Per aprirla seleziona anche '+names(missing)+'.':
        'Hai indicato «'+names([iri])+'». Premi «Controlla le modifiche», poi approva l’apertura.');
      box.focus();
      return true;
    };
    decision(form,'Controlla le modifiche',()=>{
      const {closing,openColumns}=effect();
      if (closing.length && !confirm('Vuoi rendere riservate queste colonne? '+names(closing))) return;
      send('',{openColumns,closing:closing.sort()});
    });
  }
  // The card is built only from what the server sent with its proof. Reading it changes nothing.
  let generation=0, reviewed;
  const conflicts={
    WITHDRAW_VERSION_CHANGED:'Questa versione è stata sostituita. Apri la pubblicazione corrente.',
    WITHDRAW_COLUMNS_CHANGED:'Sono cambiate le colonne pubbliche o i collegamenti.',
    WITHDRAW_INTERNET_CHANGED:'È cambiata la pubblicazione su internet.',
    WITHDRAW_ALREADY_REQUESTED:'Il ritiro era già stato chiesto.',
    WITHDRAW_RESTORE_PENDING:'È in corso la verifica dopo un ripristino. Attendi prima di confermare.',
    VISIBILITY_COMMAND_REUSED:'Questo comando è già stato usato per una richiesta diversa.'
  };
  function reread(feedback) {
    clearTimeout(timer);
    leavingShown=null;
    leavingBody.replaceChildren();
    leavingNote.textContent='Sto aggiornando la scheda del ritiro.';
    return refresh(feedback,false,true);
  }
  document.addEventListener('ouf-internet-changed',()=>{
    if (!page || page.withdrawn || submitting || !page.owner) return;
    if (leavingOpen) reread();
    else delete page.withdrawal;
  });
  function withdrawal() {
    const card=page.withdrawal;
    leaving.hidden=!card;
    const content=JSON.stringify([card?.cardHash,card?.approverName,leavingOpen,!!card]);
    if (content===leavingShown) return; // Whoever is writing the reason is not interrupted.
    leavingShown=content;
    leavingBody.replaceChildren();
    if (!card) return;
    const toggle=open=>{
      leavingOpen=open;
      leavingNote.textContent='';
      reviewed=null;
      if (open) return reread();
      withdrawal();
      leavingBody.querySelector('button').focus();
    };
    if (!leavingOpen) {
      child(leavingBody,'p','Togli i dati a tutti, anche se erano già pubblici. Prima di confermare vedi una scheda con che cosa succede.');
      button(leavingBody,'Apri la scheda del ritiro',()=>toggle(true));
      return;
    }
    if (reviewed && reviewed.cardHash!==card.cardHash) {
      const changes=[];
      if (reviewed.bundleRef!==card.bundleRef) changes.push(conflicts.WITHDRAW_VERSION_CHANGED);
      if (reviewed.internet!==card.internet) changes.push(conflicts.WITHDRAW_INTERNET_CHANGED);
      if (JSON.stringify(reviewed.open)!==JSON.stringify(card.open)) changes.push(conflicts.WITHDRAW_COLUMNS_CHANGED);
      leavingNote.textContent=(changes.join(' ') || 'Sono cambiati i dati della pubblicazione.')+' Controlla la scheda e conferma di nuovo.';
    }
    reviewed=card;
    const block=child(leavingBody,'section');
    child(block,'h3','Controlla prima di ritirare').tabIndex=-1;
    const facts=child(block,'dl');
    const known=card.open;
    for (const [label,value] of [['File',card.name],['Righe',card.rows.toLocaleString('it-IT')],
      ['Colonne pubbliche adesso',known ? names(known.columns) : 'Lo sto ancora verificando'],
      ...(known?.links.length ? [['Collegamenti pubblici',links(known.links)]] : []),
      ['Approvata il',when(card.approvedAt)+' da '+person(card.approverName,card.approver)]]) {
      child(facts,'dt',label);
      child(facts,'dd',value);
    }
    const effects=child(block,'ul');
    for (const text of ['I dati spariscono per tutti. Questa pubblicazione non si può ripristinare.',
      'Il file originale resta conservato. Le copie già scaricate restano a chi le ha.',
      'Se il file era giusto ma il significato sbagliato, dopo il ritiro puoi ripubblicarlo.',
      ...(card.internet ? ['Il ritiro toglie il file anche da internet.'] : [])]) child(effects,'li',text);
    const label=child(block,'label','Perché la ritiri? (obbligatorio, al massimo 500 caratteri)');
    const box=child(block,'textarea');
    label.htmlFor=box.id='withdrawal-reason';
    box.required=true;
    box.maxLength=500;
    box.value=reason;
    box.setAttribute('aria-describedby','withdrawal-status');
    box.oninput=()=>{
      reason=box.value;
      box.setAttribute('aria-invalid','false');
    };
    decision(block,'Ritira per tutti',()=>{
      if (!leavingOpen || page.withdrawal?.cardHash!==card.cardHash || !leavingShown) return;
      // Pasted text can carry invisible control characters, or half of a character cut at the limit.
      box.value=reason=reason.replace(/(?![\t\n\r])[\p{Cc}\p{Cs}]/gu,' ');
      if (!reason.trim()) {
        leavingNote.textContent='Scrivi il motivo del ritiro. Resterà in questa pagina.';
        box.setAttribute('aria-invalid','true');
        box.focus();
        return;
      }
      send(WITHDRAW,{baseNumber:page.withdrawal.baseNumber,baseHash:page.withdrawal.baseHash,cardId:card.cardId,cardHash:card.cardHash,reason});
    });
    button(block,'Annulla',()=>toggle(false)).className='quiet';
  }
  function show() {
    chooseOpening=null;
    panel.replaceChildren();
    child(panel,'h3',page.name);
    byId('visibility-title').textContent=!page.withdrawn ? 'Cambia che cosa è pubblico' :
      page.done ? 'Pubblicazione ritirata' : 'Ritiro in corso';
    withdrawal();
    if (page.withdrawn) {
      withdrawn=true;
      document.dispatchEvent(new Event('ouf-withdrawn')); // The section about the internet has nothing left to do.
      byId('held').hidden=true;
      stop();
      const who=person(page.actorName,page.actor);
      if (page.done) child(panel,'strong','Ritirata il '+when(page.at)+(who?' da '+who:'')+'.');
      else {
        child(panel,'strong','Ritiro in corso. Sto riprovando da solo.');
        child(panel,'p','Chiesto il '+when(page.at)+(who?' da '+who:'')+'. I dati non sono già più in questa pagina. Non devi fare nulla.');
      }
      if (page.internet) child(panel,'p',page.internet==='OUT' ? 'Il file non è più su internet.' :
        'Il ritiro toglie il file anche da internet. Sto aspettando la conferma.');
      if (page.reason) child(panel,'p','Motivo: '+page.reason);
      if (!page.actor || !page.reason) child(panel,'p','Chi e perché non sono disponibili. Succede dopo un ripristino, o se il ritiro non è partito da questa pagina.');
      child(panel,'p','Il file originale è conservato. Per pubblicarlo di nuovo, anche con un altro significato, ricaricalo dalla chat. Questa pubblicazione resta ritirata.');
    } else if (page.state) {
      const notice=page.notice || read;
      if (notice) {
        const warning=child(panel,'details');
        child(warning,'summary','Un collega ha chiesto di chiudere alcune colonne');
        child(warning,'p',person(notice.name,notice.actor)+' · '+when(notice.at)+'. Solo tu puoi riaprirle, con una nuova scheda.');
        warning.open=read?.at===notice.at;
        warning.ontoggle=()=>{ if (warning.open) seen(notice); };
      }
      if (page.closing) child(panel,'strong','Non ancora chiusa. Sto riprovando da solo.');
      else if (page.busy) child(panel,'strong','C’è una modifica in corso. Sto aspettando la conferma.');
      if (page.delayed) child(panel,'p','Ci vuole più tempo del previsto, ma continuo a riprovare. Non devi fare nulla.');
      if (page.hidden && !page.confirmation) child(panel,'p','Per sicurezza nascondo tutti i dati finché la modifica non è confermata. '+
        'Per un tempo limitato qualcuno potrebbe ancora leggerli. Poi tornano visibili da soli, senza le colonne chiuse.');
      child(panel,'h3','Che cosa è pubblico adesso');
      summary(panel,page.state.open);
      if (page.outside?.length) child(panel,'p',linksText({causes:page.outside}));
      for (const [id,fields] of Object.entries(page.links)) if (!page.state.open.links.includes(id))
        child(panel,'p','Collegamento riservato per '+fields.join(', ')+'. Per renderlo pubblico serve una scheda di apertura.');
      decisions();
      choices();
    } else child(panel,'p','Sto verificando quali colonne sono pubbliche.');
    button(panel,'Aggiorna lo stato',ThsSession.refresh).setAttribute('aria-label','Aggiorna lo stato dei dati pubblicati');
    if (page.history.length) {
      const history=child(panel,'details');
      child(history,'summary','Storia delle modifiche');
      for (const h of page.history) {
        const kind={CLOSE:'Chiusura richiesta',APPROVED:'Apertura approvata',REJECTED:'Apertura rifiutata',
          CONFIRMED:'Colonne confermate',WITHDRAW:'Ritiro richiesto',REFUSED:'Modifica non applicata',STATE:'Stato verificato'}[h.kind];
        child(history,'h3',kind+' · '+(h.actor==='UDP'?'servizio dati':person(h.name,h.actor))+' · '+when(h.at));
        for (const [title,value] of [['Prima',h.before],['Dopo',h.after]]) if (value) {
          child(history,'strong',title);
          summary(history,value.open || value);
        }
      }
    }
  }
  // Sent once, when the person opens the notice. A failure is not worth a message: it will be shown again.
  function seen(notice) {
    if (read?.at===notice.at) return;
    read=notice;
    ThsSession.fetch(endpoint+'/seen',{owner:'visibility',method:'POST',cache:'no-store',redirect:'error',
      headers:{'Content-Type':'application/json',[page.csrfHeader]:page.csrfToken},
      body:JSON.stringify({practice,commandId:crypto.randomUUID(),baseNumber:page.state.number,baseHash:page.state.stateHash,
        closedAt:notice.at})}).catch(()=>{});
  }
  // Every few seconds during a delivery, less often if it lasts.
  function watch() {
    clearTimeout(timer);
    timer=null;
    const waiting=page && (page.withdrawn ? !page.done || page.internet==='LEAVING' : !page.state || page.busy || page.closing ||
      page.hidden && !page.card && (page.owner || !page.confirmation));
    if (waiting) ThsSession.publication?.('visibility','publishing',page.withdrawn?'Verifico il ritiro dei dati.':null);
    else if (page.withdrawn) ThsSession.publication?.('visibility','done');
    else if (page.card) ThsSession.publication?.('visibility','review',
      'Controlla le colonne, poi premi «'+(page.card.confirm?'Conferma le colonne pubbliche':'Approva l’apertura')+'».',
      ()=>panel.querySelector('section button'));
    else ThsSession.publication('visibility','choices','Controlla le colonne pubbliche. Puoi modificarle qui sotto.',()=>panel.querySelector('fieldset'));
    const normal=waiting ? Math.min(60,3+polls++)*1000 : null;
    const delay=ThsSession.pollDelay?.('visibility:'+practice,normal) ?? normal;
    if (!waiting) polls=0;
    else timer=setTimeout(()=>submitting ? watch() : refresh(null,true),delay);
  }
  function pending() {
    try { return JSON.parse(sessionStorage.getItem(slot)); } catch { return null; }
  }
  function visibilityBasis() {
    return JSON.stringify([page.owner,page.state?.stateHash,page.state?.number,page.hidden,page.confirmation,
      page.card?.cardId,page.card?.cardHash,page.withdrawal?.cardId,page.withdrawal?.cardHash]);
  }
  async function send(path,extra) {
    if (submitting) return;
    clearTimeout(timer);
    deliveryTimer?.cancel();
    ++generation;
    submitting=true;
    ThsSession.publication('visibility','saving');
    // Only the decision buttons are locked. Reading and protective removal remain available.
    spot=path===WITHDRAW ? leavingNote : note;
    try {
      const body={practice,baseNumber:page.state?.number,baseHash:page.state?.stateHash,...extra};
      const key=JSON.stringify([path,body]);
      const old=pending();
      const basis=visibilityBasis();
      const job=old?.key===key && old.basis===basis?old:{key,path,body,id:crypto.randomUUID(),attempts:0,basis};
      if (!slot) throw Error();
      const attempt=async()=>{
        job.started ??= Date.now();
        if (job.due>Date.now()) {
          ThsSession.publication('visibility','retry');
          message('Verifico lo stato alle '+when(job.due)+'. Nessun invio automatico.');
          submitting=false;
          // Re-read under the current identity before reconciling the exact saved command.
          reconcileAt(job.due);
          return;
        }
        job.attempts++;
        spot.textContent='Sto salvando. Lascia aperta questa pagina.';
        sessionStorage.setItem(slot,JSON.stringify(job));
        let response;
        try {
          response=await ThsSession.fetch(address(path),{owner:'visibility',method:'POST',cache:'no-store',redirect:'error',
            headers:{'Content-Type':'application/json',[page.csrfHeader]:page.csrfToken},
            body:JSON.stringify({...job.body,commandId:job.id}),signal:AbortSignal.timeout(30000)});
          if (response.ok) {
            const answer=await response.json();
            if (answer.commandId!==job.id) {
              job.halted=true;
              sessionStorage.setItem(slot,JSON.stringify(job));
              return refresh('Ricevuta non verificata. Controlla la pubblicazione.');
            }
            sessionStorage.removeItem(slot);
            draft.clear();
            if (path===WITHDRAW) {
              reason='';
              leavingOpen=false;
            }
            const feedback={WITHDRAWING:'Ritiro salvato. I dati non sono più in questa pagina.',UNCHANGED:'Non ci sono modifiche.',CLOSING:'Chiusura salvata. Attendi la conferma.',
              CLOSING_CARD:'Chiusura salvata. Ricontrolla le aperture dopo la consegna.',
              CLOSING_REVIEW:'Chiusura salvata. Le colonne da aprire non sono state inviate, perché nel frattempo lo stato è cambiato. Dopo la conferma puoi riprenderle.',
              CARD:'Controlla la scheda di apertura.',APPROVED:'Hai approvato. Attendi la consegna.',
              REJECTED:'Hai rifiutato l’apertura.',CONFIRMED:'Hai confermato le colonne.'};
            return refresh(feedback[answer.result]);
          }
          if (!ThsSession.temporary(response.status)) {
            if (response.status===401) {
              submitting=false;
              sessionStorage.removeItem(slot);
              ThsSession.publication('visibility','unknown');
              spot.textContent='Accesso scaduto. Accedi e verifica lo stato.';
              return;
            }
            sessionStorage.removeItem(slot);
            if (path===WITHDRAW && response.status===409) {
              const code=(await response.json().catch(()=>null))?.code;
              reason=job.body.reason;
              leavingOpen=true;
              return reread(()=>page.withdrawn ? conflicts.WITHDRAW_ALREADY_REQUESTED :
                (conflicts[code] || 'La scheda è cambiata.')+' Il motivo è conservato.'+
                (code==='WITHDRAW_RESTORE_PENDING' ? '' : ' Controlla la scheda e conferma di nuovo.'));
            }
            if (path===WITHDRAW) return refresh(()=>page.withdrawn ? 'Il ritiro era già stato chiesto. Qui sotto trovi quando, da chi e perché.' :
              [403,404].includes(response.status) ? 'Non ho potuto ritirare la pubblicazione. Può farlo solo chi l’ha approvata.' :
              'Non ho potuto ritirare la pubblicazione. Il motivo è conservato: riprova. Se succede ancora, chiedi assistenza.');
            return refresh(response.status===409?'Lo stato è cambiato o c’è una modifica in corso. Controlla di nuovo la scheda.':
              'Non ho potuto salvare la modifica. Verifica i tuoi permessi e le colonne scelte.');
          }
        } catch (error) {
          if (!['TypeError','TimeoutError','ViewChangedError'].includes(error.name)) job.halted=true;
          job.uncertain=true;
        }
        job.alertOpen=job.attempts>=128 || Date.now()>=job.started+86400000;
        job.due=Math.max(Date.now()+(job.alertOpen?900000:Math.ceil(ThsSession.backoff(job.attempts-1))),response?waitUntil(response):0);
        sessionStorage.setItem(slot,JSON.stringify(job));
        if (job.uncertain) return refresh('Verifico la modifica senza ripetere la decisione.');
        submitting=false;
        message('Verifico lo stato alle '+when(job.due)+'. Nessun invio automatico.');
        reconcileAt(job.due);
      };
      await attempt();
    } catch {
      submitting=false;
      ThsSession.publication('visibility','unknown');
      message('Non salvata. Questo browser non riesce a conservare la richiesta. Controlla lo stato prima di riprovare.');
    }
  }
  function reconcileAt(due) {
    deliveryTimer?.cancel();
    deliveryTimer=ThsSession.resumption(()=>refresh());
    deliveryTimer.schedule(due,due);
  }
  async function refresh(feedback,again,opening=false) {
    deliveryTimer?.cancel();
    const turn=++generation;
    function wait(transient=false,after=0) {
      if (transient) {
        ThsSession.publication('visibility','retry','Attendo la scheda del ritiro. Riprovo automaticamente.');
        timer=setTimeout(()=>reread(feedback),Math.max(after-Date.now(),ThsSession.backoff(polls++)));
      } else ThsSession.publication('visibility','unknown');
      leavingNote.textContent='Sono in attesa di aggiornare la scheda del ritiro. Il motivo è conservato.';
      leavingBody.replaceChildren();
      button(leavingBody,'Riprova',()=>reread(feedback));
      submitting=false;
    }
    try {
      ThsSession.publication('visibility','reading','Verifico la visibilità delle colonne.');
      const response=await (opening ? ThsSession.fetch : ThsSession.read)(practice?endpoint+'?'+new URLSearchParams({practice}):'api/publications',
        {owner:'visibility',cache:'no-store',redirect:'error',signal:AbortSignal.timeout(30000)});
      if (turn!==generation) return;
      if (!response.ok) {
        if (opening && ThsSession.temporary(response.status)) return wait(true,waitUntil(response));
        if (response.status===409) {
          const code=(await response.json().catch(()=>null))?.code;
          if (turn!==generation) return;
          if (code==='WITHDRAW_VERSION_CHANGED') {
            clearTimeout(timer);
            leaving.hidden=true;
            visibility.hidden=false;
            panel.replaceChildren();
            stop(409);
            ThsSession.publication('visibility','stale');
            note.textContent=conflicts[code];
            return;
          }
        }
        if (again && ThsSession.temporary(response.status)) return watch();
        submitting=false;
        visibility.hidden=response.status===403 || response.status===404;
        ThsSession.publication?.('visibility','unknown');
        if (visibility.hidden) leaving.hidden=true;
        if (!visibility.hidden) message('Non riesco a verificare la visibilità.');
        return;
      }
      const result=await response.json();
      if (turn!==generation) return;
      if (again && submitting) return; // The person has decided in the meantime.
      if (!practice) {
        ThsSession.publication?.('visibility','done');
        byId('status').textContent='';
        visibility.hidden=!result.length;
        panel.replaceChildren();
        for (const item of result) {
          const line=child(panel,'p');
          child(line,'a',item.name+(item.owner?'':' · pubblicata da un collega')).href='?'+new URLSearchParams({practice:item.practice});
          if (item.withdrawn) child(line,'span',item.done?' · ritirata':' · ritiro in corso');
        }
        return;
      }
      visibility.hidden=false;
      if (opening) leavingNote.textContent='';
      page=result;
      const actor=response.headers.get('X-OUF-Review-Actor');
      const currentSlot=actor && 'ouf-visibility:'+actor+':'+practice;
      if (slot && slot!==currentSlot) {
        stableVisibility=null;
        returnToInternet=false;
        draft.clear();
        reason='';
        reviewed=null;
        leavingOpen=false;
        leavingShown=null;
      }
      slot=currentSlot;
      watch();
      // Drawing again would move the reader: only if something has changed. The CSRF token changes every time.
      const content=JSON.stringify({...result,csrfToken:null});
      if (again && content===shown && !submitting && !pending()) return;
      shown=content;
      show();
      if (opening && page.withdrawal) leavingBody.querySelector('h3')?.focus();
      // The delivery is over, but that is not always what the person had asked for.
      if (again && !timer) note.textContent=page.withdrawn?'Ritiro confermato. I dati non sono più pubblicati.':page.owner && page.confirmation?'I dati sono ancora nascosti. Controlla la scheda e conferma le colonne.':
        page.review?'Lo stato è aggiornato, ma ci sono aperture non applicate. Controllale e, se servono, chiedile di nuovo.':
        'Lo stato è aggiornato e confermato.';
      submitting=false;
      if (page.withdrawn) spot=note;
      if (feedback) message(typeof feedback==='function' ? feedback() : feedback);
      if (!page.withdrawn && !timer && !page.busy && !page.closing && !page.hidden && page.state) {
        const hash=page.state.stateHash;
        if (stableVisibility && stableVisibility!==hash) {
          const event=new Event('ouf-visibility-changed');
          event.returnToInternet=returnToInternet;
          document.dispatchEvent(event);
          returnToInternet=false;
        }
        stableVisibility=hash;
      }
      const job=pending();
      if (job && job.body.practice===practice && ['','/confirm','/decide',WITHDRAW].includes(job.path)) {
        const changed=page.withdrawn || page.busy || page.closing || page.state?.stateHash!==job.body.baseHash ||
          page.state?.number!==job.body.baseNumber;
        if (job.halted || !page.csrfToken) {
          ThsSession.publication('visibility','unknown','Ricevuta da verificare. Invio automatico sospeso.');
          return;
        }
        if (changed || job.basis!==visibilityBasis()) {
          // A command bound to an obsolete base may never be applied to a new one.
          if (timer) return;
          sessionStorage.removeItem(slot);
          message('Lo stato è cambiato. Verifica la pubblicazione aggiornata prima di decidere di nuovo.');
          return;
        }
        if(job.due>Date.now()) {
          ThsSession.publication('visibility','retry','Attendo di verificare la modifica.');
          reconcileAt(job.due);
          return;
        }
        message('La modifica non risulta registrata. Ricontrolla le scelte e conferma di nuovo per inviare la stessa richiesta.');
      }
    } catch (error) {
      if (turn!==generation) return;
      if (opening) return wait(['TypeError','TimeoutError'].includes(error.name));
      submitting=false;
      visibility.hidden=false;
      ThsSession.publication?.('visibility','unknown');
      message('Non riesco a leggere lo stato della pubblicazione.');
    }
  }
  ThsSession.monitor(()=>{
    if (!submitting) return refresh(null,true);
  },{independent:true,suspend(){
    ++generation;
    clearTimeout(timer);
    deliveryTimer?.cancel();
    timer=null;
    shown=leavingShown=read=null;
    visibility.hidden=leaving.hidden=true;
    panel.replaceChildren();
    leavingBody.replaceChildren();
    note.textContent=leavingNote.textContent='';
  }});
  if (practice) load();
  refresh();
})();
