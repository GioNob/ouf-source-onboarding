'use strict';
(()=>{
  const meta=document.querySelector('meta[name="reference-review"]');
  const auth=JSON.parse(meta.content);
  meta.remove();
  const status=document.getElementById('status'), nav=document.getElementById('lists');
  const root=document.getElementById('questions');
  const wanted=new URLSearchParams(location.search).get('practice');
  status.textContent=auth.lists.length?'Quale elenco vuoi controllare?':'Non ci sono elenchi disponibili per il controllo.';
  ThsSession.turn(auth.lists.length?'choices':'done',status.textContent,()=>nav.firstElementChild);
  for(const item of auth.lists) {
    const link=document.createElement('a');
    link.textContent=item.label;
    link.href='?practice='+encodeURIComponent(item.practiceRef);
    nav.append(link,document.createElement('br'));
    if(wanted===item.practiceRef) {
      status.textContent='Stai controllando “'+item.label+'”.';
      for(const recovery of item.recoveries) {
        const name=({DISCOVER:'ricerca',PREPARE:'preparazione',PREVIEW:'anteprima',DECIDE:'conferma'})[recovery.operation]||'consegna';
        const renew=document.createElement('button');
        renew.type='button';
        renew.textContent='Autorizza altri 128 tentativi entro 24 ore per la '+name;
        const grant={version:recovery.version,revision:recovery.revision,decisionRef:crypto.randomUUID(),
          reason:'RETRY_RECONCILIATION',attempts:128,seconds:86400};
        renew.onclick=async()=>{
          renew.disabled=true;
          try {
            const response=await ThsSession.fetch('/trusted-human/onboarding/api/'+wanted+'/references/renew/'+recovery.operation,{
              method:'POST',cache:'no-store',redirect:'error',headers:{'Content-Type':'application/json',[auth.csrfHeader]:auth.csrfToken},
              body:JSON.stringify(grant)});
            if(response.ok) { location.reload(); return; }
          } catch { /* Re-read before any further grant. */ }
          status.textContent='Riapri la pagina per verificare il rinnovo.';
        };
        nav.append(renew);
      }
      const load=()=>{
        root.replaceChildren();
        return ReferenceReview.mount(root,{...auth,card:{onboarding_version_id:wanted}});
      };
      ThsSession.monitor(load);
      load();
    }
  }
})();
