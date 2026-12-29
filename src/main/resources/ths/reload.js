// Only embedded on a transient HTML GET. No URL parameters or decisions are stored.
(()=>{
  const delay=document.getElementById('delay');
  const reload=()=>location.reload();
  document.getElementById('again').onclick=reload;
  const key='ouf-ths-reload-v1:'+location.pathname;
  let step=0;
  try {
    const saved=JSON.parse(sessionStorage.getItem(key));
    if (saved?.until>Date.now() && Number.isInteger(saved.step) && saved.step>=0) step=Math.min(4,saved.step);
  } catch { /* Storage can be disabled. */ }
  const base=[5,15,60,300,900][step];
  const seconds=Math.max(Number(delay.dataset.after),Math.min(900,Math.ceil(base*(1+Math.random()*0.2))));
  delay.textContent='Prossimo tentativo tra '+seconds+' secondi.';
  try {
    sessionStorage.setItem(key,JSON.stringify({step:step+1,until:Date.now()+1000*(seconds+90)}));
  } catch { /* The current reload still works. */ }
  setTimeout(reload,seconds*1000);
})();
