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
      const load=()=>{
        root.replaceChildren();
        return ReferenceReview.mount(root,{...auth,card:{onboarding_version_id:wanted}});
      };
      ThsSession.monitor(load);
      load();
    }
  }
})();
