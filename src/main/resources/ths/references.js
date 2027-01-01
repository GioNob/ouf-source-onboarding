'use strict';
globalThis.ReferenceReview=(()=>{
  const effects={LOOKUP:'cercherò questa voce',IGNORED:'da ignorare',INCOMPLETE:'manca una parte della chiave',INVALID:'valore non valido'};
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
  const manual='Questa colonna rimanda a un altro elenco';
  const indicated=option=>option.label.startsWith(manual+' · ');
  function pagePause(anchor) {
    let timer,attempt=0;
    return (data,resume)=>{
      if(timer) clearTimeout(timer);
      if(data?.state==='WAITING' && globalThis.setTimeout) {
        const delay=[5,15,60,300,900][Math.min(4,attempt++)];
        timer=setTimeout(()=>{if(anchor.isConnected && !ThsSession.denied) resume();},delay*(1000+Math.random()*200));
      } else if(data) attempt=0;
      return data && (data.state==='WAITING' || !data.items.length && data.state==='NEEDS_REVIEW');
    };
  }
  function review(root,item,data,auth,url,more,explicit=false) {
    if(!explicit && item.options.length && item.options.every(indicated)) {
      const row=add(root,'div');
      add(row,'span',(item.question.startsWith('Colonna ')?item.question:'Colonna '+(item.ordinal+1))+' · ');
      button(row,manual,()=>{
        row.replaceChildren();
        review(row,item,data,auth,url,more,true);
      });
      return;
    }
    const decided=['DELIVERED','NOT_A_REFERENCE','REVOKED'].includes(item.state);
    const box=add(root,decided?'details':'section');
    box.className='meaning-column';
    add(box,decided?'summary':'h3',item.question);
    if(states[item.state]) add(box,'p',states[item.state]);
    if(['WAITING','DELIVERY_PENDING'].includes(item.state)) {
      button(box,'Controlla lo stato',()=>location.reload());
      return;
    }
    const state=selection(), choices=add(box,'div'), editor=add(box,'div');
    let selected, pending, retries=0, retryTimer;
    function later(response,run) {
      if(!globalThis.setTimeout) return;
      if(retryTimer) clearTimeout(retryTimer);
      const seconds=[5,15,60,300,900][Math.min(4,retries++)];
      const hint=response?.headers?.get?.('Retry-After');
      const minimum=Number(hint)*1000 || Date.parse(hint)-Date.now() || 0;
      retryTimer=setTimeout(()=>{
        if(box.isConnected && !ThsSession.denied) run();
      },Math.max(minimum,seconds*(1000+Math.random()*200)));
    }
    const reconcile=async()=>{
      try {
        const reply=await ThsSession.read(url,{afterWrite:true,cache:'no-store',redirect:'error',reconcileAfter:'5'});
        return reply.ok && !ThsSession.denied;
      }
      catch { /* The same command remains fenced until a verified read. */ }
    };
    const base=option=>({expectedVersion:data.expectedVersion,revision:data.revision,ruleId:item.ruleId,optionId:option.optionId});
    const post=body=>({cache:'no-store',redirect:'error',method:'POST',
      headers:{'Content-Type':'application/json',[auth.csrfHeader]:auth.csrfToken},body:JSON.stringify(body)});
    if(item.state==='WAITING_APPROVAL' && item.options.length===1 && item.options[0].label==='Riprendi la decisione') {
      const option=item.options[0];
      const note=add(box,'p','La conferma è rimasta in sospeso. Verifica la stessa decisione prima di scegliere di nuovo.');
      const command={contract:'ReferencePrepareV1',commandKey:crypto.randomUUID(),...base(option)};
      let uncertain=false;
      button(box,'Riprendi la decisione',async()=>{
        try {
          if(uncertain && !await reconcile()) return;
          uncertain=true;
          const reply=await ThsSession.fetch(url+'/prepare',post(command));
          if(ThsSession.denied) return;
          if(ThsSession.temporary(reply.status)) {
            note.textContent='Verifica in attesa. Riprendi la stessa decisione più tardi.';
            return;
          }
          if(reply.status===202 || reply.status===412) location.reload();
          else note.textContent='Verifica non disponibile. Riapri la scheda.';
        } catch { note.textContent='Risposta interrotta. Puoi riprendere la stessa decisione.'; }
      });
      return;
    }
    function choose(option) {
      if(pending) return;
      selected=option;
      state.change();
      editor.replaceChildren();
      const note=add(editor,'p','');
      note.setAttribute('role','status');
      const settings=add(editor,'fieldset');
      add(settings,'legend','Come leggere i valori');
      const separator=field(settings,'Separatore tra più voci, per esempio ; (lascia vuoto per una sola voce)','');
      separator.maxLength=8;
      separator.disabled=option.ordinals.length!==1;
      const skip=field(settings,'Valori da ignorare, uno per riga','','lines');
      const profile=add(add(settings,'label','Come confrontare le voci '),'select');
      for(const name of option.profiles) add(profile,'option',name).value=name;
      profile.value=option.profiles[0];
      add(settings,'br');
      const precise=option.precise && field(settings,'Confermo che i riferimenti hanno la precisione richiesta',false,'check');
      const follow=field(settings,'Consenti la pubblicazione del collegamento solo se autorizzata anche per le colonne',false,'check');
      const actions=add(editor,'div'), output=add(editor,'div');
      function clear() { output.replaceChildren(); note.textContent=''; return state.change(); }
      settings.oninput=clear;
      const withdrawal=option.label==='Revoca la regola';
      if(withdrawal) settings.hidden=true;
      const show=()=>button(actions,withdrawal?'Controlla la revoca':'Mostra gli esempi',preview);
      if(option.requiresPublication) {
        note.textContent='Per usare questo collegamento serve una relazione nuova. Preparala per esaminarla prima di decidere.';
        const command={contract:'ReferencePrepareV1',commandKey:crypto.randomUUID(),...base(option)};
        const prepare=button(actions,'Prepara la relazione',async()=>{
          const serial=clear();
          const resume=async()=>{
            if(state.valid(serial) && await reconcile() && state.valid(serial)) await prepare.onclick();
          };
          try {
            const response=await ThsSession.fetch(url+'/prepare',post(command));
            if(!state.valid(serial) || ThsSession.denied) return;
            if(response.status===202 || ThsSession.temporary(response.status)) {
              note.textContent='Preparazione in corso. Puoi proseguire con il file.';
              later(response,resume);
              return;
            }
            const reply=await response.json();
            if(!state.valid(serial) || ThsSession.denied) return;
            if(response.status===412) {
              note.textContent='La scheda è cambiata. Riaprila per esaminare la nuova proposta.';
              return;
            }
            if(response.status===422 && reply.code==='REFERENCE_CHOICE_INVALID') {
              note.textContent='Manca la ricevuta della preparazione. Conferma se vuoi ripetere lo stesso invio.';
              prepare.textContent='Conferma il nuovo invio';
              command.commandKey=crypto.randomUUID();
              return;
            }
            if(!response.ok || reply.state!=='READY' || reply.optionId!==option.optionId) throw new Error();
            actions.replaceChildren();
            note.textContent='Relazione pronta. Controlla la scheda e gli esempi prima di confermare.';
            show();
          } catch(error) {
            if(ThsSession.interrupted?.(error)) later(null,resume);
            else await reconcile();
            note.textContent='Preparazione sospesa. Puoi proseguire con il file.';
          }
        });
      } else show();
      async function preview() {
        const serial=clear();
        const body={contract:'ReferenceLocalPreviewV1',...base(option),separator:separator.value||null,
          profileId:profile.value,placeholders:skip.value.split('\n').filter(Boolean),precisionConfirmed:!!precise?.checked,
          visibility:follow.checked?'FOLLOW_COLUMNS':'RESTRICTED'};
        note.textContent='Controllo come leggere i valori del file.';
        try {
          const response=await ThsSession.observation(url+'/preview',item.ruleId,{
            ...post(body),current:()=>state.valid(serial),onPause:()=>{note.textContent='Controllo in attesa. Puoi proseguire con il file.';}});
          const result=await response.json();
          if(!state.valid(serial) || ThsSession.denied) return;
          if(!response.ok) {
            note.textContent=response.status===422?'Controlla separatore, profilo, precisione e valori da ignorare.':
              'La proposta non è più disponibile. Riapri la pagina.';
            return;
          }
          if(result.contract!=='ReferenceLocalPreviewResultV1' || Object.entries(base(option)).some(([k,v])=>result[k]!==v)) throw new Error();
          state.show(result);
          if(globalThis.setTimeout) setTimeout(()=>{
            if(state.current()===result && !pending) { clear(); note.textContent='Anteprima scaduta. Ricalcola gli esempi.'; }
          },Math.max(0,Date.parse(result.expiresAt)-Date.now()));
          if(withdrawal) {
            note.textContent='La revoca interrompe i collegamenti della regola già adottata.';
            button(output,'Revoca la regola',()=>decide(result,'REVOKE'));
            return;
          }
          add(output,'h4','Esempi dal tuo file');
          const examples=add(output,'ol');
          for(const row of result.examples) {
            if(row.values[0]===null && row.citations[0]?.effect==='INVALID') {
              add(examples,'li','Riga '+(row.row+1)+' non valida. La cella contiene più di 1.024 riferimenti.');
              continue;
            }
            const li=add(examples,'li','Riga '+(row.row+1)+' · '+row.values.join(' · '));
            for(const citation of row.citations) add(li,'div',citation.parts.join(' + ')+' — '+effects[citation.effect]);
          }
          add(output,'p','La ricerca delle voci avverrà sui dati pubblicati. Qui puoi controllare come verranno letti i valori.');
          if(result.publication) {
            const p=result.publication;
            add(output,'h4',p.label);
            add(output,'p',p.description);
            const link=add(output,'a','Leggi la scheda completa della relazione');
            link.href='/trusted-human/semantic/?challenge='+encodeURIComponent(p.reviewBatchId);
            link.target='_blank';
            link.rel='noopener';
          }
          note.textContent=(result.publication?'L’approvazione nella scheda della relazione non conferma la regola. ':'')+'Se confermi, la regola si applicherà a tutta la colonna e alle versioni compatibili. Il file originale resta invariato.';
          button(output,result.publication?'Pubblica la relazione e conferma la regola':'Conferma la regola',()=>decide(result,'CONFIRM'));
          if(item.state!=='DELIVERED' && !item.options.some(o=>o.label==='Revoca la regola')) button(output,'Non è un collegamento',()=>decide(result,'NOT_A_REFERENCE'));
        } catch { if(state.valid(serial)) note.textContent='Anteprima sospesa. Riprova dalla stessa scheda.'; }
      }
      async function decide(result,decision,resume=false) {
        if(state.current()!==result || pending && !resume || ThsSession.denied) return;
        if(retryTimer) clearTimeout(retryTimer);
        if(!resume && Date.parse(result.expiresAt)<=Date.now()) { clear(); note.textContent='Anteprima scaduta. Riapri la pagina.'; return; }
        pending??={commandKey:crypto.randomUUID(),expectedVersion:data.expectedVersion,revision:data.revision,
          ruleId:item.ruleId,previewHash:result.previewHash,decision};
        settings.disabled=true;
        choices.hidden=true;
        output.replaceChildren();
        actions.replaceChildren();
        note.textContent='Sto verificando e registrando la tua scelta.';
        let waiting;
        try {
          const response=await ThsSession.fetch(url+'/decide',post(pending));
          if(response.status===202 || ThsSession.temporary(response.status)) {
            waiting=response;
            throw new Error();
          }
          if(!response.ok) {
            note.textContent='La scelta richiede una nuova verifica. Riapri la scheda prima di decidere.';
            return;
          }
          const receipt=await response.json();
          if(receipt.ruleId && receipt.ruleId!==item.ruleId) throw new Error();
          state.change();
          note.textContent=receipt.state==='NOT_A_REFERENCE'?'Scelta salvata. Questa colonna non creerà collegamenti.':
            receipt.state==='REVOKED'?'Revoca registrata. Il sistema la sta consegnando.':
            'Regola confermata. Il sistema la consegnerà e verificherà le voci sui dati pubblicati.';
        } catch(error) {
          const verified=await reconcile();
          if(ThsSession.denied || state.current()!==result) return;
          if(verified && (waiting || ThsSession.interrupted?.(error))) later(waiting,()=>decide(result,decision,true));
          note.textContent='Risposta in attesa. Riprendi la verifica della stessa scelta.';
          button(actions,'Verifica la scelta',()=>decide(result,decision,true));
        }
      }
    }
    function alternatives(list) {
      const hidden=list.filter(indicated);
      if(!explicit && hidden.length) {
        const open=button(choices,manual,()=>{
          open.hidden=true;
          explicit=true;
          alternatives(hidden);
        });
      }
      for(const option of list) {
        if(!explicit && indicated(option)) continue;
        const label=add(choices,'label');
        const radio=add(label,'input');
        radio.type='radio';
        radio.name='reference-'+item.ruleId;
        add(label,'span',(indicated(option)?option.label.slice(manual.length+3):option.label)+' · '+(option.direction==='OUTBOUND'?'da questo elenco':'verso questo elenco'));
        add(choices,'br');
        radio.onchange=()=>{ if(radio.checked && selected!==option) choose(option); };
        if(item.options.length===1 && !item.nextCursor && !selected && !indicated(option)) { radio.checked=true; choose(option); }
      }
    }
    alternatives(item.options);
    if(item.nextCursor) {
      let cursor=item.nextCursor;
      const pause=pagePause(box);
      const status=add(choices,'p');
      status.setAttribute('role','status');
      const next=button(choices,'Mostra altre alternative',async()=>{
        pause();
        try {
          const page=await more(cursor);
          if(pause(page,()=>next.onclick())) {
            status.textContent='Controllo sospeso. Puoi riprendere la ricerca delle alternative.';
            return;
          }
          status.textContent='';
          const extra=page.items[0];
          if(extra.ruleId!==item.ruleId) throw new Error();
          alternatives(extra.options);
          cursor=extra.nextCursor;
          next.hidden=!cursor;
        } catch { root.replaceChildren(); add(root,'p','Scheda cambiata. Riapri la pagina.'); }
      });
    }
  }

  async function mount(parent,auth) {
    const {card}=auth;
    const url='/trusted-human/onboarding/api/'+card.onboarding_version_id+'/references';
    const panel=add(parent,'section');
    panel.className='term-plan';
    add(panel,'h2','Collegamenti fra elenchi');
    const note=add(panel,'p','Cerco le colonne che rimandano ad altri elenchi.');
    note.setAttribute('role','status');
    add(panel,'a','Controlla i collegamenti dubbi').href='/trusted-human/reference-doubts/';
    const items=add(panel,'div');
    let first;
    const pause=pagePause(panel);
    const standalone=!!auth.lists;
    const turn=(key,text)=>{if(standalone) ThsSession.turn(key,text,()=>items.querySelector('input,button'));};
    async function read(cursor) {
      const reply=await ThsSession.read(url+(cursor?'?cursor='+encodeURIComponent(cursor):''),{
        accessScope:standalone?undefined:panel,cache:'no-store',redirect:'error',
        onPause:()=>{note.textContent='Ricerca in attesa. Puoi proseguire con il file.';}});
      if(!standalone && reply.status===403 && card.challenge_id) {
        await ThsSession.read('api/'+encodeURIComponent(card.challenge_id),{cache:'no-store',redirect:'error'});
      }
      if(!reply.ok) throw new Error();
      const data=await reply.json();
      if(ThsSession.denied || data.contract!=='ReferenceQuestionsV1' || data.practiceRef!==card.onboarding_version_id ||
          card.configuration_hash && data.configurationHash!==card.configuration_hash ||
          card.lockVersion!=null && data.expectedVersion!==card.lockVersion ||
          first && (first.expectedVersion!==data.expectedVersion || first.revision!==data.revision ||
            first.configurationHash!==data.configurationHash)) throw new Error();
      first??=data;
      return data;
    }
    async function load(cursor) {
      pause();
      items.replaceChildren();
      try {
        const data=await read(cursor);
        if(pause(data,()=>load(cursor))) {
          note.textContent='Controllo sospeso. Puoi proseguire con il file.';
          if(data.state==='WAITING' && globalThis.setTimeout) {
            turn('checking',note.textContent);
          } else turn('choices',note.textContent);
          button(items,'Riprendi il controllo',()=>load(cursor));
          return;
        }
        const manualOnly=data.items.length && data.items.every(item=>item.options.length && item.options.every(indicated));
        note.textContent=manualOnly?'Se vuoi, indica una colonna che rimanda a un altro elenco.':data.items.length?'Scegli che cosa indicano i valori, poi controlla gli esempi. Puoi anche escludere la colonna.':
          'Non ho trovato elenchi in cui la colonna che distingue le righe sia pubblica e abbia lo stesso significato di una colonna di questo file. Puoi continuare con il file.';
        turn(data.items.length?'choices':'done',note.textContent);
        for(const item of data.items) review(items,item,data,auth,url,read);
        if(data.nextCursor) button(items,'Altre domande',()=>load(data.nextCursor));
      } catch {
        note.textContent='Controllo sospeso. Riapri la pagina per riprenderlo. Puoi continuare con il file.';
        turn('unknown',note.textContent);
      }
    }
    await load(null);
  }
  return {mount,selection};
})();
