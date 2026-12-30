'use strict';
globalThis.ReferenceReview=(()=>{
  const effects={MATCH:'collegamento certo',OPEN:'in attesa dell’altro elenco o della voce',
    MULTIPLE:'più voci possibili',TYPE:'tipo diverso da quello previsto',
    CONTRADICTED:'le regole sono in conflitto',IGNORED:'valore vuoto, ripetuto o da ignorare'};
  const states={DELIVERED:'Regola già consegnata. Non occorre confermarla di nuovo.',
    REVOKED:'Regola revocata.',NOT_A_REFERENCE:'Hai già escluso questa colonna dai collegamenti.',
    NEEDS_REVIEW:'Controlla la regola prima di riutilizzarla.',PREVIEWED:'Rivedi gli effetti prima di decidere.',
    DELIVERY_PENDING:'Tocca al sistema consegnare la regola.',WAITING:'Il sistema attende il servizio. Puoi proseguire con le altre colonne.'};
  function add(parent,tag,text) {
    const node=document.createElement(tag);
    if(text!==undefined) node.textContent=text;
    parent.append(node);
    return node;
  }
  function button(parent,text,run) {
    const node=add(parent,'button',text);
    node.type='button';
    node.onclick=async()=>{
      if(node.disabled || ThsSession.denied) return;
      node.disabled=true;
      try { await run(); } finally { node.disabled=false; }
    };
    return node;
  }
  function selection() {
    let current=null,serial=0;
    return {change(){ current=null; return ++serial; },show(value){ current=value; },
      current:()=>current,valid:n=>serial===n};
  }
  function field(parent,title,value,kind='text') {
    const label=add(parent,'label',title+' ');
    const input=add(label,kind==='lines'?'textarea':'input');
    if(kind==='check') { input.type='checkbox'; input.checked=!!value; }
    else {
      if(kind==='text') input.type='text';
      input.value=value;
    }
    add(parent,'br');
    return input;
  }
  function review(root,item,binding,auth,url) {
    const decided=['DELIVERED','NOT_A_REFERENCE','REVOKED'].includes(item.state);
    const box=add(root,decided?'details':'section');
    box.className='meaning-column';
    add(box,decided?'summary':'h3',item.question);
    if(states[item.state]) add(box,'p',states[item.state]);
    if(['WAITING','DELIVERY_PENDING'].includes(item.state)) {
      button(box,'Controlla lo stato',()=>location.reload());
      return;
    }
    if(!binding) { add(box,'p','La scheda è cambiata. Riaprila per vedere la proposta aggiornata.'); return; }
    const spec=binding.spec, state=selection();
    const columns=auth.card.rowModel?.source?.projection?.header;
    if(columns) add(box,'p','Colonne esaminate · '+spec.components.map(c=>columns[c.ordinal]).join(' · '));
    const settings=add(box,'fieldset');
    add(settings,'legend','Come leggere la colonna');
    add(settings,'p',(spec.direction==='OUTBOUND'?'Cerca le voci in':'Ricevi riferimenti da')+
        (spec.target.sourceId?' un elenco specifico ('+spec.target.sourceId+')':' un elenco del tipo previsto')+'.');
    const info=add(settings,'details');
    add(info,'summary','Tipo di elenco e proprietà confrontate');
    add(info,'p',spec.target.type);
    for(const c of spec.components) add(info,'p','Colonna '+(c.ordinal+1)+' · '+c.from+' → '+c.to);
    const separator=field(settings,'Separatore tra più voci (lascia vuoto per una sola voce)',spec.separator??'');
    separator.maxLength=8;
    separator.disabled=spec.components.length!==1;
    const skip=field(settings,'Valori da ignorare, uno per riga',spec.placeholders.join('\n'),'lines');
    const profile=field(settings,'Profilo di confronto ammesso',spec.profileId);
    const precise=field(settings,'Confermo che i riferimenti hanno la precisione richiesta',spec.precisionConfirmed,'check');
    const follow=field(settings,'Consenti la pubblicazione solo se autorizzata anche per le colonne',spec.visibility==='FOLLOW_COLUMNS','check');
    const actions=add(box,'div'), note=add(box,'p',''), output=add(box,'div');
    note.setAttribute('role','status');
    let loading=false;
    function clear() { output.replaceChildren(); note.textContent=''; return state.change(); }
    settings.oninput=clear;
    const options=data=>({cache:'no-store',redirect:'error',method:'POST',
      headers:{'Content-Type':'application/json',[auth.csrfHeader]:auth.csrfToken},body:JSON.stringify(data)});
    async function preview(revoke) {
      if(loading) return;
      loading=true;
      const serial=clear();
      const edited=structuredClone(binding);
      if(!revoke) Object.assign(edited.spec,{separator:separator.value||null,profileId:profile.value,
        placeholders:skip.value.split('\n').filter(Boolean),precisionConfirmed:precise.checked,
        visibility:follow.checked?'FOLLOW_COLUMNS':'RESTRICTED'});
      note.textContent='Il sistema controlla gli effetti su un campione del file.';
      try {
        const response=await ThsSession.observation(url+'/preview',item.ruleId,{
          ...options(edited),current:()=>state.valid(serial),
          onPause:()=>{note.textContent='Servizio in attesa. Il controllo riprenderà automaticamente.';}});
        if(!state.valid(serial) || ThsSession.denied) return;
        const data=await response.json();
        if(!response.ok) {
          note.textContent=data.code==='REFERENCE_PRECISION_REQUIRED'?'Controlla la precisione e confermala esplicitamente.':
            response.status===422?'Controlla separatore, profilo e valori da ignorare.':'La scheda non è più valida. Riaprila per continuare.';
          return;
        }
        if(!state.valid(serial) || data.binding.ruleId!==item.ruleId || data.binding.configurationHash!==binding.configurationHash) return;
        state.show(data);
        if(globalThis.setTimeout) setTimeout(()=>{
          if(state.current()===data && !settings.disabled) {
            clear();
            note.textContent='Anteprima scaduta. Ricalcola gli effetti.';
          }
        },Math.max(0,Date.parse(data.expiresAt)-Date.now()));
        note.textContent=revoke?'Se revochi, questa regola smetterà di collegare le voci. I valori originali resteranno nel file.':
            'Tocca a te. La conferma applica la regola a tutta la colonna, anche alle righe future compatibili.';
        const title=revoke?'Effetti della regola da revocare':'Esempi dal tuo file';
        add(output,'h4',title);
        if(!data.examples.length) add(output,'p','Nessuna riga disponibile per il confronto.');
        const examples=add(output,'ol');
        for(const row of data.examples) {
          add(examples,'li','Riga '+(row.row+1)+' · '+JSON.stringify(row.values)+' → '+row.effects.map(e=>effects[e]).join(' · '));
        }
        add(output,'p','Puoi correggere le impostazioni e rifare l’anteprima. Le correzioni richiedono una nuova conferma.');
        const submit=(label,choice)=>button(output,label,()=>decide(data,choice));
        if(revoke) submit('Revoca la regola','REVOKE');
        else {
          submit('Conferma la regola','CONFIRM');
          if(!binding.expectedVersion || ['NOT_A_REFERENCE','REVOKED'].includes(item.state)) submit('Non è un riferimento','NOT_A_REFERENCE');
        }
      } catch {
        if(state.valid(serial)) note.textContent='Anteprima sospesa. Riprendi il controllo appena il servizio torna disponibile.';
      } finally { loading=false; }
    }
    let pending;
    async function decide(data,decision) {
      if(state.current()!==data || settings.disabled) return;
      if(Date.parse(data.expiresAt)<=Date.now()) { clear(); note.textContent='Anteprima scaduta. Ricalcola gli effetti.'; return; }
      settings.disabled=true;
      actions.hidden=true;
      output.hidden=true;
      note.textContent='Il sistema sta registrando la tua scelta.';
      if(!pending || pending.previewHash!==data.previewHash || pending.decision!==decision)
        pending={commandKey:crypto.randomUUID(),expectedVersion:data.expectedVersion,revision:binding.revision,
          ruleId:item.ruleId,previewHash:data.previewHash,decision};
      try {
        const response=await ThsSession.fetch(url+'/decide',options(pending));
        if(ThsSession.temporary(response.status)) throw new Error();
        if(!response.ok) {
          clear(); settings.disabled=false; actions.hidden=output.hidden=false;
          note.textContent='Scelta non registrata. Riapri la scheda e controlla la nuova anteprima.';
          return;
        }
        const result=await response.json();
        clear();
        note.textContent=result.state==='NOT_A_REFERENCE'?'Scelta salvata. Questa colonna non creerà collegamenti.':
          result.state==='REVOKED'?'Revoca registrata. Il sistema la sta consegnando.':
          'Regola confermata. Tocca al sistema consegnarla. Puoi proseguire con il file.';
      } catch {
        note.textContent='Risposta in attesa. Il sistema verifica se la decisione è stata registrata.';
        try {
          const check=await ThsSession.read(url,{afterWrite:true,cache:'no-store',redirect:'error',reconcileAfter:'5'});
          if(!check.ok) return;
          const itemNow=(await check.json()).items.find(i=>i.ruleId===item.ruleId);
          if(itemNow?.state==='PREVIEWED') {
            settings.disabled=false; actions.hidden=output.hidden=false;
            note.textContent='Anteprima ancora aperta. Puoi ripetere la stessa scelta.';
          } else note.textContent=states[itemNow?.state]||'Riapri la scheda per verificare la scelta.';
        } catch { /* An uncertain command stays fenced. */ }
      }
    }
    button(actions,'Mostra gli effetti',()=>preview(false));
    if(binding.expectedVersion && !['NOT_A_REFERENCE','REVOKED'].includes(item.state))
      button(actions,'Mostra cosa cambia revocando',()=>preview(true));
  }

  async function mount(parent,auth) {
    const {card}=auth;
    const url='api/'+card.onboarding_version_id+'/references';
    const panel=add(parent,'section');
    panel.className='term-plan';
    add(panel,'h2','Collegamenti fra elenchi');
    const note=add(panel,'p','Il sistema cerca le colonne che rimandano ad altri elenchi.');
    note.setAttribute('role','status');
    add(panel,'a','Controlla i collegamenti dubbi').href='/trusted-human/reference-doubts/';
    try {
      const reply=await ThsSession.read(url,{cache:'no-store',redirect:'error',
        onPause:()=>{note.textContent='Il sistema riprenderà il controllo. Puoi continuare con il file.';}});
      if(!reply.ok) throw new Error();
      const data=await reply.json();
      if(ThsSession.denied || data.practiceRef!==card.onboarding_version_id || data.configurationHash!==card.configuration_hash ||
          data.expectedVersion!==card.lockVersion) throw new Error();
      const open=data.items.filter(i=>['PROPOSED','NEEDS_REVIEW','PREVIEWED'].includes(i.state));
      note.textContent=open.length?'Tocca a te controllare le colonne proposte. Se confermi, il sistema collegherà le voci certe e lascerà in attesa quelle dubbie. Il file originale resta invariato.':
        data.items.length?'Non occorrono nuove conferme. Il sistema mantiene le scelte compatibili e gestisce le consegne.':'Nessuna colonna da collegare. Puoi continuare con il file.';
      for(const item of data.items) review(panel,item,card.referenceBindings?.find(b=>b.ruleId===item.ruleId),auth,url);
      if(!card.referenceBindings && data.items.length) button(panel,'Riapri la scheda',()=>location.reload());
    } catch { note.textContent='Controllo dei collegamenti sospeso. Riapri la scheda per riprenderlo. Puoi continuare con il file.'; }
  }
  return {mount,selection};
})();
