'use strict';
(() => {
  const practice = new URLSearchParams(location.search).get('practice');
  const get = id => document.getElementById(id);
  const area = get('open-data'), body = get('internet-body'), actions = get('internet-actions');
  if (!practice || !area) return;
  const endpoint = 'api/open-data';
  const notice = 'Da questo momento chiunque può scaricare questi dati. Potrai toglierli da internet, ma non dalle copie già scaricate. A ogni caricamento il file si aggiorna da solo. Ti chiederò di nuovo se: compare una riga che sembra riguardare una persona, cambiano le colonne, o il caricamento è molto diverso dal solito.';
  const reasons = {
    TAX_CODE:'Possibile codice fiscale', IBAN:'Possibile conto bancario', EMAIL:'Possibile indirizzo di posta elettronica',
    PHONE:'Possibile numero di telefono', PLATE:'Possibile targa', NAME_SHAPE:'Possibile nome e cognome',
    NEW_VALUE:'Manca una voce conosciuta dell’elenco ufficiale', HEADER:'Il nome della colonna suggerisce un dato personale',
    LOCATION:'Può essere la casa di qualcuno?',
    FORMULA:'Aperto con un foglio elettronico, questo testo può diventare una formula. Va bene così?'
  };
  const labels = {PREPARE:'Bozza richiesta', PREPARE_DONE:'Richiesta ricevuta', APPROVE:'Pubblicazione richiesta',
    APPROVE_DONE:'Pubblicazione confermata', REJECT:'Bozza rifiutata', STOP:'Rimozione richiesta',
    STOP_DONE:'Rimozione confermata', REFUSED:'Richiesta non applicata'};
  function explanation(code, n) {
    return ({
      EXCLUDED_ROWS_UNKNOWN:'Avevi lasciato fuori '+n+' righe che nel nuovo caricamento non riconosco. Controlla se ci sono ancora, prima che il file esca.',
      COLUMNS_CHANGED:'Le colonne sono cambiate. Rivedi la scelta.',
      INVALID_OPEN_DATA_RULE:'Una delle scelte approvate non è più valida. Rivedi la scheda.',
      COLUMN_NOT_OPEN:'Una colonna è riservata. Toglila dalla scelta.',
      LOCATION_NOT_ACCEPTED:'Controlla se le posizioni possono indicare la casa di qualcuno.',
      EMPTY:'Il nuovo caricamento non contiene righe.',
      TOO_MANY_HELD:'Ci sono troppe righe da decidere ('+n+'). Il file precedente resta su internet.',
      ROWS_TO_DECIDE:'Righe da decidere · '+n+'. Le altre sono state aggiornate.'
    })[code] || 'Non sono riuscito a preparare il file. Le tue scelte vanno bene. Puoi riprovare.';
  }
  const key = c => ({node:c.node,iri:c.iri});
  const same = (a,b) => a?.node===b.node && a.iri===b.iri;
  const date = t => new Date(t).toLocaleString('it-IT');
  const slug = s => s.normalize('NFD').replace(/[\u0300-\u036f]/g,'').toLowerCase()
    .replace(/[^a-z0-9]+/g,'-').slice(0,80).replace(/^-|-$/g,'');
  let page, timer, polls=0, generation=0, sending=false, removing=false;
  const message = (s,focus=false) => {
    const status=get('internet-status');
    status.textContent=s;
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
    return error===409?'La bozza è cambiata o è scaduta. Rivedi le risposte e prepara una nuova bozza.':
      error===422?'Controlla la risposta sulle persone, il motivo, i segnali e i nomi delle colonne.':
      error===403?'Non puoi modificare questa pubblicazione.':
      error===413?'La scelta è troppo grande. Riduci il numero di righe da decidere.':
      'Non ho ricevuto conferma. Aggiorna lo stato prima di riprovare.';
  }
  async function request(action,data) {
    const response=await ThsSession.fetch(endpoint+(action?'/'+action:'?'+new URLSearchParams({practice})),{
      method:action?'POST':'GET',cache:'no-store',redirect:'error',signal:AbortSignal.timeout(30000),
      ...(action?{headers:{'Content-Type':'application/json',[page.csrfHeader]:page.csrfToken},
        body:JSON.stringify({practice,...data})}:{})});
    if (!response.ok) throw response.status;
    return response.json();
  }
  const unsent=new Map();
  async function command(action,data={}) {
    const stop=action==='stop';
    if (removing || sending && !stop) return;
    if (stop && !confirm('Vuoi togliere il file da internet? Chi lo ha scaricato conserva la copia.')) return;
    removing=stop;
    sending=true;
    body.inert=true;
    clearTimeout(timer);
    const turn=++generation;
    message(stop?'Sto chiedendo di togliere il file.':'Sto salvando le tue scelte.',true);
    try {
      const intent=JSON.stringify(data);
      const old=unsent.get(action);
      const id=old?.intent===intent?old.id:crypto.randomUUID();
      unsent.set(action,{intent,id});
      await request(action,{commandId:id,...data});
      unsent.delete(action);
      if (turn===generation) {
        polls=0;
        await refresh();
      }
    } catch (e) {
      if (turn===generation) {
        message(problem(e),true);
        if (e===409) button(actions,'Rivedi le risposte',()=>refresh(true));
      }
    } finally { if (stop || !removing) { sending=false; removing=false; body.inert=false; } }
  }

  function choices() {
    body.replaceChildren();
    const f=page.form, saved=page.input || {}, signals=page.signals || [];
    if (f.person) {
      add(body,'p','Questa tabella riguarda persone. La pubblicazione su internet di queste tabelle è disattivata.');
      return;
    }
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
      exclude=Object.entries(list.entries).map(([id,label])=>[id,check(values,label,same(saved.criterion,list) && saved.out?.includes(id))]);
    }
    entries();
    which.onchange=entries;
    const rest=add(form,'div');
    const columns=group(rest,'Quali colonne vuoi far uscire?');
    add(columns,'p','Le colonne riservate non escono. Anche un segnale in una colonna riservata può fermare una riga.');
    const checks=[], accepts=[];
    f.columns.forEach((c,i)=>{
      const row=add(columns,'div',undefined,'column');
      const available=c.open && !c.personal;
      const local=c.iri==='urn:ouf:csv:local-key:v1';
      const flags=new Set(signals.filter(s=>same(s,c)).map(s=>s.signal));
      if (available && c.warning) flags.add('HEADER');
      if (available && c.location) flags.add('LOCATION');
      const previous=saved.columns?.find(s=>same(s,c));
      const title=c.label && c.label!==c.field?c.field+' · '+c.label:c.field;
      const box=check(row,title,available && !flags.size && (!!previous || !saved.columns && !c.previousWarning));
      if (available && c.previousWarning && !flags.size)
        add(row,'small','Al caricamento alcuni valori hanno richiesto una verifica. Controlla la colonna prima di sceglierla.');
      box.disabled=!available;
      if (!available && !local) add(row,'small',c.personal?'Riguarda una persona. Non può uscire.':'Riservata. Non esce.');
      const needed=[];
      for (const signal of flags) {
        add(row,'small',reasons[signal] || 'Segnale da verificare');
        if (signal==='TAX_CODE' || signal==='NEW_VALUE') {
          add(row,'small','Decidi una riga alla volta nell’anteprima. Le altre restano fuori.');
          continue;
        }
        const accepted=saved.accepted?.some(a=>same(a,c) && a.signal===signal);
        const prompt=local?'È un numero di pratica o di inventario, non un dato di una persona?':'Ho guardato: non è un dato di una persona.';
        const accept=check(row,prompt+' Anche i valori nuovi di questa colonna '+(available?'usciranno':'non fermeranno le righe')+' senza che te lo chieda.',!!accepted);
        accepts.push({c,signal,accept});
        needed.push(accept);
      }
      if (!available) return;
      const updateBox=()=>{
        box.disabled=needed.some(a=>!a.checked);
        if (box.disabled) box.checked=false;
      };
      for (const a of needed) a.onchange=updateBox;
      updateBox();
      if (previous && !box.disabled && !flags.has('TAX_CODE') && !flags.has('NEW_VALUE')) box.checked=true;
      const header=edit(row,'Nome nel file',previous?.header || ('c'+(i+1)+'_'+slug(c.field).replaceAll('-','_')).slice(0,63),63);
      header.pattern='[a-z][a-z0-9_]{0,62}';
      const toggle=()=>{header.disabled=!box.checked; header.parentNode.hidden=!box.checked;};
      box.onchange=toggle;
      for (const a of needed) a.onchange=()=>{updateBox(); toggle();};
      toggle();
      checks.push({c,box,header});
    });
    const catalog=group(rest,'Scheda di catalogo');
    const title=page.name.replace(/\.[^.]+$/,'').replace(/[_-]/g,' ').slice(0,200);
    const fields={
      title:edit(catalog,'Titolo',saved.title || title,200),
      description:edit(catalog,'Descrizione',saved.description || (f.meaning?title+' · '+f.meaning:title),4000,true),
      name:edit(catalog,'Nome nell’indirizzo internet',saved.name || slug(title),80),
      theme:select(catalog,'Tema',f.themes,saved.theme),
      office:select(catalog,'Ufficio',f.offices,saved.office),
      frequency:select(catalog,'Ogni quanto cambia?',f.frequencies,saved.frequency || 'IRREG')
    };
    fields.name.pattern='[a-z0-9]+(-[a-z0-9]+)*';
    add(catalog,'small','Usa lettere minuscole, numeri e trattini.');
    const address=add(catalog,'p');
    fields.name.oninput=()=>{address.textContent=f.base+'/'+fields.name.value;};
    fields.name.oninput();
    const options={YES:'Sì',NO:'No',UNKNOWN:'Non so'};
    fields.territorial=select(catalog,'Descrive soprattutto dove si trovano le cose?',options,saved.territorial);
    fields.hvd=select(catalog,'Rientra nei dati di elevato valore europei?',options,saved.hvd);
    fields.category=select(catalog,'Categoria europea',f.categories,saved.category);
    add(catalog,'p','Se scegli «Non so», considero la risposta come «No» e registro una richiesta di verifica per '+f.reviewOffice+'.');
    fields.hvd.onchange=()=>{fields.category.parentNode.hidden=fields.category.disabled=fields.hvd.value!=='YES';};
    fields.hvd.onchange();
    const retained=new Map();
    if (saved.rows?.length) {
      const revising=add(rest,'details');
      add(revising,'summary','Scelte sulle singole righe · '+saved.rows.length);
      add(revising,'p','Togli la spunta per riesaminare una riga nella prossima bozza.');
      for (const r of saved.rows)
        retained.set(r.id,check(revising,(r.publish?'Includi':'Escludi')+' · '+r.id,true));
    }
    const prepare=add(rest,'button','Prepara la bozza');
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
    form.onsubmit=e=>{
      e.preventDefault();
      if (rest.hidden) return;
      const input=Object.fromEntries(Object.entries(fields).map(([k,v])=>[k,v.value]));
      input.answer=answer;
      input.reason=reason.value;
      if (answer==='SOME_ROWS') {
        input.criterion=key(lists[which.value]);
        input.out=exclude.filter(([,b])=>b.checked).map(([id])=>id).sort();
        if (!input.out.length || input.out.length===exclude.length) return message('Scegli quali voci lasciare fuori e quali tenere.',true);
      }
      input.columns=checks.filter(x=>x.box.checked).map(x=>({...key(x.c),header:x.header.value}));
      input.accepted=accepts.filter(x=>x.accept.checked &&
        (x.signal!=='FORMULA' || input.columns.some(col=>same(col,x.c))))
        .map(x=>({...key(x.c),signal:x.signal}));
      input.rows=(saved.rows || []).filter(r=>retained.get(r.id).checked);
      if (!input.columns.length) return message('Scegli almeno una colonna.',true);
      sendRule(input);
    };
  }
  function sendRule(input) {
    return command('prepare',{input,baseHash:page.state.stateHash,baseNumber:page.state.number,visibilityHash:page.visibilityHash});
  }

  function report() {
    const f=page.form, r=page.rule, d=page.state.draft, input=page.input;
    const label=s=>{const c=f.columns.find(c=>same(c,s)); return c?.label || c?.field || 'Colonna riservata';};
    const summary=add(body,'section');
    add(summary,'h3',r.title);
    add(summary,'p',r.description);
    add(summary,'p',[f.themes[input.theme],f.offices[input.office],f.frequencies[input.frequency],f.license].join(' · '));
    add(summary,'p','Descrive soprattutto luoghi · '+(r.territorial?'sì':'no')+' · Dati di elevato valore · '+(r.hvd?f.categories[input.category]:'no'));
    add(summary,'p','Indirizzo finale · '+f.base+'/'+r.name);
    add(summary,'p',(input.answer==='THINGS'?'Una cosa o un luogo':'A volte una persona')+' · '+r.person.reason);
    if (input.criterion) {
      const entries=f.columns.find(c=>same(c,input.criterion))?.entries;
      add(summary,'p','Voci escluse · '+input.out.map(x=>entries?.[x]).join(', '));
    }
    add(summary,'p','Righe nel file · '+d.rows+' · Fuori · '+d.notIncluded+' · Da decidere · '+d.toDecide);
    for (const c of r.columns) add(summary,'p',c.header+' · '+label(c));
    for (const s of d.signals) add(summary,'p',label(s)+' · '+(reasons[s.signal] || 'Da verificare')+' · '+s.rows);
    for (const c of d.unique) add(summary,'p',label(c)+' · Righe con un valore unico · '+c.rows);
    add(summary,'p','Celle non riconosciute che escono vuote · '+d.unread.reduce((n,c)=>n+c.rows,0));
    for (const c of d.unread) add(summary,'p',label(c)+' · '+c.rows);
    if (!page.ready) add(summary,'p','Controlla i segnali prima di approvare. Cambia la scelta e prepara di nuovo la bozza.','notice');
    button(summary,'Cambia',choices);
    button(summary,'Rifiuta la bozza',()=>command('decide',{cardHash:page.cardHash,decision:'REJECT'}));
    const stage=add(body,'div');
    stage.setAttribute('aria-live','polite');
    const decisions=new Map((input.rows || []).map(x=>[x.id,x]));
    const confirmArea=add(body,'div');
    let viewed=false,dirty=false,version=0;
    function confirmFile() {
      confirmArea.replaceChildren();
      if (dirty) {
        add(confirmArea,'p','Prepara una nuova bozza per vedere le righe scelte.');
        button(confirmArea,'Aggiorna la bozza',()=>sendRule({...input,rows:[...decisions.values()]}));
      } else if (viewed && page.ready) {
        add(confirmArea,'p','Puoi approvare fino al '+date(page.expires)+'.');
        add(confirmArea,'p',notice,'notice');
        button(confirmArea,'Pubblica su internet',()=>command('decide',{cardHash:page.cardHash,decision:'APPROVE'}));
      }
    }
    function table(parent,data,rows,held) {
      const box=add(parent,'div',undefined,'preview');
      box.tabIndex=0;
      box.setAttribute('role','region');
      box.setAttribute('aria-label',held?'Righe da decidere':'Anteprima delle righe');
      const grid=add(box,'table'), heading=add(add(grid,'thead'),'tr');
      for (const h of data.header) add(heading,'th',h);
      if (held) add(heading,'th','Pubblicare?');
      const lines=add(grid,'tbody'), controls=[];
      for (const row of rows) {
        const tr=add(lines,'tr');
        for (const value of [row.id,...row.values]) add(tr,'td',value ?? '');
        if (!held) continue;
        const cell=add(tr,'td');
        for (const s of row.signals) add(cell,'small',label(s)+' · '+(reasons[s.signal] || 'Da verificare'));
        const pick=select(cell,'Riga '+row.id,{YES:'Sì',NO:'No'},decisions.has(row.id)?decisions.get(row.id).publish?'YES':'NO':'');
        pick.onchange=()=>{
          if (!pick.value) decisions.delete(row.id);
          else decisions.set(row.id,{id:row.id,valueHash:row.valueHash,publish:pick.value==='YES'});
          dirty=true;
          confirmFile();
        };
        controls.push(pick);
      }
      if (held && !rows.some(row=>row.signals.some(s=>s.signal==='TAX_CODE'))) {
        for (const [value,text] of [['YES','Tutte sì'],['NO','Tutte no']])
          button(parent,text,()=>controls.forEach(p=>{p.value=value;p.onchange();}));
      }
    }
    async function preview(part,cursor=null) {
      const v=++version;
      const turn=generation;
      stage.replaceChildren();
      add(stage,'p','Sto leggendo la bozza…');
      try {
        const data=await request('preview',{draftHash:d.draftHash,part,cursor});
        if (v!==version || turn!==generation) return;
        stage.replaceChildren();
        if (data.draftHash!==d.draftHash) throw 409;
        add(stage,'h3',({FILE:'Il file che uscirà',HELD:'Righe da decidere',OUT:'Righe escluse dalla regola o dalla tua scelta'})[part]);
        if (!data.items.length) add(stage,'p','Nessuna riga.');
        else if (part==='HELD') {
          add(stage,'p','La scelta vale per i valori mostrati. Se cambiano, la riga viene valutata di nuovo. I pulsanti di gruppo valgono per questa pagina.');
          const groups=new Map();
          for (const item of data.items) {
            const name=item.signals.map(s=>reasons[s.signal]).sort().join(' · ');
            if (!groups.has(name)) groups.set(name,[]);
            groups.get(name).push(item);
          }
          for (const [name,rows] of groups) {
            add(stage,'h4',name);
            table(stage,data,rows,true);
          }
        } else table(stage,data,data.items,false);
        if (data.nextCursor) button(stage,'Pagina successiva',()=>preview(part,data.nextCursor));
        if (part==='FILE' && !cursor) viewed=true;
        confirmFile();
      } catch (e) {
        if (v!==version || turn!==generation) return;
        stage.replaceChildren();
        confirmArea.replaceChildren();
        viewed=false;
        add(stage,'p',problem(e),'notice');
        if (e===409) button(stage,'Rivedi le risposte',choices);
        else button(stage,'Riprova',()=>preview(part,cursor));
      }
    }
    for (const [part,name] of [['FILE','Vedi il file'],['HELD','Righe da decidere'],['OUT','Righe escluse']])
      button(summary,name,()=>preview(part));
    preview('FILE');
  }

  function show(editing) {
    const state=page.state;
    actions.replaceChildren();
    body.replaceChildren();
    area.hidden=false;
    const publicFile=state?.published;
    const active=['ACTIVE','HELD'].includes(state?.status);
    if (!page.stopping && (active || page.pending || page.cardHash || page.blocked || page.waiting))
      button(actions,'Togli da internet',()=>command('stop'),'danger');
    button(actions,'Aggiorna lo stato',()=>{polls=0;refresh();});
    if (page.history.length) {
      const history=add(actions,'details');
      add(history,'summary','Storia delle modifiche');
      for (const item of page.history) add(history,'p',[date(item.at),item.actor==='UDP'?'Servizio dati':item.actor,
        labels[item.kind] || 'Modifica',item.reviewOffice?'Verifica richiesta all’ufficio '+(page.form?.offices[item.reviewOffice] || 'competente'):''].filter(Boolean).join(' · '));
    }
    if (active && publicFile) {
      if (publicFile.url.startsWith('https://')) add(actions,'a',publicFile.url).href=publicFile.url;
      add(actions,'p','Ultima edizione · '+date(publicFile.publishedAt)+' · Righe pubblicate · '+publicFile.rows);
    }
    if (state?.waiting) add(actions,'p',explanation(state.waiting.code,state.waiting.rows),'notice');
    if (page.blocked) return message('La verifica è sospesa. Chiedi assistenza. Non ho ricevuto conferma.');
    if (page.waiting || page.pending) {
      message(page.stopping?'Rimozione in corso. Attendo la conferma.':page.pending?
        'Attendo la conferma del servizio dati.':'Attendo la verifica dei significati e della visibilità.');
      if (polls++<60) timer=setTimeout(()=>refresh(),Math.min(30000,2000+polls*1000));
      return;
    }
    message(page.result==='REFUSED'?problem(409):active?(publicFile?'Il file è su internet.':'Il file è in aggiornamento.'):
      state.status==='STOPPED'?'Il file è stato tolto da internet.':'Chi accede al servizio può leggere le colonne aperte. Su internet potrà scaricarle chiunque.');
    if (!page.form) return;
    if (page.form.person || editing) return choices();
    if (page.cardHash) return report();
    if (state.draft?.status==='REFUSED') add(body,'p',explanation(state.draft.code,state.draft.notIncluded),'notice');
    if (active && state.waiting && page.input) button(body,'Rivedi le righe',()=>sendRule(page.input));
    if (active) button(body,'Cambia',choices);
    else choices();
  }
  async function refresh(editing=false) {
    clearTimeout(timer);
    const turn=++generation;
    try {
      const data=await request();
      if (turn!==generation) return;
      page=data;
      show(editing);
    } catch (e) {
      if (turn!==generation) return;
      if ([401,403,404].includes(e)) {
        area.hidden=true;
        body.replaceChildren();
        actions.replaceChildren();
      } else {
        area.hidden=false;
        message(problem(e));
        button(actions,'Riprova',()=>refresh());
      }
    }
  }
  refresh();
})();
