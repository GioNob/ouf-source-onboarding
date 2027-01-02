'use strict';
globalThis.ReferenceDoubts=(()=>{
  const why={MULTIPLE:'Più voci corrispondono',TYPE:'Il tipo della voce è diverso da quello previsto',
    CONTRADICTED:'I collegamenti superano i limiti previsti o sono in conflitto'};
  const reasons={SELECT:[['CONFIRMED_TARGET','Ho riconosciuto la voce'],['CONFIRMED_CONTEXT','Il contesto conferma la voce']],
    REJECT:[['NO_VALID_TARGET','Nessuna voce corrisponde'],['NOT_A_REFERENCE','Il valore non indica una voce']],
    REVIEW_RULE:[['WRONG_PROFILE','Va cambiato il confronto'],['WRONG_TARGET_TYPE','Va cambiato il tipo di voce cercata'],
      ['WRONG_CARDINALITY','Va cambiato il numero di collegamenti ammessi']]};
  function command(page,item,choice,optionId,reason,key) {
    if(!reasons[choice]?.some(([code])=>code===reason) || (choice==='SELECT'
        ? !item.complete || !item.candidates.some(c=>c.optionId===optionId) : optionId!==null)) throw new Error();
    return {contract:'ReferenceDecisionV1',commandKey:key,listId:page.listId,page:page.page,groupId:item.groupId,
      expectedVersion:item.version,groupHash:item.groupHash,choice,optionId,reason};
  }
  function start() {
    const byId=id=>document.getElementById(id);
    const status=byId('status'), list=byId('items'), nav=byId('actions');
    let epoch=0, pendingCommand, saving=false;
    const turn=()=>ThsSession.turn('doubts','Controlla un gruppo e conferma solo la scelta che hai verificato.',
      ()=>list.querySelector('select')||byId('title'));
    function add(parent,tag,text) {
      const node=document.createElement(tag);
      if(text!==undefined) node.textContent=text;
      parent.append(node);
      return node;
    }
    function clear() { list.replaceChildren(); nav.replaceChildren(); epoch++; }
    function stop(message) { clear(); status.textContent=message; ThsSession.turn('unknown',message); }
    function show(item,page,csrf,version) {
      const box=add(list,'li');
      add(box,'h2','Colonna '+(item.ordinal+1)+' · '+item.rows+(item.rows===1?' riga':' righe'));
      add(box,'p',why[item.reason]+'. Regola alla versione '+item.ruleVersion+'.');
      add(box,'p','Valore originale · '+JSON.stringify(item.original));
      if(!item.complete) add(box,'p','Non sono disponibili tutte le alternative. Per ora puoi solo escludere il collegamento o chiedere di correggere la regola.');
      const select=add(add(box,'label','Che cosa vuoi fare? '),'select');
      add(select,'option','Lascia in attesa').value='';
      if(item.complete) for(const c of item.candidates)
        add(select,'option','Collega a '+c.label+(c.detail?' · '+c.detail:'')).value=c.optionId;
      add(select,'option','Non collegare queste righe').value='REJECT';
      add(select,'option','Rimanda la regola alla revisione').value='REVIEW_RULE';
      const reason=add(add(box,'label','Motivo '),'select');
      const preview=add(box,'p','');
      const save=add(box,'button','Conferma per il gruppo');
      save.type='button';
      let choice,option;
      function change() {
        const target=item.candidates.find(c=>c.optionId===select.value);
        choice=target?'SELECT':select.value;
        option=target?.optionId??null;
        reason.replaceChildren();
        for(const [code,label] of reasons[choice]||[]) add(reason,'option',label).value=code;
        save.disabled=reason.disabled=!choice;
        preview.textContent=target?'Le righe del gruppo saranno collegate a «'+target.label+'».':
          choice==='REJECT'?'Il sistema escluderà questo collegamento per le righe mostrate.':
          choice?'La regola tornerà alla persona che cura l’elenco. Nessuna voce sarà scelta.':'';
      }
      select.onchange=change;
      reason.onchange=()=>{save.disabled=!reason.value;};
      change();
      save.onclick=async()=>{
        if(version!==epoch || saving || pendingCommand || save.disabled || ThsSession.denied) return;
        if(Date.now()>=Date.parse(page.expiresAt)) return stop('Elenco scaduto. Apri un nuovo elenco prima di decidere.');
        const data=command(page,item,choice,option,reason.value,crypto.randomUUID());
        pendingCommand=data;
        select.disabled=reason.disabled=save.disabled=true;
        await send(false);
        async function send(recover) {
          if(version!==epoch || saving || pendingCommand!==data || ThsSession.denied) return;
          saving=true;
          status.textContent=recover?'Verifico la ricevuta della stessa scelta.':'Il sistema verifica il gruppo e registra la tua scelta.';
          ThsSession.turn('saving',status.textContent);
          try {
            // THS fences writes after a lost response. Verify current access
            // and CSRF on a fresh list, never on the stale cursor. Its groups
            // cannot change the frozen decision or prove the outcome.
            if(recover) {
              const access=await ThsSession.read('api/page',{afterWrite:true,cache:'no-store',redirect:'error',
                current:()=>version===epoch && pendingCommand===data});
              if(!access.ok) throw new Error();
              await access.json();
              if(version!==epoch || ThsSession.denied) return;
              csrf={[access.headers.get('X-CSRF-Header')]:access.headers.get('X-CSRF-Token')};
            }
            const res=await ThsSession.fetch('api/decide',{method:'POST',redirect:'error',cache:'no-store',
              headers:{'Content-Type':'application/json',...csrf},body:JSON.stringify(data)});
            if(version!==epoch || ThsSession.denied) return;
            if(ThsSession.temporary(res.status)) throw new Error();
            if(!res.ok) {
              pendingCommand=null;
              return stop('Ricevuta non disponibile o accesso terminato. Riapri l’elenco e controlla i gruppi.');
            }
            const result=await res.json();
            if(version!==epoch || ThsSession.denied) return;
            if(result.commandKey!==data.commandKey || result.groupId!==data.groupId ||
                result.version!==data.expectedVersion+1 || !['DECIDED','APPLYING','NEEDS_REVIEW'].includes(result.state)) throw new Error();
            pendingCommand=null;
            const message=result.state==='APPLYING'?'Il sistema sta applicando la scelta a tutto il gruppo.':
              result.state==='NEEDS_REVIEW'?'Regola rinviata alla revisione.':'Scelta registrata per '+result.affected+' righe.';
            if(recover || Date.now()>=Date.parse(page.expiresAt)) {
              clear();
              status.textContent=message+' Apri un nuovo elenco per continuare.';
              ThsSession.turn('done',status.textContent);
              return;
            }
            box.replaceChildren();
            add(box,'p',message);
            status.textContent='Puoi controllare gli altri gruppi oppure chiudere la pagina.';
            if(list.querySelector('select')) turn();
            else if(page.nextPage) ThsSession.turn('choices','Puoi passare alla pagina successiva.',()=>nav.lastElementChild);
            else ThsSession.turn('done','Hai esaminato la pagina.');
          } catch {
            if(version!==epoch || ThsSession.denied) return;
            list.replaceChildren();
            nav.replaceChildren();
            status.textContent='Risposta interrotta. Recupera la ricevuta prima di fare altre scelte.';
            const retry=add(nav,'button','Recupera la ricevuta');
            retry.onclick=()=>send(true);
            ThsSession.turn('choices',status.textContent,()=>retry);
          } finally { saving=false; }
        }
      };
    }
    const query=(page,n)=>'?'+new URLSearchParams({listId:page.listId,page:n});
    async function load(search) {
      if(saving || pendingCommand) return;
      clear();
      const version=epoch;
      status.textContent='Il sistema controlla quali gruppi puoi vedere.';
      ThsSession.turn('reading');
      try {
        const res=await ThsSession.read('api/page'+search,{cache:'no-store',redirect:'error',current:()=>epoch===version});
        if(epoch!==version) return;
        if(!res.ok) return stop('Elenco non disponibile, scaduto o accesso terminato. Apri un nuovo elenco.');
        const page=await res.json();
        if(epoch!==version || ThsSession.denied) return;
        const csrf={[res.headers.get('X-CSRF-Header')]:res.headers.get('X-CSRF-Token')};
        history.replaceState(null,'',query(page,page.page));
        status.textContent='Pagina '+page.page+' · '+page.groups+' gruppi nell’elenco. '+(page.items.length?
          'Tocca a te scegliere quali risolvere.':'Nessun gruppo da decidere in questa pagina.')+
          (page.arrivedLater?' Altri '+page.arrivedLater+' gruppi sono arrivati dopo. Apri un nuovo elenco per vederli.':'');
        for(const item of page.items) show(item,page,csrf,version);
        if(page.page>1) add(nav,'button','Pagina precedente').onclick=()=>load(query(page,page.page-1));
        if(page.nextPage) add(nav,'button','Pagina successiva').onclick=()=>load(query(page,page.nextPage));
        if(page.items.length) turn();
        else ThsSession.turn('done','Nessun gruppo da decidere in questa pagina.');
        if(globalThis.setTimeout) setTimeout(()=>{
          if(version===epoch && !pendingCommand) stop('Elenco scaduto. Apri un nuovo elenco per continuare.');
        },Math.max(0,Date.parse(page.expiresAt)-Date.now()));
      } catch { if(version===epoch) stop('Controllo sospeso. Riapri l’elenco per riprendere.'); }
    }
    ThsSession.monitor(()=>load(location.search));
    load(location.search);
  }
  return {start,command};
})();
if(typeof document!=='undefined') ReferenceDoubts.start();
