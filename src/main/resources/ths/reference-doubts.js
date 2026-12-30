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
    // Keep only an opaque command in memory while the outcome is uncertain.
    function sameIntent(a,b) {
      return a && Object.keys(b).every(k=>k==='commandKey' || b[k]===a[k]);
    }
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
        if(version!==epoch || saving || save.disabled || ThsSession.denied) return;
        if(Date.now()>=Date.parse(page.expiresAt)) return stop('Elenco scaduto. Apri un nuovo elenco prima di decidere.');
        const data=command(page,item,choice,option,reason.value,crypto.randomUUID());
        if(sameIntent(pendingCommand,data)) data.commandKey=pendingCommand.commandKey;
        pendingCommand=data;
        saving=true;
        ThsSession.turn('saving','Il sistema verifica la versione e registra la scelta per questo gruppo.');
        select.disabled=reason.disabled=save.disabled=true;
        status.textContent='Il sistema verifica il gruppo e registra la tua scelta.';
        try {
          const res=await ThsSession.fetch('api/decide',{method:'POST',redirect:'error',cache:'no-store',
            headers:{'Content-Type':'application/json',...csrf},body:JSON.stringify(data)});
          if(version!==epoch) return;
          if(ThsSession.temporary(res.status)) throw new Error();
          if(!res.ok) return stop('Pagina non più valida o accesso terminato. Riapri l’elenco e controlla i gruppi.');
          const result=await res.json();
          if(version!==epoch || ThsSession.denied) return;
          if(pendingCommand===data) pendingCommand=null;
          box.replaceChildren();
          add(box,'p',result.state==='APPLYING'?'Il sistema sta applicando la scelta a tutto il gruppo.':
            result.state==='NEEDS_REVIEW'?'Regola rinviata alla revisione.':'Scelta registrata per '+result.affected+' righe.');
          status.textContent='Puoi controllare gli altri gruppi oppure chiudere la pagina.';
        } catch {
          if(version!==epoch || ThsSession.denied) return;
          await load(query(page,page.page),true,data);
        } finally {
          saving=false;
          if(version===epoch && !ThsSession.denied) {
            if(list.querySelector('select')) turn();
            else if(page.nextPage) ThsSession.turn('choices','Puoi passare alla pagina successiva.',()=>nav.lastElementChild);
            else ThsSession.turn('done','Hai esaminato la pagina.');
          }
        }
      };
    }
    const query=(page,n)=>'?'+new URLSearchParams({listId:page.listId,page:n});
    async function load(search,afterWrite=false,pending=null) {
      if(saving && !afterWrite) return;
      clear();
      const version=epoch;
      status.textContent=afterWrite?'Il sistema verifica l’esito prima di permettere altre scelte.':'Il sistema controlla quali gruppi puoi vedere.';
      ThsSession.turn('reading');
      try {
        const res=await ThsSession.read('api/page'+search,{cache:'no-store',redirect:'error',afterWrite,
          ...(afterWrite?{reconcileAfter:'5'}:{}),current:()=>epoch===version});
        if(epoch!==version) return;
        if(!res.ok) return stop('Elenco non disponibile, scaduto o accesso terminato. Apri un nuovo elenco.');
        const page=await res.json();
        if(epoch!==version || ThsSession.denied) return;
        const csrf={[res.headers.get('X-CSRF-Header')]:res.headers.get('X-CSRF-Token')};
        history.replaceState(null,'',query(page,page.page));
        status.textContent='Pagina '+page.page+' · '+page.groups+' gruppi nell’elenco. '+(page.items.length?
          'Tocca a te scegliere quali risolvere.':'Nessun gruppo da decidere in questa pagina.')+
          (page.arrivedLater?' Altri '+page.arrivedLater+' gruppi sono arrivati dopo. Apri un nuovo elenco per vederli.':'')+
          (pending?' La risposta si è interrotta. Verifica quali gruppi restano aperti.':'');
        for(const item of page.items) show(item,page,csrf,version);
        if(page.page>1) add(nav,'button','Pagina precedente').onclick=()=>load(query(page,page.page-1));
        if(page.nextPage) add(nav,'button','Pagina successiva').onclick=()=>load(query(page,page.nextPage));
        if(page.items.length) turn();
        else ThsSession.turn('done','Nessun gruppo da decidere in questa pagina.');
        if(globalThis.setTimeout) setTimeout(()=>{
          if(version===epoch) stop('Elenco scaduto. Apri un nuovo elenco per continuare.');
        },Math.max(0,Date.parse(page.expiresAt)-Date.now()));
      } catch { if(version===epoch) stop('Controllo sospeso. Riapri l’elenco per riprendere.'); }
    }
    ThsSession.monitor(()=>load(location.search));
    load(location.search);
  }
  return {start,command};
})();
if(typeof document!=='undefined') ReferenceDoubts.start();
