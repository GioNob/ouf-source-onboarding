'use strict';
// Called only by the enabled visibility page. The shared script also serves the list without a practice.
function internetNotice(parent,kind,count) {
  const hint=document.createElement(['rows','stopped'].includes(kind)?'span':'p');
  hint.textContent={
    open:'Le colonne aperte entreranno nel file su internet solo dopo la tua approvazione.',
    close:'Le colonne che rendi riservate spariranno anche dal file su internet.',
    rows:'Righe da decidere per internet · '+count+' · ',
    stopped:'Il file su internet non si aggiorna. Apri per vedere il motivo · '
  }[kind];
  parent.append(hint);
}

(() => {
  const practice = new URLSearchParams(location.search).get('practice');
  const get = id => document.getElementById(id);
  const area = get('open-data'), body = get('internet-body'), actions = get('internet-actions');
  if (!practice || !area) return;
  const endpoint = 'api/open-data';
  const internetScope={id:'internet',optional:true,roots:[area],contents:[body,actions,get('internet-status')],fields:[]};
  const notice = 'Dopo la conferma chiunque potrà scaricare questi dati. Potrai toglierli da internet, ma non dalle copie già scaricate.';
  const validity = 'Il sì vale per i valori mostrati. Il no vale per la riga, finché non lo togli tu.';
  const warning = 'Questa riga potrà uscire su internet.';
  const reasons = {
    TAX_CODE:'Possibile codice fiscale', IBAN:'Possibile conto bancario', EMAIL:'Possibile indirizzo di posta elettronica',
    PHONE:'Possibile numero di telefono', PLATE:'Possibile targa', NAME_SHAPE:'Possibile nome e cognome',
    NEW_VALUE:'Manca una voce conosciuta dell’elenco ufficiale', HEADER:'Il nome della colonna suggerisce un dato personale',
    LOCATION:'Può essere la casa di qualcuno?',
    FORMULA:'Aperto con un foglio elettronico, questo testo può diventare una formula. Va bene così?'
  };
  const labels = {PREPARE:'Bozza richiesta', PREPARE_DONE:'Richiesta ricevuta', APPROVE:'Pubblicazione richiesta',
    APPROVE_DONE:'Pubblicazione confermata', REJECT:'Bozza rifiutata', STOP:'Rimozione richiesta',
    STOP_DONE:'Rimozione confermata', STOP_DELAYED:'Rimozione ancora in attesa dopo 24 ore', REFUSED:'Richiesta non applicata'};
  function explanation(code,n,refused=false) {
    const [reason,action]=({
      EXCLUDED_ROWS_UNKNOWN:['Non riconosco '+n+' righe che avevi lasciato fuori.','Controlla la bozza prima di pubblicare.'],
      COLUMNS_CHANGED:['Le colonne sono cambiate.','Rivedi la scelta.'],
      INVALID_OPEN_DATA_RULE:['Una delle scelte approvate non è più valida.','Rivedi la scheda.'],
      COLUMN_NOT_OPEN:['Una colonna è riservata.','Toglila dalla scelta.'],
      LOCATION_NOT_ACCEPTED:['Le posizioni potrebbero indicare la casa di qualcuno.','Controllale.'],
      EMPTY:['La tabella non contiene righe.'],
      TOO_MANY_HELD:['Ci sono troppe righe da decidere ('+n+').','Il file precedente resta su internet.'],
      ROWS_TO_DECIDE:['Righe da decidere · '+n+'.','Controllale nella bozza.']
    })[code] || ['Non sono riuscito a preparare il file.','Puoi riprovare.'];
    if (refused) return 'Bozza rifiutata. '+reason+' Il file già su internet non è cambiato. Premi «Cambia» per rivedere le scelte.';
    return action?reason+' '+action:reason;
  }
  const key = c => ({node:c.node,iri:c.iri});
  const same = (a,b) => a?.node===b.node && a.iri===b.iri;
  const date = t => new Date(t).toLocaleString('it-IT',{timeZone:'Europe/Rome'});
  const caption=c=>[c.field,c.label!==c.field && c.label,c.termCaption].filter(Boolean).join(' · ');
  const online=(data=page)=>data.state?.published && data.state.rule?.columns;
  const missing=c=>c.open && !c.personal && Array.isArray(online()) && !online().some(s=>same(s,c));
  function publicationGap() {
    const absent=page.form?.columns.filter(missing) || [];
    const count=n=>n===1?'1 colonna':n+' colonne';
    return absent.length?'Il file su internet ha '+count(online().length)+'. '+count(absent.length)+
      (absent.length===1?' ora pubblica non c’è ancora.':' ora pubbliche non ci sono ancora.'):'';
  }
  function opening(row,c) {
    add(row,'small',c.linkClosed?'Il collegamento è riservato.':'La colonna è riservata e non può uscire su internet.');
    decision(row,'Apri la colonna «'+c.field+'»',()=>
      document.dispatchEvent(new CustomEvent('ouf-open-column',{detail:{iri:c.iri}})));
  }
  const slug = s => s.normalize('NFD').replace(/[\u0300-\u036f]/g,'').toLowerCase()
    .replace(/[^a-z0-9]+/g,'-').slice(0,80).replace(/^-|-$/g,'');
  function suggestHeader(field,used) {
    const slugged=slug(field).replaceAll('-','_');
    const base=(/^[0-9]/.test(slugged)?'campo_'+slugged:slugged || 'campo').slice(0,63);
    let name=base;
    for (let n=2;used.has(name) || /(_uri|_fino_al)$/.test(name);n++) {
      const suffix='_'+n;
      name=base.slice(0,63-suffix.length)+suffix;
    }
    used.add(name);
    return name;
  }
  let checking=false,posting=false;
  function guide(key,...args) {
    // A late preview may update its contents, never the state of a newer read or decision.
    if (key==='internet' && (checking || posting || removing)) return;
    ThsSession.publication?.('internet',key,...args);
  }
  let page, timer, polls=0, generation=0, sending=false, removing=false, closed=false;
  const message = (s,focus=false) => {
    const status=get('internet-status');
    if (status.textContent!==s) status.textContent=s;
    if (focus) status.focus();
  };
  function add(parent,tag,text,cls) {
    const node=document.createElement(tag);
    if (text!==undefined) node.textContent=text;
    if (cls) node.className=cls;
    parent.append(node);
    return node;
  }
  function button(parent,text,click,cls) {
    const b=add(parent,'button',text,cls);
    b.type='button';
    b.onclick=click;
    return b;
  }
  function decision(...args) {
    const control=button(...args);
    ThsSession.command?.(control);
    return control;
  }
  function check(parent,text,initial=false) {
    const label=add(parent,'label');
    const box=add(label,'input');
    box.type='checkbox';
    box.checked=initial;
    add(label,'span',text);
    return box;
  }
  function edit(parent,label,value,max,multi=false) {
    const input=add(add(parent,'label',label),multi?'textarea':'input');
    if (!multi) input.type='text';
    input.value=value;
    input.maxLength=max;
    input.required=true;
    return input;
  }
  function select(parent,label,options,initial) {
    const field=add(add(parent,'label',label),'select');
    add(field,'option','Scegli').value='';
    for (const [k,v] of Object.entries(options)) add(field,'option',v).value=k;
    field.value=initial || '';
    field.required=true;
    return field;
  }
  function group(parent,label) {
    const box=add(parent,'fieldset');
    add(box,'legend',label);
    return box;
  }
  function problem(error) {
    return error===409?'La bozza è cambiata. Il file già su internet non è cambiato.':
      error===422?'Controlla la risposta sulle persone, il motivo, i segnali e i nomi delle colonne.':
      error===403?'Non puoi modificare questa pubblicazione.':
      error===413?'La scelta è troppo grande. Riduci il numero di righe da decidere.':
      error===400?'Richiesta rifiutata. Ricarica la pagina. I dati già registrati sono salvi. Prima di ricaricare, annota le modifiche non salvate.':
      'Il servizio è occupato o non risponde. Riprova fra poco.';
  }
  let errors, editor, reviewActor;
  let updating, reviewChoices, reviewCurrent=false, suspended=false;
  function reread(rejected=false,back=false,input) {
    if (closed || removal || removing || posting) return;
    if (editor) editor.prepare.disabled=true;
    guide('checking','Verifico la visibilità delle colonne.');
    updating={rejected,back,input};
    polls=0;
    message('Verifico la visibilità delle colonne.');
    return refresh(false,!rejected);
  }
  document.addEventListener('ouf-visibility-changed',event=>reread(false,event?.returnToInternet));
  function changed(text,blocked=false) {
    const {banner,prepare}=editor;
    banner.replaceChildren();
    add(banner,'p',text+' Se lasci il modulo perderai le modifiche non salvate.','notice')
      .setAttribute('role','alert');
    if (blocked) prepare.disabled=true;
    button(banner,closed?'Chiudi il modulo':'Mostra lo stato aggiornato',()=>{
      if (!confirm('Lasciare il modulo e perdere le modifiche non salvate?')) return;
      if (closed) area.hidden=true;
      else return refresh(false,true,editor);
    });
  }
  function failure(error,retry,review) {
    errors ??= add(actions,'div');
    errors.replaceChildren();
    const note=add(errors,'p',problem(error),'notice');
    note.setAttribute('role','alert');
    if (error===409 && review) button(errors,'Rivedi le risposte',review);
    else if (retry && error!==400) button(errors,'Riprova',retry);
  }
  let slot, removal, retryHint=0, readAfter=0;
  async function request(action,data,force=false,afterWrite=false,previewOptions) {
    const query=new URLSearchParams(force?{practice,refresh:'true'}:{practice});
    const readGeneration=generation;
    const preview=action==='preview';
    const fetchPage=preview && ThsSession.observation
      ? (url,options)=>ThsSession.observation(url,JSON.stringify([data.cardHash,data.draftHash,data.part,data.cursor]),options)
      : action ? ThsSession.fetch : ThsSession.read || ThsSession.fetch;
    const response=await fetchPage(endpoint+(action?'/'+action:'?'+query),{
      accessScope:internetScope,observation:preview,...previewOptions,method:action?'POST':'GET',cache:'no-store',redirect:'error',signal:AbortSignal.timeout(30000),
      ...(action?{headers:{'Content-Type':'application/json',[page.csrfHeader]:page.csrfToken},
        body:JSON.stringify({practice,...data})}:{afterWrite,onPause(){
          if (generation!==readGeneration) return;
          if (suspended) return guide('retry','Attendo lo stato del file su internet. Riprovo automaticamente.');
          area.hidden=false;
          guide('retry','Attendo lo stato del file su internet. Riprovo automaticamente.');
          failure(503,ThsSession.refresh);
        }})});
    if (!response.ok) {
      if (!action || action==='stop') {
        const hint=response.headers?.get('Retry-After')?.trim() || '';
        const delay=/^\d+$/.test(hint)?Number(hint)*1000:
          /^[A-Za-z]{3}, .* GMT$/.test(hint)?Date.parse(hint)-Date.now():0;
        const bounded=Math.min(31*86400000,Math.max(0,delay || 0));
        if (!action) readAfter=Date.now()+bounded;
        else retryHint=bounded;
      }
  // BEGIN OBJECT URL
      if (response.status===412 && page?.form?.objectUrl) throw 409;
  // END OBJECT URL
      throw response.status;
    }
    if (!action) readAfter=0;
    if (!action) return {data:await response.json(),actor:response.headers.get('X-OUF-Review-Actor')};
    return response.json();
  }
  function bindRemoval(actor) {
    const key=/^[a-f0-9]{64}$/.test(actor)?'ouf-open-stop:'+actor+':'+practice:null;
    if (key!==slot) {
      slot=key;
      removal=null;
      try {
        const saved=slot && JSON.parse(sessionStorage.getItem(slot));
        if (saved && /^[a-f0-9-]{36}$/.test(saved.id) && Number.isSafeInteger(saved.attempts) &&
            saved.attempts>=0 && Number.isFinite(saved.due)) removal=saved;
      } catch { /* Storage may be disabled. Keep the current tab usable. */ }
    }
  }
  // This budget covers only the handoff to THS. Once recorded, the server owns all UDP retries.
  const waits=[5,15,60,300,900];
  function persistStop() {
    try {
      if (!slot) return false;
      if (removal) sessionStorage.setItem(slot,JSON.stringify(removal));
      else sessionStorage.removeItem(slot);
      return true;
    } catch { return false; }
  }
  // The publication was withdrawn from this same page: UDP closes the file, and no command is left here.
  document.addEventListener('ouf-withdrawn',()=>{
    closed=true;
    clearTimeout(timer);
    ++generation;
    if (editor) {
      actions.replaceChildren();
      changed('La pubblicazione è stata ritirata.',true);
    } else area.hidden=true;
    try { if (slot) sessionStorage.removeItem(slot); } catch { /* Nothing was saved. */ }
  });
  function stopBasis(data) {
    return JSON.stringify([data.state?.number,data.state?.stateHash,data.state?.status,
      data.publishing,data.draftVersion,data.cardHash,data.visibilityHash]);
  }
  function resumeStop() {
    clearTimeout(timer);
    actions.replaceChildren();
    body.replaceChildren();
    area.hidden=false;
    const delay=removal.due-Date.now();
    if (delay>0) {
      guide('publishing','Verifico la rimozione da internet.');
      message('Attendo di controllare se la rimozione è stata registrata.');
      timer=setTimeout(()=>refresh(false,false,null,true),Math.min(delay,2147483647));
      return;
    }
    const canStop=page.state?.published || page.state?.status==='ACTIVE' || page.publishing;
    if (page.stopping || page.state?.status==='STOPPED' || !canStop || !slot ||
        !page.csrfToken || removal.basis!==stopBasis(page) || removal.halted) {
      removal=null;
      persistStop();
      show();
      if (!page.stopping && page.state?.status!=='STOPPED')
        message('La scheda è cambiata. Verifica lo stato e decidi di nuovo.');
      return;
    }
    guide('internet','Controlla lo stato e conferma di nuovo la rimozione.',()=>actions.querySelector('button'));
    message('La rimozione non risulta registrata. Per inviare la stessa richiesta serve una nuova conferma.');
    button(actions,'Conferma di nuovo la rimozione',stop,'danger');
    button(actions,'Annulla',()=>{
      removal=null;
      persistStop();
      const local=reviewChoices?.();
      if (local && page.cardHash) {
        body.replaceChildren();
        fileActions(page);
        report(local);
      } else show();
    });
  }
  async function sendStop() {
    if (removing) return;
    removing=true;
    posting=false;
    checking=false;
    guide('saving','Chiedo di togliere il file da internet.');
    clearTimeout(timer);
    ++generation;
    actions.replaceChildren();
    body.replaceChildren();
    const seconds=waits[Math.min(removal.attempts++,waits.length-1)];
    const wait=Math.min(900000,Math.ceil(seconds*1000*(1+Math.random()/5)));
    removal.due=Date.now()+wait;
    const saved=persistStop();
    message('Sto chiedendo di togliere il file.'+(saved?'':' Tieni aperta questa scheda.'),true);
    retryHint=0;
    try {
      const result=await request('stop',{commandId:removal.id});
      if (result.commandId!==removal.id) throw new Error();
      removal=null;
      exposureChanged();
      persistStop();
    } catch (e) {
      removal.halted=typeof e==='number' && !ThsSession.temporary(e);
      removal.due=Date.now()+Math.max(wait,retryHint);
    } finally {
      removing=false;
      sending=false;
    }
    if (removal) { persistStop(); return resumeStop(); }
    polls=0;
    await refresh(false,false,null,true);
  }
  function stop() {
    if (closed || removing || !confirm('Vuoi togliere il file da internet? Chi lo ha scaricato conserva la copia.')) return;
    editor=null;
    updating=null;
    removal ??= {id:crypto.randomUUID(),attempts:0,due:0,basis:stopBasis(page)};
    return sendStop();
  }

  function exposureChanged() {
    document.dispatchEvent(new Event('ouf-internet-changed'));
  }
  const unsent=new Map();
  async function command(action,data={}) {
    if (ThsSession.denied || closed || removal || updating || sending || checking || (ThsSession.state && ThsSession.state!=='person')) return;
    sending=posting=true;
    reviewCurrent=false;
    // The preview and the protective stop stay accessible during delivery.
    clearTimeout(timer); timer=null;
    const turn=++generation;
    guide('saving');
    message('Sto salvando le tue scelte.',true);
    try {
      const intent=JSON.stringify(data);
      const old=unsent.get(action);
      const basis=stopBasis(page);
      const id=reviewActor && old?.actor===reviewActor && old.basis===basis && old.intent===intent?old.id:crypto.randomUUID();
      unsent.set(action,{intent,id,actor:reviewActor,basis});
      await request(action,{commandId:id,...data});
      if (turn!==generation) return;
      posting=false;
      if (action==='decide') exposureChanged();
      unsent.delete(action);
      if (turn===generation) {
        polls=0;
        await refresh(false,false,editor);
      }
    } catch (e) {
      if (turn===generation) {
        posting=false;
        if (e===409) { unsent.delete(action); return reread(true,false,data.input); }
        if ([400,403,413,422].includes(e)) {
          unsent.delete(action);
          const reason=e===422?'Le risposte non sono valide. Controlla il modulo.':
            e===400?'Il servizio non ha accettato la richiesta. Controlla il modulo.':problem(e);
          const text=reason+' Il file già su internet non è cambiato.';
          reviewCurrent=e!==403;
          guide(e===403?'blocked':'internet',text,editor?.prepare || body);
          message(text,true);
        } else {
          guide('unknown');
          message('Salvataggio non confermato. Verifico lo stato senza ripetere l’invio.',true);
          if (ThsSession.temporary(e) || ['TypeError','TimeoutError','SyntaxError'].includes(e?.name))
            await refresh(false,false,null,true);
          else failure(e);
        }
      }
    } finally {
      if (!removing) {
        const reconcile=posting && suspended && !closed && !ThsSession.denied;
        posting=sending=false;
        if (reconcile) await refresh(false,false,null,true);
      }
    }
  }

  function choices(seen=new Map(),rows=page.input?.rows || [],acceptedSignals=page.input?.accepted || [],local) {
    clearTimeout(timer);
    errors?.replaceChildren();
    if (page.cardHash && !page.state.published && !page.publishing)
      message('Il file non è ancora su internet. Prepara la bozza, poi approvala con «Pubblica su internet».');
    body.replaceChildren();
    const f=page.form, saved=local?.input || page.input || {}, signals=page.signals || [];
    if (f.person) {
      guide('done');
      add(body,'p','Questa tabella riguarda persone. La pubblicazione su internet di queste tabelle è disattivata.');
      return;
    }
    const banner=add(body,'div');
    const form=add(body,'form');
    const question=group(form,'Che cosa descrive una riga?');
    if (f.organization) add(question,'p','Fra queste righe può esserci una ditta individuale. Scegli la colonna ufficiale che la distingue.','notice');
    let answer=saved.answer;
    const answers={THINGS:'Una cosa o un luogo', SOME_ROWS:'A volte una persona', PERSON:'Una persona', UNKNOWN:'Non so'};
    for (const [id,label] of Object.entries(answers)) {
      const radio=check(question,label,answer===id);
      radio.type='radio';
      radio.name='person';
      radio.disabled=f.organization && id==='THINGS';
      radio.onchange=()=>{answer=id; update();};
    }
    const guidance=add(question,'p');
    const detail=add(question,'div');
    const reason=edit(detail,'Perché puoi pubblicare queste righe?',saved.reason || '',1000,true);
    const official=add(detail,'div');
    const lists=f.columns.filter(c=>c.entries && Object.keys(c.entries).length>1);
    const which=select(official,'Colonna con elenco ufficiale',Object.fromEntries(lists.map((c,i)=>[i,c.field])),
      String(lists.findIndex(c=>same(saved.criterion,c))));
    const values=add(official,'div');
    let exclude=[];
    function entries() {
      values.replaceChildren();
      exclude=[];
      const list=lists[which.value];
      if (!list) return;
      add(values,'p','Quali voci lasci fuori? Le righe con un valore vuoto o sconosciuto aspettano la tua decisione.');
      if (!list.open || list.personal)
        add(values,'p','Il numero delle righe escluse sarà pubblico. Se le righe sono poche, chi lo legge può intuire il valore della colonna riservata.','notice').setAttribute('role','status');
      exclude=Object.entries(list.entries).map(([id,label])=>[id,check(values,label,same(saved.criterion,list) && saved.out?.includes(id))]);
    }
    entries();
    which.onchange=entries;
    const rest=add(form,'div');
    const columns=group(rest,'Quali colonne vuoi far uscire?');
    add(columns,'p','Le colonne riservate non escono. Anche un segnale in una colonna riservata può fermare una riga.');
    const checks=[], accepts=[];
    const headers=new Set(['id',...(saved.columns || []).map(c=>c.header)]);
  // BEGIN OBJECT URL
    if (f.objectUrl) headers.add('object_url');
    if (f.objectUrl && !f.stableIdentity)
      add(columns,'p','Per pubblicare gli indirizzi servono identità stabili delle righe. Controlla la chiave della tabella.','notice');
  // END OBJECT URL
    const localHeaders=local?.headers;
    f.columns.forEach(c=>{
      const row=add(columns,'div',undefined,'column');
      add(row,'small','1. Chi lavora in ouf e ha il permesso. 2. Le persone autorizzate, anche attraverso il chatbot. 3. Tutti, su internet. Se includi la colonna e confermi la pubblicazione, chiunque potrà scaricarla. Ciò che è già uscito non torna indietro.');
      const available=c.open && !c.personal;
      const local=c.iri==='urn:ouf:csv:local-key:v1';
      const flags=new Set(signals.filter(s=>same(s,c)).map(s=>s.signal));
      if (available && c.warning) flags.add('HEADER');
      if (available && c.location) flags.add('LOCATION');
      const previous=saved.columns?.find(s=>same(s,c));
      const title=caption(c);
      const box=check(row,title,available && !flags.size && (!!previous || !saved.columns && !missing(c) && !c.previousWarning));
      if (missing(c)) add(row,'small','Ora pubblica, non ancora nel file su internet');
      if (available && c.previousWarning && !flags.size)
        add(row,'small','Al caricamento alcuni valori hanno richiesto una verifica. Controlla la colonna prima di sceglierla.');
      box.disabled=!available;
      if (!c.open && !local) opening(row,c);
      if (c.personal) add(row,'small','Riguarda una persona. Non può uscire.');
      const overridable=[];
      for (const signal of flags) {
        add(row,'small',reasons[signal] || 'Segnale da verificare');
        if (signal==='TAX_CODE' || signal==='NEW_VALUE') {
          add(row,'small','Decidi una riga alla volta nell’anteprima. Le altre restano fuori.');
          continue;
        }
        overridable.push(signal);
      }
      let accept;
      if (overridable.length) {
        const confirmed=overridable.filter(signal=>acceptedSignals.some(a=>same(a,c) && a.signal===signal));
        const accepted=confirmed.length===overridable.length;
        if (confirmed.length && !accepted)
          add(row,'small','Ci sono altri avvisi da controllare. Conferma insieme tutti i motivi indicati.');
        const prompt=local?'È un numero di pratica o di inventario, non un dato di una persona?':'Ho guardato: non è un dato di una persona.';
        const label=prompt+' Anche i valori nuovi di questa colonna '+(available?'usciranno':'non fermeranno le righe')+' senza che te lo chieda.';
        accept=check(row,label,accepted);
        accept.setAttribute('aria-label',label+' '+title+' · '+overridable.map(s=>reasons[s] || s).join(' · '));
        for (const signal of overridable) accepts.push({c,signal,accept});
      }
      if (!available) return;
      let removed=false;
      const updateBox=(confirmed=false)=>{
        box.disabled=!!accept && !accept.checked;
        if (box.disabled) box.checked=false;
        else if (!removed && (previous || confirmed) && !flags.has('TAX_CODE') && !flags.has('NEW_VALUE')) box.checked=true;
      };
      updateBox();
      if (localHeaders && previous && !box.disabled) box.checked=true;
      const header=edit(row,'Nome nel file',previous?.header ?? localHeaders?.find(h=>same(h,c))?.header ?? suggestHeader(c.field,headers),63);
      header.setAttribute('aria-label','Nome nel file \u00b7 '+title);
      header.pattern='[a-z][a-z0-9_]{0,62}';
      const toggle=()=>{header.disabled=!box.checked; header.parentNode.hidden=!box.checked;};
      box.onchange=()=>{removed=!box.checked; toggle();};
      if (accept) accept.onchange=()=>{updateBox(true); toggle();};
      toggle();
      checks.push({c,box,header});
    });
    const catalog=group(rest,'Scheda di catalogo');
    const title=page.name.replace(/\.[^.]+$/,'').replace(/[_-]/g,' ').slice(0,200);
    const fields={
      title:edit(catalog,'Titolo',saved.title ?? title,200),
      description:edit(catalog,'Descrizione',saved.description ?? (f.meaning?title+' · '+f.meaning:title),4000,true),
      name:edit(catalog,'Nome nell’indirizzo internet',saved.name ?? slug(title),80),
      theme:select(catalog,'Tema',Object.fromEntries(Object.entries(f.themes).map(([id,title])=>{
        const description=f.themeDescriptions?.[id];
        return [id,description?title+' · '+description:title];
      })),saved.theme),
      office:select(catalog,'Ufficio',f.offices,saved.office),
      frequency:select(catalog,'Ogni quanto cambia?',f.frequencies,saved.frequency || 'IRREG')
    };
    add(fields.theme.parentNode,'small','Scegli uno dei 13 temi europei per i dati aperti.');
    fields.name.pattern='[a-z0-9]+(-[a-z0-9]+)*';
    add(catalog,'small','Usa lettere minuscole, numeri e trattini.');
    const address=add(catalog,'p');
    fields.name.oninput=()=>{address.textContent=destination(f.base,fields.name.value);};
    fields.name.oninput();
    const options={YES:'Sì',NO:'No',UNKNOWN:'Non so'};
    fields.territorial=select(catalog,'Descrive soprattutto dove si trovano le cose?',options,saved.territorial);
    // Without European categories in this installation there is nothing to declare.
    const declarable=Object.keys(f.categories).length>0;
    fields.hvd=select(catalog,'Rientra nei dati di elevato valore europei?',declarable?options:{NO:'No'},declarable?saved.hvd:'NO');
    fields.hvd.parentNode.hidden=!declarable;
    fields.category=select(catalog,'Categoria europea',f.categories,saved.category);
    add(catalog,'p','Se scegli «Non so», la risposta vale «No». Registro il dubbio nella pratica senza inviarlo all’ufficio.');
    fields.hvd.onchange=()=>{fields.category.parentNode.hidden=fields.category.disabled=fields.hvd.value!=='YES';};
    fields.hvd.onchange();
    const retained=new Map();
    if (rows.length) {
      const revising=group(rest,'Scelte sulle singole righe · '+rows.length);
      add(revising,'p',validity);
      for (const row of rows) {
        const name=seen.get(row.id);
        if (name) {
          retained.set(row.id,check(revising,(row.publish?'Includi':'Escludi')+' · '+name,true));
          if (!row.publish) add(revising,'small','Se togli la spunta a «Escludi» la scelta cambia. '+warning);
        }
      }
      if (retained.size) add(revising,'p','Togli la spunta per annullare una scelta. La riga sarà valutata di nuovo nella prossima bozza.');
      if (retained.size<rows.length) {
        add(revising,'p','Per le altre scelte, apri le pagine del file e delle righe escluse nella bozza.');
      }
    }
    const prepare=add(rest,'button','Prepara la bozza');
    ThsSession.command?.(prepare);
    editor={banner,prepare,read:()=>({seen,input:answersNow(),
      headers:checks.map(({c,header})=>({...key(c),header:header.value}))})};
    guide('internet',[publicationGap(),'Scegli che cosa pubblicare, poi premi «Prepara la bozza».'].filter(Boolean).join(' '),()=>body.querySelector('input:enabled,select:enabled') || prepare);
    prepare.type='submit';
    function update() {
      const some=answer==='SOME_ROWS';
      detail.hidden=rest.hidden=!(some && lists.length || answer==='THINGS' && !f.organization);
      official.hidden=which.disabled=!some;
      guidance.textContent=answer==='PERSON'?'La pubblicazione delle tabelle sulle persone è disattivata.':
        answer==='UNKNOWN'?'Non pubblico nulla. Puoi riprendere quando vuoi.':
        some && !lists.length?'Non c’è una colonna con un elenco ufficiale disponibile. La tabella non esce.':'';
    }
    update();
    form.noValidate=true;
    const errorsByField=new Map();
    columns.tabIndex=values.tabIndex=-1;
    function validate() {
      const missing=[];
      function checkField(field,text,invalid=!field.value.trim() || field.validity?.valid===false) {
        let note=errorsByField.get(field);
        if (!note && invalid) {
          note=add(field===columns?columns:field.parentNode,'small','','notice');
          note.id='internet-error-'+errorsByField.size;
          errorsByField.set(field,note);
          field.setAttribute('aria-describedby',note.id);
        }
        if (!note) return;
        note.hidden=!invalid;
        note.textContent=invalid?text:'';
        field.setAttribute('aria-invalid',String(!!invalid));
        if (invalid) missing.push([field,text]);
      }
      checkField(reason,'Scrivi perché puoi pubblicare queste righe.');
      if (!which.disabled) {
        checkField(which,'Scegli una colonna con elenco ufficiale.');
        const count=exclude.filter(([,box])=>box.checked).length;
        if (exclude.length) checkField(values,'Scegli quali voci lasciare fuori e quali tenere.',!count || count===exclude.length);
      }
      checkField(columns,'Scegli almeno una colonna.',!checks.some(x=>x.box.checked));
  // BEGIN OBJECT URL
      if (f.objectUrl) {
        checkField(columns,'Seleziona almeno una descrizione pubblica della riga con identità stabile.',
          !f.stableIdentity || !checks.some(x=>x.box.checked && x.c.describesRow));
      }
  // END OBJECT URL
      for (const {box,header} of checks) if (box.checked)
        checkField(header,'Controlla il nome della colonna nel file.');
  // BEGIN OBJECT URL
      if (f.objectUrl) for (const {box,header} of checks) if (box.checked && header.value==='object_url')
        checkField(header,'Il nome object_url è riservato. Scegli un altro nome.',true);
  // END OBJECT URL
      const prompts={title:'Scrivi il titolo.',description:'Scrivi la descrizione.',name:'Controlla il nome nell’indirizzo internet.',
        theme:'Scegli il tema.',office:'Scegli l’ufficio.',frequency:'Indica ogni quanto cambia la tabella.',
        territorial:'Indica se la tabella descrive dove si trovano le cose.',
        hvd:'Indica se sono dati di elevato valore europei.',category:'Scegli la categoria europea.'};
      for (const [key,field] of Object.entries(fields)) if (!field.disabled) checkField(field,prompts[key]);
      if (missing.length) {
        message(missing.map(([,text])=>text).join(' '));
        missing[0][0].focus();
        return false;
      }
      return true;
    }
    function answersNow() {
      const input=Object.fromEntries(Object.entries(fields).map(([k,v])=>[k,v.value]));
      input.answer=answer;
      input.reason=reason.value;
      if (answer==='SOME_ROWS' && lists[which.value]) {
        input.criterion=key(lists[which.value]);
        input.out=exclude.filter(([,b])=>b.checked).map(([id])=>id).sort();
      }
      input.columns=checks.filter(x=>x.box.checked).map(x=>({...key(x.c),header:x.header.value}));
      input.accepted=accepts.filter(x=>x.accept.checked &&
        (x.signal!=='FORMULA' || input.columns.some(col=>same(col,x.c))))
        .map(x=>({...key(x.c),signal:x.signal}));
      input.rows=rows.filter(row=>retained.get(row.id)?.checked!==false);
      return input;
    }
    form.onsubmit=e=>{
      e.preventDefault();
      if (rest.hidden || prepare.disabled || closed || updating || !validate()) return;
      sendRule(answersNow());
    };
  }
  function sendRule(input) {
    const kept=new Set(input.rows.map(row=>row.id));
    const previous=(page.input?.rows || []).filter(row=>!row.publish).map(row=>row.id);
    const removed=[...(page.removed || []),...previous].filter(id=>!kept.has(id));
    return command('prepare',{input,removed,draftVersion:page.draftVersion,baseHash:page.state.stateHash,baseNumber:page.state.number,visibilityHash:page.visibilityHash});
  }

  const downloads='Chiunque può scaricare i dati in CSV, JSON-LD e Turtle (TTL). Con «Togli da internet» puoi ritirare il file. Le copie già scaricate restano a chi le ha.';
  function destination(base,name) {
    return 'Con «Pubblica su internet» chiedi di pubblicare il file. '+
      (base && name?'Indirizzo previsto · '+base+'/'+name:'Indirizzo previsto non disponibile.')+' '+downloads;
  }
  function report(local) {
    const f=page.form, r=page.rule, d=page.state.draft, input=page.input;
    const blocker=d.status==='REFUSED'?explanation(d.code,d.notIncluded,true):
      d.status==='COMPUTING'?'Bozza in preparazione.':
      !Array.isArray(d.signals)?'Bozza incompleta, mancano gli avvisi.':
      !Number.isInteger(d.rows) || d.rows<0?'Non conosco il numero di righe.':
      !page.ready && d.rows>0?'Bozza non pronta.':'';
    if (blocker) {
      message(blocker);
      if (d.status==='REFUSED') guide('internet',blocker,decision(body,'Cambia',()=>choices()));
      else follow();
      return;
    }
    const label=s=>{const c=f.columns.find(c=>same(c,s)); return c ? caption(c) : 'Colonna riservata';};
    const emptyHeld=d.rows===0 && d.toDecide>0;
    const pending=d.toDecide>0;
    const partialWarning=pending?(d.toDecide===1?'1 riga su '+(d.rows+1)+' aspetta':d.toDecide+' righe su '+(d.rows+d.toDecide)+' aspettano')+
      ' la tua decisione. '+(d.rows===1?'Se pubblichi adesso ne esce solo 1.':d.rows?'Se pubblichi adesso ne escono solo '+d.rows+'.':''):'';
    if (pending) button(body,'Righe da decidere',()=>preview('HELD'),'primary');
    const summary=add(body,'section');
    add(summary,'h3',r.title);
    add(summary,'p',r.description);
    add(summary,'p',[f.themes[input.theme],f.offices[input.office],f.frequencies[input.frequency],f.license].join(' · '));
    add(summary,'p','Descrive soprattutto luoghi · '+(r.territorial?'sì':'no')+' · Dati di elevato valore · '+(r.hvd?f.categories[input.category]:'no'));
    add(summary,'p',destination(f.base,r.name));
    add(summary,'p',(input.answer==='THINGS'?'Una cosa o un luogo':'A volte una persona')+' · '+r.person.reason);
    if (input.criterion) {
      const entries=f.columns.find(c=>same(c,input.criterion))?.entries;
      add(summary,'p','Voci escluse · '+input.out.map(x=>entries?.[x]).join(', '));
    }
    add(summary,'p','Righe nel file · '+d.rows+' · Fuori · '+d.notIncluded+' · Da decidere · '+d.toDecide);
  // BEGIN OBJECT URL
    if (f.objectUrl) {
      add(summary,'p','Ogni riga inclusa avrà un indirizzo pubblico nella colonna object_url. Le righe escluse o in attesa non avranno un indirizzo nel file.');
      const linked=f.columns.filter(c=>c.open && !c.personal && !c.linkClosed && c.node!=='record'
        && r.columns.some(s=>same(c,s)));
      add(summary,'p',linked.length?'Collegamenti pubblici · '+linked.map(c=>[c.publicPath,caption(c)].filter(Boolean).join(' → ')).join(' · '):
        'Nessun collegamento ad altri oggetti nel file.');
    }
  // END OBJECT URL
    for (const c of r.columns) add(summary,'p',c.header+' · '+label(c));
    for (const s of d.signals) add(summary,'p',label(s)+' · '+(reasons[s.signal] || 'Da verificare')+' · '+s.rows);
    for (const c of d.unique) add(summary,'p',label(c)+' · Righe con un valore unico · '+c.rows);
    add(summary,'p','Celle non riconosciute che escono vuote · '+d.unread.reduce((n,c)=>n+c.rows,0));
    for (const c of d.unread) add(summary,'p',label(c)+' · '+c.rows);
    const seen=local?.seen || new Map();
    const decisions=new Map((local?.input.rows || input.rows || []).map(x=>[x.id,x]));
    if (page.removed?.length) add(summary,'p','Esclusioni tolte nella bozza · '+page.removed.length+'. Queste righe potranno uscire su internet.','notice');
    decision(summary,'Cambia',()=>{
      version++;
      choices(seen,[...decisions.values()],accepted);
    });
    decision(summary,'Rifiuta la bozza',()=>command('decide',{cardHash:page.cardHash,decision:'REJECT'}));
    if (input.rows?.length) {
      const yes=input.rows.filter(r=>r.publish).length;
      add(summary,'p','Scelte manuali · Sì '+yes+' · No '+(input.rows.length-yes)+'. Controllale nel file e fra le righe escluse.');
      add(summary,'p',validity);
    }
    const stage=add(body,'div');
    stage.setAttribute('aria-live','polite');
    const progress=add(body,'p');
    progress.setAttribute('role','status');
    const confirmArea=add(body,'div');
    let viewed=false,viewedOut=page.state.waiting?.code!=='EXCLUDED_ROWS_UNKNOWN',dirty=!!local?.dirty,position,version=0;
    const accepted=[...(local?.input.accepted || input.accepted || [])];
    reviewCurrent=true;
    reviewChoices=()=>({seen,dirty,position,input:{...input,accepted,rows:[...decisions.values()]}});
    reviewChoices.suspend=()=>{
      ++version;
      if (position) position.pending=true;
      stage.replaceChildren();
      progress.textContent='';
      confirmArea.replaceChildren();
    };
    function confirmFile() {
      confirmArea.replaceChildren();
      const next=dirty?'Premi «Aggiorna la bozza».':
        emptyHeld?'La bozza è vuota. Apri «Righe da decidere» e scegli almeno un sì.':
        !d.rows?'La bozza è vuota. Cambia le scelte per includere almeno una riga.':
        !viewedOut?'Apri «Righe escluse» prima di approvare.':
        !viewed?'Controlla «Vedi il file».':'Per approvare premi «Pubblica su internet».';
      const gap=publicationGap();
      if (reviewCurrent) guide('internet',gap?gap+' '+next:next,()=>[...body.querySelectorAll('button')].find(b=>next.includes('«'+b.textContent+'»')) || body);
      const state=gap || (page.state.published?'Il file è su internet.':'Il file non è ancora su internet.');
      if (reviewCurrent) message(pending && !dirty ? partialWarning+' '+(emptyHeld || !viewedOut || !viewed?next:'Apri «Righe da decidere».')+' '+state : state+' '+next);
      if (dirty) {
        add(confirmArea,'p','Prepara una nuova bozza per vedere le righe scelte.');
        decision(confirmArea,'Aggiorna la bozza',()=>sendRule({...input,accepted,rows:[...decisions.values()]}));
      } else if (d.rows>0 && viewed && viewedOut && page.ready) {
        add(confirmArea,'p','Puoi approvare fino al '+date(page.expires)+'.');
        add(confirmArea,'p',notice,'notice');
        decision(confirmArea,'Pubblica su internet',()=>{
          if (pending && !confirm(partialWarning+' Vuoi pubblicare comunque?')) return;
          return command('decide',{cardHash:page.cardHash,decision:'APPROVE'});
        },pending?'secondary':'');
      }
    }
    function table(parent,data,rows,part) {
      const held=part==='HELD';
      const box=add(parent,'div',undefined,'preview');
      box.tabIndex=0;
      box.setAttribute('role','region');
      box.setAttribute('aria-label',held?'Righe da decidere':'Anteprima delle righe');
      const grid=add(box,'table'), heading=add(add(grid,'thead'),'tr');
  // BEGIN OBJECT URL
      if (f.objectUrl) {
        add(heading,'th',data.header[0]);
        rows=rows.map(({values,...row})=>({...row,address:values[0],values:values.slice(1)}));
      }
  // END OBJECT URL
      for (const h of data.header.slice(1)) add(heading,'th',h);
      add(heading,'th',held?'Pubblicare?':'Motivo e scelta');
      const lines=add(grid,'tbody'), controls=[];
      for (const row of rows) {
        const tr=add(lines,'tr');
  // BEGIN OBJECT URL
        if (f.objectUrl) {
          add(tr,'td',row.id);
          const address=add(tr,'td');
          if (part==='FILE') {
            const link=add(address,'a',row.address);
            link.href=row.address;
            link.rel='noreferrer noopener';
            link.target='_blank';
          }
        }
  // END OBJECT URL
        for (const value of row.values) add(tr,'td',value ?? '');
        const cell=add(tr,'td');
        const name=row.values.filter(x=>x!=null && x!=='').join(' · ').slice(0,160) || 'senza valori visibili';
        const choice=decisions.get(row.id);
        const manual=choice && (!choice.publish || choice.valueHash===row.valueHash);
        if (!held) {
          const out=part==='OUT';
          if (manual && choice.publish!==out) {
            seen.set(row.id,name);
            add(cell,'p',out?'Esclusa per scelta manuale (no).':'Inclusa per scelta manuale (sì).');
            add(cell,'small',out?'Se togli «Escludi» la scelta cambia. '+warning:'Se annulli la scelta, la riga sarà valutata di nuovo nella prossima bozza.');
            const reset=decision(cell,'Riesamina la riga',()=>{
              decisions.delete(row.id);
              dirty=true;
              ThsSession.limit(reset,true);
              add(cell,'p',out?warning:'Scelta annullata. La riga sarà valutata di nuovo.');
              confirmFile();
            });
            reset.setAttribute('aria-label','Riesamina la riga · '+name);
          } else if (out && row.valueHash===null) {
            add(cell,'p','Riga non trovata in questo caricamento.');
          } else if (out && input.criterion) {
            add(cell,'p','Esclusa dal criterio sull’elenco ufficiale. Per modificare il criterio scegli «Cambia».');
          } else add(cell,'p',out?'Esclusa dalla regola della bozza.':'Inclusa dalla regola della bozza.');
          if (!out) {
            const exclude=decision(cell,'Lascia fuori',()=>{
              seen.set(row.id,name);
              decisions.set(row.id,{id:row.id,valueHash:row.valueHash,publish:false});
              dirty=true;
              cell.replaceChildren();
              add(cell,'p','Riga da lasciare fuori nella prossima bozza.');
              confirmFile();
            });
            exclude.setAttribute('aria-label','Lascia fuori · '+name);
            if (choice?.publish===false) {
              ThsSession.limit(exclude,true);
              add(cell,'p','Riga da lasciare fuori nella prossima bozza.');
            }
          }
          continue;
        }
        for (const s of row.signals) add(cell,'small',label(s)+' · '+(reasons[s.signal] || 'Da verificare'));
        const pick=select(cell,'Riga '+name,{YES:'Sì',NO:'No'},manual?choice.publish?'YES':'NO':'');
        pick.onchange=()=>{
          seen.set(row.id,name);
          if (!pick.value) decisions.delete(row.id);
          else decisions.set(row.id,{id:row.id,valueHash:row.valueHash,publish:pick.value==='YES'});
          dirty=true;
          confirmFile();
        };
        controls.push(pick);
      }
      if (held && !rows.some(row=>row.signals.some(s=>s.signal==='TAX_CODE'))) {
        for (const [value,text] of [['YES','Tutte sì'],['NO','Tutte no']])
          decision(parent,text,()=>controls.forEach(p=>{p.value=value;p.onchange();}));
      }
    }
    async function preview(part,cursor=null,positions=new Set(),skipped=0,fromStart=cursor===null) {
      const v=++version;
      const turn=generation;
      position={part,cursor,positions:new Set(positions),skipped,fromStart,pending:true};
      if (!cursor) stage.replaceChildren();
      stage.inert=true;
      progress.textContent=skipped?'Pagina vuota. Continuo a leggere la bozza…':'Sto leggendo la bozza…';
      try {
        const current=()=>v===version && turn===generation && !closed;
        const data=await request('preview',{cardHash:page.cardHash,draftHash:d.draftHash,part,cursor},false,false,{
          current,onPause(){if (current()) progress.textContent='Anteprima incompleta. Riprovo automaticamente a leggere questa pagina.';}
        });
        if (v!==version || turn!==generation) return;
        position.pending=false;
  // BEGIN OBJECT URL
        if (f.objectUrl && (data.header[0]!=='id' || data.header[1]!=='object_url'
            || part==='FILE' && fromStart && !data.items.length && !data.nextCursor
            || data.items.some(row=>part==='FILE'?!row.values[0]?.startsWith(f.base+'/'):row.values[0]!==''))) throw 409;
  // END OBJECT URL
        if (data.draftHash!==d.draftHash || (data.nextCursor && positions.has(data.nextCursor))) throw 409;
        if (data.nextCursor) positions.add(data.nextCursor);
        if (!data.items.length && data.nextCursor && skipped<8) {
          return preview(part,data.nextCursor,positions,skipped+1,fromStart);
        }
        progress.textContent='';
        stage.inert=false;
        stage.replaceChildren();
        if (skipped) add(stage,'p','Lettura continuata dopo una pagina vuota.');
        errors?.replaceChildren();
        add(stage,'h3',({FILE:'Il file che uscirà',HELD:'Righe da decidere',OUT:'Righe escluse dalla regola o dalla tua scelta'})[part]);
        if (!data.items.length) add(stage,'p',data.nextCursor
          ? 'Nessuna riga visibile in questa pagina. Continua con la pagina successiva.'
          : cursor ? 'Nessun’altra riga visibile.' : 'Nessuna riga.');
        else if (part==='HELD') {
          add(stage,'p',validity+' I pulsanti di gruppo valgono per questa pagina.');
          const groups=new Map();
          for (const item of data.items) {
            const name=item.signals.map(s=>reasons[s.signal]).sort().join(' · ');
            if (!groups.has(name)) groups.set(name,[]);
            groups.get(name).push(item);
          }
          const shown=new Set();
          for (const [name,rows] of groups) {
            add(stage,'h4',name);
            for (const s of rows.flatMap(row=>row.signals)) {
              if (s.signal!=='NAME_SHAPE') continue;
              const matches=a=>same(a,s) && a.signal===s.signal;
              const column=f.columns.find(c=>same(c,s));
              if (!column || shown.has(column) || !page.signals?.some(matches)) continue;
              shown.add(column);
              const box=group(stage,'Colonna «'+label(s)+'»');
              const accept=check(box,'Questa colonna contiene nomi di luoghi o di cose, non di persone',accepted.some(matches));
              add(box,'p','Vale per tutta la colonna, anche per i valori nuovi. Gli altri avvisi restano da controllare.');
              accept.onchange=()=>{
                const index=accepted.findIndex(matches);
                if (accept.checked && index<0) accepted.push({...key(s),signal:s.signal});
                if (!accept.checked && index>=0) accepted.splice(index,1);
                dirty=true;
                confirmFile();
              };
            }
            table(stage,data,rows,part);
          }
        } else if (part==='OUT') {
          const missing=data.items.filter(row=>row.valueHash===null);
          const current=data.items.filter(row=>row.valueHash!==null);
          if (missing.length) {
            add(stage,'h4','Escluse prima, non trovate in questo caricamento');
            table(stage,data,missing,part);
          }
          if (current.length) {
            if (missing.length) add(stage,'h4','Escluse in questo caricamento');
            table(stage,data,current,part);
          }
        } else table(stage,data,data.items,part);
        if (part==='OUT' && !input.rows?.length) add(stage,'p',validity);
        if (data.nextCursor) {
          progress.textContent='Anteprima incompleta. Ci sono altre righe da verificare.';
          button(stage,'Pagina successiva',()=>preview(part,data.nextCursor,positions,0,fromStart));
        }
        if (part==='FILE' && fromStart && (data.items.length || !data.nextCursor)) viewed=true;
        if (part==='OUT' && fromStart && (data.items.length || !data.nextCursor)) viewedOut=true;
        confirmFile();
      } catch (e) {
        if (v!==version || turn!==generation) return;
        progress.textContent='';
        stage.inert=false;
        if (!cursor || e===409) stage.replaceChildren();
        confirmArea.replaceChildren();
        viewed=false;
        confirmFile();
        failure(e,()=>preview(part,cursor,positions,skipped,fromStart),()=>choices(seen,[...decisions.values()],accepted));
      }
    }
    for (const [part,name] of [['FILE','Vedi il file'],['HELD','Righe da decidere'],['OUT','Righe escluse']]) {
      if (part==='HELD' && pending) continue;
      button(summary,name,()=>preview(part));
    }
    confirmFile();
    if (local?.position) {
      const {part,cursor,positions,skipped,fromStart}=local.position;
      preview(part,cursor,positions,skipped,fromStart);
    }
    else preview(emptyHeld?'HELD':'FILE');
  }

  function follow() {
    guide('publishing',page?.stopping?'Verifico la rimozione da internet.':'Verifico la pubblicazione su internet.');
    const normal=Math.min(30000,2000+polls++*1000);
    timer=setTimeout(()=>refresh(),ThsSession.pollDelay?.('internet:'+slot,normal) ?? normal);
  }
  // Refresh the protective action and the edition link independently of unsaved choices.
  let shownFile;
  function fileActions(page,keep=false) {
    const state=page.state;
    const key=JSON.stringify([page.publishing,page.stopping,state?.status,state?.published]);
    if (keep && shownFile===key) return;
    shownFile=key;
    errors=null;
    actions.replaceChildren();
    area.hidden=false;
    const publicFile=state?.published;
    const active=['ACTIVE','HELD'].includes(state?.status);
    if (!page.stopping && (publicFile || state?.status==='ACTIVE' || page.publishing))
      button(actions,'Togli da internet',stop,'danger');
    button(actions,'Aggiorna lo stato',()=>{if (!sending) return refresh(false,true);})
      .setAttribute('aria-label','Aggiorna lo stato della pubblicazione su internet');
    if (page.history.length) {
      const history=add(actions,'details');
      add(history,'summary','Storia delle modifiche');
        if (page.historyTruncated) add(history,'p','Sono mostrate solo le ultime 100 modifiche.');
      for (const item of page.history) add(history,'p',[date(item.at),item.actor==='UDP'?'Servizio dati':item.actor,
        labels[item.kind] || 'Modifica',item.reviewOffice?'Dubbio registrato nella pratica':''].filter(Boolean).join(' · '));
    }
    if (active && publicFile) {
      add(actions,'p',downloads);
      // Only this management link gets a per-edition cache key. Keep the public address for sharing.
      const published=new Date(publicFile.publishedAt);
      const dated=Number.isFinite(published.getTime());
      if (publicFile.url.startsWith('https://')) {
        const link=add(actions,'a',publicFile.url);
        const separator=publicFile.url.includes('?')?'&':'?';
        link.href=publicFile.url+(dated?separator+new URLSearchParams({edizione:publicFile.publishedAt}):'');
      }
      const fields=online(page)?.map(c=>{
        const field=page.form?.columns.find(s=>same(s,c))?.field;
        return field && field!==c.header ? field+' ('+c.header+')' : c.header;
      });
      if (dated && fields) {
        const time=published.toLocaleTimeString('it-IT',{timeZone:'Europe/Rome',hour:'2-digit',minute:'2-digit'});
        add(actions,'p','Aggiornato alle '+time+', '+fields.length+(fields.length===1?' colonna':' colonne')+
          '. Il link può mostrare la versione precedente per circa un minuto.');
      }
      add(actions,'p','Ultima edizione · '+date(publicFile.publishedAt)+' · Righe pubblicate · '+publicFile.rows+
        (fields?' · Colonne nel file · '+fields.join(', '):''));
    }
  }
  function show(editing,local) {
    reviewChoices=null;
    body.replaceChildren();
    fileActions(page);
    const state=page.state;
    const publicFile=state?.published;
    const active=['ACTIVE','HELD'].includes(state?.status);
    const behind=publicationGap();
    if (page.verifying) {
      message(page.stopping?'Rimozione in corso. Attendo la conferma.':
        page.reason && !['SERVICE','DATABASE'].includes(page.reason)?
          'Il servizio dati non accetta la richiesta. Riprovo da solo ogni 15 minuti. Se continua, chiedi assistenza.':
          'Verifica in corso. Attendo la risposta del servizio dati.');
      follow();
      return;
    }
    if (state?.waiting) add(actions,'p',explanation(state.waiting.code,state.waiting.rows),'notice');
    // The owner also sets "publishing" on an already published file to make removal available.
    if (page.waiting || page.pending || page.stopping) {
      message(page.stopping?'Rimozione in corso. Attendo la conferma.':page.pending?
        'Attendo la conferma del servizio dati.':'Attendo la verifica dei significati e della visibilità.');
      follow();
      return;
    }
    polls=0;
    ThsSession.pollDelay?.('internet:'+slot,null);
    message(page.result==='REFUSED'?'La richiesta non è stata applicata. Il file già su internet non è cambiato. Rivedi le scelte.':
      behind || (active?(publicFile?'Il file è su internet.':'Il file è in aggiornamento.'):
      state.status==='STOPPED'?'Il file è stato tolto da internet.':'Il file non è ancora su internet. Prepara la bozza, poi approvala con «Pubblica su internet».'));
    if (!page.form) return guide('done');
    if (local) return choices(local.seen,local.input.rows,local.input.accepted,local);
    if (page.form.person || editing) return choices();
    if (page.cardHash) return report();
    if (state.draft?.status==='REFUSED') add(body,'p',explanation(state.draft.code,state.draft.notIncluded,true),'notice');
    if (active && state.waiting && page.input) decision(body,'Rivedi le righe',()=>sendRule(page.input));
    if (active) {
      if (behind) {
        const update=decision(actions,'Aggiorna il file su internet',()=>editor ? editor.prepare.focus() : choices(),'primary');
        guide('internet',behind+' Premi «Aggiorna il file su internet».',update);
      }
      const edit=decision(body,'Cambia',()=>choices());
      if (!behind) guide('internet','Il file è su internet. Per modificarlo premi «Cambia».',edit);
      for (const c of page.form.columns) {
        if (missing(c)) add(body,'p',caption(c)+' · Ora pubblica, non ancora nel file su internet');
        if (!c.open && c.iri!=='urn:ouf:csv:local-key:v1') {
          const row=add(body,'div');
          add(row,'strong',caption(c));
          opening(row,c);
        }
      }
    }
    else {
      choices();
      // Nothing is waiting for the person: the internet is a further choice.
      if (!state.draft && !page.result) guide('internet','I dati sono già consultabili. Se vuoi metterli anche su internet, scegli qui sotto e premi «Prepara la bozza».',editor?.prepare);
    }
  }
  // Only a confirmed navigation or a successful command may replace that exact form.
  async function refresh(editing=false,force=false,replace=null,afterWrite=false) {
    if (removing || posting || closed) return;
    clearTimeout(timer);
    // A browser timer cannot span the full Retry-After window.
    const remaining=readAfter-Date.now();
    if (remaining>0) {
      timer=setTimeout(()=>refresh(editing,force,replace,afterWrite),Math.min(remaining,2147483647));
      return;
    }
    const turn=++generation;
    checking=true;
    reviewCurrent=false;
    guide('reading','Verifico lo stato della pubblicazione su internet.');
    try {
      const {data,actor}=await request(null,null,force,afterWrite);
      if (turn!==generation) return;
      checking=false;
      const returning=suspended;
      suspended=false;
      area.inert=false;
      if (returning && (!actor || actor!==reviewActor)) {
        editor=reviewChoices=updating=null;
        body.replaceChildren();
        actions.replaceChildren();
      }
      bindRemoval(actor);
      if (removal) {
        if (!actor || actor!==reviewActor || data.cardHash!==page?.cardHash ||
            data.visibilityHash!==page?.visibilityHash) reviewChoices=null;
        reviewActor=actor;
        page=data;
        return resumeStop();
      }
      if (page && (data.state?.status!==page.state?.status || !!data.state?.published!==!!page.state?.published ||
          data.result!==page.result || !!data.publishing!==!!page.publishing ||
          !!data.stopping!==!!page.stopping || !!data.pending!==!!page.pending)) exposureChanged();
      if (page && actor===reviewActor && !removal && (editor || reviewChoices)) {
        page.csrfToken=data.csrfToken;
        page.csrfHeader=data.csrfHeader;
        fileActions(data,!returning);
      }
      if (updating) {
        if (actor!==reviewActor || !actor) {
          updating=null;
          guide('unknown');
          if (editor) changed('È cambiato l’accesso alla pratica.',true);
          return;
        }
        // The forced read schedules verification. Only the subsequent full page carries the new hashes.
        if (data.verifying || data.pending || data.waiting || !data.form || !data.visibilityHash) {
          if (!editor) body.replaceChildren();
          return follow();
        }
        const {rejected,back,input}=updating;
        const local=editor?.read() || reviewChoices?.() || (input && {input});
        const visibilityChanged=data.visibilityHash!==page.visibilityHash;
        const expired=page.expires && Date.parse(page.expires)<=Date.now();
        updating=null;
        editor=null;
        page=data;
        show(back,local);
        if (rejected) {
          const cause=visibilityChanged?'La visibilità delle colonne è cambiata.':expired?'La bozza è scaduta.':'La bozza è cambiata.';
          const text=cause+' Il file già su internet non è cambiato. Controlla le scelte e premi «Prepara la bozza».';
          message(text,true);
          guide(editor?'internet':'unknown',text,editor?.prepare);
        } else if (back) get('internet-status').focus();
        return;
      }
      if (editor && editor!==replace && actor===reviewActor && unsent.has('prepare') && data.cardHash &&
          JSON.stringify(editor.read().input)===JSON.stringify(data.input) &&
          data.cardHash!==page.cardHash && !data.pending && !data.waiting && !data.verifying) {
        unsent.delete('prepare');
        page=data;
        editor=null;
        return show(false);
      }
      if (editor && editor!==replace) {
        errors?.replaceChildren();
        if (actor!==reviewActor) {
          guide('stale');
          changed('È cambiato l’accesso alla pratica.',true);
        } else if (data.waiting || data.verifying || data.pending || data.stopping) {
          return follow();
        } else if (data.draftVersion!==page.draftVersion || data.visibilityHash!==page.visibilityHash ||
            data.state?.stateHash!==page.state?.stateHash || data.cardHash!==page.cardHash ||
            data.state?.number!==page.state?.number || data.state?.status!==page.state?.status ||
            JSON.stringify(data.signals)!==JSON.stringify(page.signals) ||
            !data.form) {
          guide('stale','La pubblicazione è cambiata. Controlla lo stato aggiornato prima di proseguire.');
          changed('Lo stato della pubblicazione è cambiato.',true);
        } else {
          page=data;
          editor.prepare.disabled=false;
          guide('internet','Controlla le scelte, poi premi «Prepara la bozza».',editor.prepare);
        }
        return;
      }
      // A status read must not discard unsent decisions on individual rows.
      const review=reviewChoices && (!sending || afterWrite) && !editing && actor===reviewActor ? reviewChoices() : null;
      const sameDraft=review && data.cardHash && data.cardHash===page.cardHash &&
        data.visibilityHash===page.visibilityHash && data.ready;
      if (review?.dirty && (data.pending || data.verifying || data.waiting || data.stopping)) {
        if (!sameDraft) body.replaceChildren();
        return follow();
      }
      if (sameDraft &&
          !data.verifying && !data.waiting && !data.pending && !data.stopping) {
        reviewCurrent=true;
        page=data;
        if (returning || review.position?.pending) {
          body.replaceChildren();
          fileActions(page);
          return report(review);
        }
        errors?.replaceChildren();
        guide('internet','Verifica le scelte sulle righe e la bozza.',body);
        return;
      }
      editor=null;
      reviewActor=actor;
      page=data;
      show(editing,review?.dirty?review:null);
    } catch (e) {
      if (turn!==generation) return;
      checking=false;
      if ([401,403,404].includes(e)) {
        guide(e===404?null:'unknown');
        if (e===404) editor=reviewChoices=reviewActor=updating=null;
        if (editor) return changed('Non hai più accesso alla pratica.',true);
        area.hidden=true;
        body.replaceChildren();
        actions.replaceChildren();
      } else {
        if (suspended) return guide('unknown','Non riesco a verificare la pubblicazione. Aggiorna lo stato.');
        area.hidden=false;
        failure(e,()=>refresh(editing,force));
        if ((ThsSession.temporary(e) || ['TypeError','TimeoutError'].includes(e?.name))) {
          guide('retry');
          const delay=Math.max(readAfter-Date.now(),ThsSession.backoff?.(polls) || 5000);
          polls++;
          timer=setTimeout(()=>refresh(editing,force,replace),Math.min(delay,2147483647));
        } else guide('unknown');
      }
    }
  }
  ThsSession.monitor?.(()=>{
    if (!posting && !removing && Date.now()>=readAfter) return refresh();
  },{independent:true,suspend(status){
    ++generation;
    clearTimeout(timer);
    suspended=true;
    reviewCurrent=false;
    area.hidden=area.inert=true;
    get('internet-status').textContent='';
    if (!editor) reviewChoices?.suspend();
    if (status) {
      body.replaceChildren();
      actions.replaceChildren();
      reviewChoices=editor=updating=null;
    }
  }});
  refresh();
})();
