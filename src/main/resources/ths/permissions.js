'use strict';
(() => {
 const $=id=>document.getElementById(id), id=new URLSearchParams(location.search).get('proposal');
 let card,csrfHeader,csrfToken,reviewer,busy=false,revocation;
 const message=value=>{$('status').textContent=value;$('decision-status').textContent=value;};
 function context(){const dl=$('context');dl.replaceChildren();pair(dl,card.renewal?'Ente':'Ente / tenant',card.tenant);pair(dl,'Proposto da',card.proposedBy);pair(dl,'Proposta valida fino al',when(card.expiresAt));pair(dl,'Stato',card.renewal?({PENDING:'Da decidere',PUBLISHED:'Pubblicata',REJECTED:'Rifiutata',EXPIRED:'Scaduta'})[card.state]:card.state);if(!card.renewal&&card.finalPolicyRef)pair(dl,'Policy pubblicata',card.finalPolicyRef);}
 function outcome(){if(card.reviewOutcome==='CHANGES_REQUESTED')return 'Modifiche richieste. Nessun permesso modificato.';if(card.renewal&&card.state==='PUBLISHED')return 'Rinnovo pubblicato.';return card.state==='PUBLISHED'?`Modifica pubblicata. Policy: ${card.finalPolicyRef}`:card.state==='REJECTED'?'Proposta rifiutata. Nessun permesso modificato.':`Proposta ${card.state}.`;}
 function text(tag,value,parent){const el=document.createElement(tag);el.textContent=String(value);parent.append(el);return el;}
 function pair(dl,label,value){text('dt',label,dl);text('dd',value,dl);}
 function capabilityName(id,showId=true){
  const meaning={
   ...(batch()?{
   'ouf.system.status':'Consultare lo stato del sistema',
   'ouf.semantic.codelist.artifact.read':'Leggere i vocabolari per controllare i valori delle righe',
   'ouf.managed-source.file.upload':'Caricare il file della pratica',
   'ouf.managed-source.file.profile':'Analizzare la struttura del file',
   'ouf.managed-source.preview':'Vedere l’anteprima del file',
   'ouf.managed-source.onboarding.create':'Aprire una pratica di importazione',
   'ouf.managed-source.onboarding.read':'Consultare la pratica di importazione',
   'ouf.managed-source.onboarding.review.prepare':'Preparare la pratica per la revisione',
   'ouf.source.analysis.table-review.read':'Leggere l’analisi della tabella',
   'ouf.source.analysis.table-review.patch':'Correggere l’analisi della tabella',
   'ouf.source.analysis.table-review.submit':'Inviare l’analisi della tabella per la verifica',
   'ouf.source.analysis.table-review.confirm':'Confermare l’analisi della tabella',
   'ouf.semantic.search':'Cercare significati nel catalogo',
   'ouf.semantic.search.batch':'Cercare più significati insieme',
   'ouf.semantic.consultation.read':'Consultare i significati registrati',
   'ouf.semantic.discovery':'Avviare la ricerca di significati',
   'ouf.semantic.discovery.status':'Controllare lo stato della ricerca di significati',
   'ouf.semantic.discovery.candidates':'Leggere i significati suggeriti',
   'ouf.semantic.discovery.adopt':'Adottare i significati suggeriti',
   'ouf.semantic.propose':'Proporre significati',
   'ouf.semantic.proposal.read':'Leggere una proposta di significati',
   'ouf.semantic.review.prepare':'Preparare la revisione dei significati',
   'ouf.semantic.approval.request':'Chiedere l’approvazione dei significati',
   'ouf.semantic.review':'Esaminare i significati proposti',
   'ouf.semantic.approve':'Approvare i significati proposti',
   'ouf.semantic.proposal.read':'Controllare le ricevute dei significati proposti',
   'ouf.semantic.reject':'Rifiutare i significati proposti o chiedere modifiche',
   'ouf.semantic.publish':'Pubblicare i significati approvati',
   'ouf.onboarding.ths-links.semantic-review':'Ottenere il collegamento alla revisione dei significati',
   'urban.object.search':'Cercare oggetti nei dati',
   'urban.object.read':'Consultare gli oggetti',
   'urban.object.related_search':'Cercare gli oggetti collegati',
   'urban.relationship.read':'Consultare i legami fra oggetti',
   'codelist.doubt.count':'Contare i valori dubbi nei vocabolari',
   'codelist.doubt.read':'Leggere i casi dubbi nei vocabolari',
   'codelist.doubt.decide':'Decidere sui casi dubbi nei vocabolari',
   'ouf.onboarding.configuration.write':'Confermare la configurazione della pratica',
   'ouf.managed-source.file.expiry.manage':'Modificare il termine di conservazione dei file',
   'authorization.proposal.read':'Leggere lo stato delle proprie proposte di permesso',
   'ouf.certificate-settings.manage':'Cambiare i tempi di gestione dei certificati',
   'ouf.ingestion.lot-preflight.write':'Registrare il controllo preliminare del lotto in Ingestion',
   'ouf.ingestion.mapping.check':'Verificare la corrispondenza delle colonne in Ingestion',
   'ouf.udp.mapping.check':'Verificare la corrispondenza delle colonne in UDP',
   'ouf.ingestion.onboarding.decisions.write':'Inviare le decisioni sulla pratica a Ingestion',
   'ouf.udp.onboarding.decisions.write':'Inviare le decisioni sulla pratica a UDP',
   'ouf.ingestion.onboarding.withdrawals.write':'Comunicare il ritiro della pratica a Ingestion',
   'ouf.udp.onboarding.withdrawals.write':'Comunicare il ritiro della pratica a UDP',
   'ouf.udp.onboarding.visibility.write':'Comunicare a UDP la visibilità decisa per i dati',
   'ouf.udp.onboarding.open-data.write':'Trasmettere a UDP la decisione sulla pubblicazione in Internet. La decisione resta separata',
   'ouf.udp.lot.onboarding.install':'Installare in UDP la configurazione del lotto',
   'ouf.udp.lot.onboarding.installed.read':'Leggere la configurazione installata in UDP',
   'ouf.udp.lot.onboarding.quarantine.read':'Leggere i conteggi delle righe ferme in UDP',
   'ouf.ingestion.onboarding.quarantines.read':'Leggere i conteggi delle righe ferme in Ingestion',
   'ouf.udp.lot.onboarding.head.read':'Verificare la versione corrente del lotto in UDP',
   'ouf.ingestion.authorization.decisions.write':'Inviare le decisioni sui permessi a Ingestion',
   'ouf.udp.authorization.decisions.write':'Inviare le decisioni sui permessi a UDP',
   'ouf.udp.lot.authorization.installed.read':'Leggere i permessi installati sul lotto in UDP',
   'ouf.udp.lot.authorization.head.read':'Controllare la versione dei permessi sul lotto in UDP',
   'ouf.onboarding.configuration.read':'Leggere la configurazione approvata',
   'ouf.onboarding.lot-candidate.read':'Leggere la proposta di lotto',
   'ouf.object-storage.content.read':'Leggere il contenuto del file',
   'ouf.onboarding.mapping-evidence.read':'Leggere le verifiche sulle colonne',
   'ouf.onboarding.lot-outcome.write':'Registrare l’esito del lotto',
   'ouf.onboarding.lot-grant.request':'Richiedere i permessi per il lotto',
   'ouf.onboarding.ingestion-decision.read':'Leggere la decisione di Onboarding sul caricamento',
   'ouf.authorization.ingestion-decision.read':'Leggere la decisione sui permessi di caricamento',
   'ouf.onboarding.lot-run.read':'Consultare l’esecuzione del lotto',
   }:{}),
   'ouf.semantic.discovery.row-classes':'Consultare i tipi di entità suggeriti per le righe della tabella',
   'ouf.semantic.discovery.assess':'Chiedere una valutazione dei collegamenti proposti per la tabella',
   'ouf.udp.lot.ingestion.head.read':'Leggere lo stato dei caricamenti in UDP, prima di iniziarne uno e durante il lavoro',
   'ouf.udp.lot-outcome.write':'Comunicare l’esito finale di un caricamento',
   'ouf.semantic.row-model.read':'Leggere il catalogo dei significati, durante la bozza e anche dopo l’approvazione',
   'ouf.onboarding.row-model.invalidate':'Dichiarare superata una bozza quando cambia il catalogo dei significati: annulla la richiesta di approvazione aperta'
  }[id];
  return meaning&&showId?meaning+' ('+id+')':meaning||id;
 }
 function grant(value,parent,revision){parent.replaceChildren();if(!value){text('p','Nessuna abilitazione con questo identificativo.',parent);return;}const dl=document.createElement('dl');parent.append(dl);pair(dl,'Capability',capabilityName(value.capabilityId));if(revision)pair(dl,'Revisione del descrittore',revision);pair(dl,'Soggetto',person(value.subjectId)||'—');pair(dl,'Ruolo IAM',value.constraints?.externalRoleRef||'—');pair(dl,'Effetto',effectName(value.constraints));pair(dl,'Valido da',when(value.validFrom));pair(dl,'Termine',when(value.validUntil));if(value.servicePrincipalId)pair(dl,'Servizio',value.servicePrincipalId);if(value.grantId)pair(dl,'Identificativo',value.grantId);limits(value,dl);}
 function effectName(constraints){const effect=constraints?.effect||'ALLOW';return {ALLOW:'Consente (ALLOW)',DENY:'Vieta (DENY)'}[effect]||effect;}
 function person(id){return id&&id===card.proposedBy?id+' (chi ha fatto la proposta)':id;}
 // Every limit is shown, also one this page does not know: a hidden limit would make the approval misleading.
 function limits({constraints,organizationId},dl){
  const {effect,externalRoleRef,resourceAttributes,...others}=constraints||{};
  const organization=organizationId?.trim();
  if(organization)pair(dl,'Organizzazione',organizationId);
  const names={resourceType:'Tipo di risorsa',resourceId:'Risorsa',allowedDataLabels:'Etichette dei dati',
   allowedDetailLevels:'Livelli di dettaglio',requiredAcr:'Livello di accesso richiesto',requiredAmr:'Metodi di accesso richiesti',
   maxAuthenticationAgeSeconds:'Accesso effettuato da non più di (secondi)',module:'Modulo che custodisce la risorsa'};
  const rows=[...Object.entries(others),...Object.entries(resourceAttributes||{}).map(([k,v])=>['Attributo · '+k,v])]
   .filter(([,value])=>value!==null&&value!==undefined&&!(Array.isArray(value)&&!value.length));
  const denied=effect==='DENY';
  if(!organization&&!rows.length)pair(dl,denied?'Divieto':'Limiti',denied?'Il divieto vale per tutte le risorse di questa abilitazione.':'Nessun limite: vale per tutte le risorse di questa abilitazione.');
  for(const [name,value] of rows)pair(dl,(denied?'Il divieto vale per · ':'Limite · ')+(Object.hasOwn(names,name)?names[name]:name),
   Array.isArray(value)?value.join(', '):typeof value==='object'?JSON.stringify(value):value);
 }
 function renderDetails(){
  const raw=$('details');
  const panel=raw.closest?.('details')||raw;
  panel.hidden=!!card.renewal;
  raw.textContent=card.renewal?'':JSON.stringify(card,null,2);
 }
 function renewal({count,roles,from,until,included,unchanged,excluded}){
  const label=item=>item.replace(/ — ([\w.-]+)(?= \(|$)/,(_,id)=>' — '+capabilityName(id,false));
  const kept=unchanged.map(item=>label(item.label)+' · '+when(item.until));
  const before=$('before'),after=$('after');
  before.replaceChildren();after.replaceChildren();
  text('p','Si rinnovano solo i permessi in scadenza il '+when(from),before);
  text('p','Senza rinnovo, alla scadenza le persone e i servizi perdono gli accessi indicati. Le operazioni che li richiedono si fermano.',before);
  text('p',(count===1?'1 permesso':count+' permessi')+' fino al '+when(until)+'. Cambia solo la scadenza.',after);
  if(roles.length)text('p','Ruoli coinvolti: '+roles.join(', '),after);
  for(const [parent,title,items] of [[after,'Permessi da rinnovare per destinatario',included.map(label)],[before,'Restano con la loro scadenza',kept],[before,'Esclusi e motivi',excluded.map(label)]]){
   const details=text('details','',parent);
   text('summary',title,details);
   const list=text('ul','',details);
   for(const item of items)text('li',item,list);
   if(!items.length)text('li','Nessuno',list);
  }
 }
 function when(value){
  if(value==='UNTIL_REVOKED')return 'Fino a revoca';
  const date=/^\d{4}-\d\d-\d\dT/.test(value)?new Date(value):null;
  if(!date||!Number.isFinite(date.valueOf()))return value;
  const fraction=value.match(/\.(\d+)Z$/)?.[1];
  const local=date.toLocaleString('it-IT',{timeZoneName:'short'});
  return fraction?local.replace(/(\d\d:\d\d:\d\d)/,'$1,'+fraction):local;
 }
 function rotation({before,after},parent){
  if(!before.length||!after.length)return;
  for(const [role,label] of [['udp','UDP'],['ingestion','Ingestion']]){
   const readers=list=>list.filter(g=>g.grantId.split(':')[2]===role&&g.capabilityId==='ouf.onboarding.configuration.read')
      .map(g=>g.servicePrincipalId);
   const old=readers(before),next=readers(after);
   const entering=next.filter(id=>!old.includes(id)),leaving=old.filter(id=>!next.includes(id));
   if(!entering.length&&!leaving.length)continue;
   const changes=[...entering.map(id=>'entra '+id),...leaving.map(id=>'esce '+id),
    ...next.filter(id=>old.includes(id)).map(id=>'resta '+id)];
   text('p',label+' · '+changes.join(', ')+'.',parent);
   if(entering.length)text('p','Chi entra riceve tutti i permessi del ruolo sui CSV approvati, compresi quelli in corso.',parent);
   if(leaving.length)text('p','Chi esce perde subito questi permessi. I lavori continuano con chi resta autorizzato.',parent);
  }
  if(before[0].validFrom!==after[0].validFrom||before[0].validUntil!==after[0].validUntil)
   text('p','Cambia anche il periodo di validità di tutta la regola.',parent);
 }
 function executionRule(grants,parent,title){
  parent.replaceChildren();
  text('h3',title+' · Elaborazione dei CSV approvati',parent);
  if(!grants.length){text('p','Nessuna autorizzazione a elaborare automaticamente i CSV approvati.',parent);return;}
  text('p','Per questo ente, dopo la conferma di ciascuna revisione, Onboarding pubblica la configurazione e Authorization verifica i permessi. Ingestion legge il file e invia le righe a UDP, che controlla il lotto e lo rende disponibile.',parent);
  text('p','Vale anche per i prossimi CSV. I servizi usano credenziali per operazione condivise tra i file. Il sistema controlla la fonte e il lotto a ogni passaggio. I dinieghi prevalgono.',parent);
  text('p','Non autorizza la consultazione dei dati, le bozze o le fonti API. La revoca dell’intera regola ferma le nuove operazioni anche sui lotti in corso.',parent);
  text('p','Valido dal '+when(grants[0].validFrom)+' · '+when(grants[0].validUntil)+'.',parent);
  for(const client of new Set(grants.map(g=>g.servicePrincipalId))){
   const details=document.createElement(batch()?'section':'details');
   text(batch()?'h4':'summary','Operazioni del servizio '+client,details);
   for(const g of grants.filter(g=>g.servicePrincipalId===client)){
    text('p',capabilityName(g.capabilityId),details);
    limits(g,text('dl','',details));
   }
   parent.append(details);
  }
 }
 function csvRule(grants,parent,title){
  parent.replaceChildren();
  text('h3',title+' · Verifica dei CSV in bozza',parent);
  if(!grants.length){text('p','Nessuna autorizzazione per le pratiche CSV in bozza.',parent);return;}
  text('p','La regola vale per tutte le pratiche CSV in bozza di questo ente, anche future. Serve a verificare la proposta prima della revisione umana.',parent);
  for(const g of grants){
   const action={
    'ouf.semantic.row-model.assess':'Onboarding chiede a Semantic di verificare le classificazioni e la proposta.',
    'ouf.onboarding.row-model.evidence.read':'Semantic legge le pagine di evidenza durante la verifica aperta.',
    'ouf.onboarding.row-model.attest':'Semantic registra l’esito della verifica. Dopo la chiusura può solo rileggere la stessa ricevuta.',
    'ouf.onboarding.row-model.pin.read':g.grantId?.endsWith(':owner')
      ?'MCP legge i metadati e il documento congelato su delega della persona titolare.'
      :'Semantic legge i metadati tecnici senza valori riservati.'
   }[g.capabilityId];
   text('p',g.servicePrincipalId+' — '+(action||g.capabilityId),parent);
   limits(g,text('dl','',parent));
  }
  text('p','Valido dal '+when(grants[0].validFrom)+' · '+when(grants[0].validUntil)+'.',parent);
  text('p','Restano escluse le fonti API, l’approvazione, la pubblicazione e l’esecuzione. I dinieghi per singola fonte prevalgono.',parent);
 }
 function catalogue(value,parent){
  parent.replaceChildren();const dl=document.createElement('dl');parent.append(dl);pair(dl,'Issuer IAM',value.issuer);
  for(const role of value.roles){text('h3',role.displayName+' ('+role.roleId+')',parent);for(const permission of role.permissions){text('p',capabilityName(permission.capabilityId),parent);const fields=document.createElement('dl');parent.append(fields);pair(fields,'Effetto',effectName(permission.constraints));if(permission.constraints?.externalRoleRef)pair(fields,'Ruolo IAM',permission.constraints.externalRoleRef);limits(permission,fields);}}
  text('h3','Assegnazioni',parent);for(const a of value.assignments){const item=document.createElement('dl');parent.append(item);const role=value.roles.find(r=>r.roleId===a.roleId);pair(item,'Ruolo OUF',role?.displayName||a.roleId);
   if(role)for(const p of role.permissions)pair(item,effectName(p.constraints),capabilityName(p.capabilityId));pair(item,a.subjectId?'Persona IAM (sub)':'Ruolo organizzativo IAM',person(a.subjectId)||a.externalRoleRef);pair(item,'Valido da',when(a.validFrom));pair(item,'Termine',when(a.validUntil));}
 }
 const endpoint=`/trusted-human/authorization/api/proposals/${encodeURIComponent(id||'')}`;
 function catalogueAdditions(descriptors){
  const list=$('added-capabilities');
  list.replaceChildren();
  for(const descriptor of descriptors){
   text('h3',capabilityName(descriptor.capabilityId),list);
   const fields=document.createElement('dl');
   list.append(fields);
   pair(fields,'Revisione del descrittore',descriptor.revision??1);
   pair(fields,'Operazione',descriptor.operation);
   pair(fields,'Scope richiesto',descriptor.requiredScope);
   pair(fields,'Attori ammessi',descriptor.allowedActors.join(', '));
  }
  $('catalogue-additions').hidden=descriptors.length===0;
 }
 function constraintWarnings(){
  const rows=$('warning-rows');
  rows.replaceChildren();
  const violations=card.constraintViolations||[];
  const findings=[...violations,...(card.constraintWarnings||[])];
  for(const finding of findings){
   const row=document.createElement('tr');
   rows.append(row);
   for(const value of [finding.role||'—',finding.grantId||'—',capabilityName(finding.capabilityId),finding.field,finding.missingResourceAttribute])text('td',value,row);
   text('td',finding.kind==='UNVERIFIABLE'
    ? 'Non verificabile. Manca la dichiarazione degli attributi per questa capability.'
    : 'L’owner non fornisce questo attributo: il permesso con questo vincolo non concederà mai accesso.',row);
  }
  $('constraint-warnings').hidden=findings.length===0;
  $('correction').hidden=violations.length===0||card.state!=='PENDING';
  $('correction').textContent=(card.truncated?'Sono mostrate le prime 64 violazioni. ':'')+'Rifiuta la proposta e richiedi la correzione dei vincoli.';
 }
 let observer;
 const displayed=[];
 const batch=()=>card?.entryCount!=null||card?.entries!=null;
 function complete(){
  return !batch()||(!card.truncated&&card.entryCount>0&&displayed.length===card.entryCount
   &&displayed.every(row=>!row.hidden&&row.isConnected!==false&&row.checkVisibility?.({visibilityProperty:true,opacityProperty:true})!==false));
 }
 function policy(){
  $('heading').textContent='Autorizzazioni per le pratiche CSV';
  $('single').hidden=true;
  $('policy').hidden=false;
  $('feedback').hidden=card.state!=='PENDING';
  $('confirm').textContent='Conferma tutte le voci';
  text('p','Una decisione per tutte le voci. La pubblicazione dei dati in Internet richiede una decisione separata.',$('policy'));
  const entries=card.entries;
  if(!Array.isArray(entries)||entries.length!==card.entryCount||entries.length>32)return;
  const rows=c=>c.assignments.length+c.roles.reduce((n,r)=>n+1+r.permissions.length,0);
  const group=e=>e.operation==='REPLACE_ROLES'?0:['csv-draft-v2','csv-execution-v2'].includes(e.grantId)?2:1;
  for(const [index,label] of ['Ruoli e destinatari','Permessi dei servizi','Regole CSV'].entries()){
   if(!entries.some(e=>group(e)===index))continue;
   text('h2',label,$('policy'));
   entries.forEach((e,i)=>{
    if(group(e)!==index)return;
    const role=index===0,draft=e.grantId==='csv-draft-v2';
    if(!e.reason||(!role&&(e.operation!=='UPSERT'||!e.grantId||!e.after.length)))return;
    if(index===1&&(e.after.length!==1||e.before.length>1||e.after[0].grantId!==e.grantId))return;
    if(e.after.some(g=>!g.servicePrincipalId||!g.capabilityId||!g.validFrom||!g.validUntil))return;
    if(e.size!==(role?rows(card.beforeRoles)+rows(card.afterRoles):e.before.length+e.after.length))return;
    const title=(i+1)+' · '+(role?'Sostituzione del catalogo dei ruoli':index===2?(draft?'Verifica delle bozze':'Elaborazione dei CSV approvati'):e.after[0].servicePrincipalId+' — '+capabilityName(e.after[0].capabilityId,false));
    const article=text('article','',$('policy'));
    text('h3',title,article);
    text('p','Motivazione proposta · '+e.reason,article);
    for(const [side,caption] of [['before','Prima'],['after','Dopo la conferma']]){
     const box=text('div','',article);
     if(index===2){
      if(draft)csvRule(e[side],box,caption);
      else executionRule(e[side],box,caption);
     }else{
      text('h4',caption,box);
      const content=text('div','',box);
      if(role)catalogue(card[side+'Roles'],content);
      else grant(e[side][0],content);
     }
    }
    if(index===2&&!draft)rotation(e,article);
    text('option',title,$('entry')).value=String(i+1);
    displayed.push(article);
   });
  }
  if(globalThis.MutationObserver) {
   observer=new MutationObserver(()=>{
    displayed.length=0;
    controls(false);
    ThsSession.turn('stale');
    message('La scheda è cambiata. Riapri la proposta per verificarla.');
   });
   observer.observe($('policy'),{subtree:true,childList:true,attributes:true,attributeFilter:['hidden','style','class']});
  }
 }
 function controls(enabled){
  ThsSession.limit($('changes'),!enabled||!batch()||!complete());
  $('feedback').hidden=!batch()||card.state!=='PENDING';
  ThsSession.limit($('confirm'),!enabled||!complete()||!$('checked').checked||Boolean(card?.constraintViolations?.length));ThsSession.limit($('reject'),!enabled);$('checked').disabled=!enabled;}
 $('checked').onchange=()=>controls(!busy&&card?.state==='PENDING');
 async function permissions(policyRef,after){
  const query=after?'?'+new URLSearchParams({policyRef,after}):'';
  const url='/trusted-human/authorization/api/permissions'+query;
  const options={credentials:'same-origin',cache:'no-store',headers:{Accept:'application/json'}};
  const r=await (ThsSession.read?ThsSession.read(url,options):ThsSession.fetch(url,options));
  if(!r.ok||r.redirected)throw new Error('Elenco non disponibile. Ricarica la pagina e verifica i permessi.');
  const data=await r.json(),page=data.page;
  csrfHeader=data.csrfHeader;csrfToken=data.csrfToken;
  if(!csrfHeader||!csrfToken||!page?.policyRef||!Array.isArray(page.rows))throw new Error('Elenco incompleto.');
  $('heading').textContent='Permessi configurati';
  const body=$('permission-rows');
  body.replaceChildren();
  for(const {grant:g,assignmentId,role,rule} of page.rows){
   const tr=text('tr','',body);
   const who=[g.servicePrincipalId&&'Servizio '+g.servicePrincipalId,g.subjectId,
    g.constraints?.externalRoleRef&&'Ruolo IAM '+g.constraints.externalRoleRef,
    g.organizationId?.trim()&&'Organizzazione '+g.organizationId,role].filter(Boolean);
   text('td',who.join(' · '),tr);
   const action=text('td',effectName(g.constraints)+' · '+capabilityName(g.capabilityId),tr);
   const details=text('details','',action);
   text('summary','Vincoli e identificativo',details);
   text('p',g.grantId,details);
   limits(g,text('dl','',details));
   text('td',when(g.validFrom),tr);
   text('td',when(g.validUntil),tr);
   const target=assignmentId?'assegnazione '+assignmentId:rule?'intera regola '+rule:
    g.constraints?.effect==='DENY'?'diniego':'permesso';
   const button=text('button','Proponi revoca '+target,text('td','',tr));
   button.type='button';
   const actor=r.headers.get('X-OUF-Review-Actor');
   button.onclick=async()=>{
    if(busy)return;
    const reason=$('revocation-reason').value.trim();
    if(!reason){message('Indica il motivo della revoca.');$('revocation-reason').focus();return;}
    const intent=JSON.stringify([actor,page.policyRef,g,role,rule,assignmentId,reason]);
    if(!actor || revocation?.intent!==intent)revocation={intent,requestId:crypto.randomUUID()};
    const previous={requestId:revocation.requestId,policyRef:page.policyRef,grantId:g.grantId,reason};
    busy=true;button.disabled=true;ThsSession.turn('saving');
    try{
     const answer=await ThsSession.fetch('/trusted-human/authorization/api/revocations',{
      method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json',[csrfHeader]:csrfToken},
      body:JSON.stringify(previous)});
     if(!answer.ok||answer.redirected)throw new Error();
     const receipt=await answer.json();
     if(!receipt.proposalId)throw new Error();
     location.assign('?proposal='+encodeURIComponent(receipt.proposalId));
    }catch{
     busy=false;ThsSession.turn('unknown');
     if(!ThsSession.denied) {
      await refresh(policyRef,after);
      message('Esito della proposta non verificato. Controlla i permessi e conferma di nuovo solo se necessario.');
     }
    }
   };
  }
  $('more').hidden=!page.nextAfter;
  $('more').onclick=()=>refresh(page.policyRef,page.nextAfter);
  $('permissions').hidden=false;$('logout').disabled=false;
  ThsSession.bind(JSON.stringify([page.policyRef,r.headers.get('X-OUF-Review-Actor')]),[$('revocation-reason')]);
  ThsSession.turn('permissions');
  message(page.rows.length?'Politica '+page.policyRef+(page.nextAfter?' · Altri permessi nella pagina successiva.':''):'Nessun permesso configurato.');
 }
 async function load(verified){
  if(!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id||''))throw new Error('Apri il collegamento associato alla proposta.');
  const r=verified?null:await submit(null,{credentials:'same-origin',cache:'no-store',headers:{Accept:'application/json'}});
  if(!verified&&(!r.ok||r.redirected))throw new Error('Proposta non accessibile. Verifica account IAM e autorizzazioni.');
  const actor=verified?verified.actor:r.headers?.get('X-OUF-Review-Actor');
  const previous=card;
  const sameActor=reviewer===actor;
  reviewer=actor;
  const data=verified?verified.data:await r.json();card=data.card;csrfHeader=data.csrfHeader;csrfToken=data.csrfToken;
  if(card.proposalId!==id||!csrfHeader||!csrfToken)throw new Error('Risposta di revisione non valida.');
  const same=sameActor && previous && previous.proposedHash===card.proposedHash && previous.revision===card.revision;
  const entry=same ? $('entry').value : '';
  if (!same) { $('checked').checked=false; $('comment').value=''; }
  observer?.disconnect();
  displayed.length=0;
  $('policy').replaceChildren();
  $('entry').replaceChildren();
  $('policy').hidden=true;
  $('single').hidden=false;
  $('logout').disabled=false;
  context();
  catalogueAdditions(card.addedCapabilities||[]);
  constraintWarnings();
  $('reason').textContent=card.renewal?'Rinnovo dei permessi':`Motivo: ${card.reason}`;
  if(batch())policy();
  else if(card.renewal)renewal(card.renewal);
  else if(card.csvExecution){
   executionRule(card.csvExecution.before,$('before'),'Regola attuale');
   executionRule(card.csvExecution.after,$('after'),card.csvExecution.after.length?'Regola proposta':'Revoca');
   rotation(card.csvExecution,$('after'));
  }else if(card.csvDraft){
   csvRule(card.csvDraft.before,$('before'),'Regola attuale');
   csvRule(card.csvDraft.after,$('after'),card.csvDraft.after.length?'Concessione':'Revoca');
  }else if(card.afterRoles){catalogue(card.beforeRoles,$('before'));catalogue(card.afterRoles,$('after'));}else{grant(card.before,$('before'),card.beforeCapabilityRevision);grant(card.after,$('after'),card.afterCapabilityRevision);}renderDetails();$('review').hidden=false;
  if (entry) $('entry').value=entry;
  ThsSession.bind(JSON.stringify([id,card.proposedHash,card.revision,card.state]),[$('checked'),$('entry'),$('comment')]);
  if (card.state==='EXPIRED') ThsSession.turn('expired');
  else if (card.state==='PENDING' && card.constraintViolations?.length)
    ThsSession.turn('permissions','Controlla i vincoli non rispettati. Per rifiutare premi «Rifiuta proposta».',$('reject'));
  else ThsSession.turn(card.state==='PENDING'?complete()?'permissions':'blocked':'done');
  controls(card.state==='PENDING');message(!complete()?'Scheda incompleta. Conferma disabilitata.':card.state==='PENDING'?'Verifica la modifica. Nessun permesso è ancora stato cambiato.':outcome());
 }
 // Only reads can repeat. A pending decision always returns to the person.
 // Never store the human decision, session, or token for replay after navigation.
 async function submit(action,options){
  if(!action && ThsSession.read)return ThsSession.read(endpoint,options);
  if(action&&!card.renewal&&!batch())return await ThsSession.fetch(endpoint+'/'+action,options);
  const waiting='Servizio in attesa. La pagina riprenderà da sola.';
  const key=(action?'renewal-wait:':'proposal-read:')+id;
  const deadline=action?Date.parse(card.expiresAt):Infinity;
  let check=false,state;
  try { state=JSON.parse(sessionStorage.getItem(key)); } catch { /* Continue in this page. */ }
  state ??= {attempt:0,next:0};
  state.start ??= Date.now();
  // Only the proposal itself expires. An old local cut-off is not an expiry.
  const save=()=>{try {sessionStorage.setItem(key,JSON.stringify(state));} catch { /* Continue in this page. */ }};
  const clear=()=>{try {sessionStorage.removeItem(key);} catch { /* No storage. */ }};
  for(;;){
   state.deadline=deadline;
   const delay=Math.max(0,state.next-Date.now());
   if(!(Date.now()+delay<state.deadline))throw new Error('Verifica lo stato della proposta. Il tempo per riprovare è terminato.');
   if(delay){ThsSession.turn('retry');message(waiting);await (ThsSession.waitUntil ? ThsSession.waitUntil(state.next) : new Promise(resolve=>setTimeout(resolve,delay)));}
   if(Date.now()>=state.deadline)continue;
   state.attempt++;
   save();
   let r;
   try{
    const signal=globalThis.AbortSignal?.timeout?.(Math.max(1,Math.min(30000,state.deadline-Date.now())));
    r=!action?await ThsSession.fetch(endpoint,{...options,signal}):
       check?await ThsSession.fetch(endpoint,{credentials:'same-origin',cache:'no-store',signal}):
       await ThsSession.fetch(endpoint+'/'+action,{...options,signal});
   }catch(error){
    if(!(error instanceof TypeError)&&error.name!=='TimeoutError')throw error;
   }
   if(r&&!ThsSession.temporary(r.status)){
    if(!action){
     clear();
     return r;
    }
    if(!check||!r.ok||r.redirected){clear();return r;}
    const data=await r.json(), fresh=data.card;
    if(!reviewer||reviewer!==r.headers.get('X-OUF-Review-Actor')||fresh.proposalId!==id||fresh.proposedHash!==card.proposedHash){
     clear();
     $('review').hidden=true;
     ThsSession.turn('unknown');message('La persona o la proposta è cambiata. Riapri la pagina.');
     return null;
    }
    if(fresh.state!=='PENDING'){clear();await load({actor:reviewer,data});return null;}
    const changed=fresh.revision!==card.revision||fresh.expiresAt!==card.expiresAt;
    if(action==='confirm'&&!complete())throw new Error('Scheda incompleta. Conferma disabilitata.');
    clear();
    await load({actor:reviewer,data});
    $('checked').checked=false;
    controls(true);
    message(changed?'La scheda è cambiata. Verifica e conferma la nuova proposta.':'La decisione non risulta registrata. Ricontrolla la proposta e conferma di nuovo.');
    return null;
   }
   check=true;
   const retry=r?.headers.get('Retry-After');
   const floor=retry&&isNaN(Number(retry))?Date.parse(retry):Date.now()+Number(retry||0)*1000;
   const seconds=[5,15,60,300,900][Math.min(4,(state.failures||0))];
   state.failures=(state.failures||0)+1;
   state.alertOpen=state.attempt>=128 || Date.now()-state.start>=86400000;
   const wait=state.alertOpen?900000:Math.min(900000,seconds*1000*(1+Math.random()/5));
   state.next=Math.max(floor || 0,Date.now()+wait);
   save();
  }
 }
 async function decide(action,feedback){
  if((action==='confirm'||feedback)&&!complete())return;
  const body={expectedHash:card?.proposedHash};
  if(batch()&&action==='confirm')body.shownEntries=displayed.length;
  if(feedback)body.feedback=feedback;
  if(busy||card?.state!=='PENDING'||(action==='confirm'&&(!$('checked').checked||card.constraintViolations?.length)))return;
  const view=ThsSession.epoch;
  ThsSession.turn('saving');busy=true;$('logout').disabled=true;controls(false);$('decision').setAttribute('aria-busy','true');
  message(action==='confirm'?'Pubblicazione in corso… Attendi l’esito.':feedback?'Invio della richiesta di modifiche…':'Rifiuto in corso… Attendi l’esito.');
  const slow=setTimeout(()=>message('La risposta sta richiedendo più tempo. Non ripetere la conferma; attendi l’esito oppure ricarica la pagina per verificarlo.'),8000);
  try{
   const r=await submit(action,{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json','If-Match':`"${card.revision}"`,[csrfHeader]:csrfToken},body:JSON.stringify(body)});
   if(!r)return;
   if(!r.ok||r.redirected){if([409,410,412].includes(r.status)){ThsSession.turn('stale');message('La proposta è scaduta o il contesto è cambiato. Prepara una nuova proposta.');return;}
    if([401,403].includes(r.status)){ThsSession.turn('blocked');message('Verifica i permessi per questa proposta.');return;}throw new Error('Esito non verificato. Ricarica la pagina per leggere lo stato della proposta; se necessario accedi nuovamente con IAM. Non ripetere la conferma senza verificarlo.');}
   const result=await r.json();
   if(!['PUBLISHED','REJECTED'].includes(result.state)||(result.state==='PUBLISHED'&&!result.finalPolicyRef))throw new Error('Esito non verificato. Ricarica la pagina per leggere lo stato della proposta.');
   ThsSession.turn(action==='reject'?'rejected':feedback?'changes':'done');Object.assign(card,result);controls(false);context();constraintWarnings();renderDetails();message(outcome());
  }catch(e){
   clearTimeout(slow);
   ThsSession.turn('unknown');
   message('Esito da verificare. Nessuna nuova conferma inviata.');
   $('checked').checked=false;
   if(!ThsSession.denied && view===ThsSession.epoch) {
    busy=false;
    await refresh();
    if(!card || $('review').hidden)return;
    controls(card.state==='PENDING');
    if(card.state==='PENDING')message('Proposta ancora in attesa. Verifica le scelte prima di confermare di nuovo.');
   }
  }
  finally{busy=false;ThsSession.idle?.();$('logout').disabled=false;clearTimeout(slow);$('decision').setAttribute('aria-busy','false');$('decision-status').focus();}
 }
 $('logout').onclick=async()=>{
  if(busy)return;
  const view=ThsSession.epoch;
  busy=true;ThsSession.turn('saving','Chiudo la sessione.');
  $('logout').disabled=true;
  try{
   const r=await ThsSession.fetch('/trusted-human/authorization/logout',{method:'POST',credentials:'same-origin',headers:{[csrfHeader]:csrfToken}});
   if(r.status!==204||r.redirected)throw new Error();
   busy=true;if(card)controls(false);else $('permissions').hidden=true;$('review').hidden=true;ThsSession.turn('done');
   $('status').textContent='Sessione chiusa.';
  }catch{
   busy=false;ThsSession.turn('unknown');
   $('logout').disabled=false;
   ThsSession.idle?.();
   if(!ThsSession.denied && view===ThsSession.epoch)await refresh();
   $('status').textContent='Uscita non verificata. Controlla lo stato prima di riprovare.';
  }
 };
 $('decision').onsubmit=e=>{e.preventDefault();decide('confirm');};$('reject').onclick=()=>decide('reject');
 $('changes').onclick=()=>{
  const entry=Number($('entry').value),comment=$('comment').value;
  if(!batch()||!Number.isInteger(entry)||entry<1||entry>card.entryCount||!comment.trim()||comment.length>1000){
   message('Scegli una voce e scrivi la modifica richiesta.');return;
  }
  decide('reject',{entry,comment});
 };
 async function refresh(policyRef,after){
  if(busy)return;
  busy=true;$('logout').disabled=true;
  ThsSession.turn('reading');
  try{
   if(id===null){
    $('permissions').hidden=true;
    await permissions(policyRef,after);
   }else await load();
  }
  catch(e){ThsSession.turn('unknown');message(e.message);$('review').hidden=true;}
  finally{busy=false;ThsSession.idle?.();}
 }
 ThsSession.monitor?.(refresh,{busy:()=>busy});
 refresh();
})();

