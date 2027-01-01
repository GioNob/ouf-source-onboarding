'use strict';
(() => {
  const $ = id => document.getElementById(id);
  const flow = location.pathname.split('/')[2];
  const semantic = flow === 'semantic';
  const params = new URLSearchParams(location.search);
  const ids = (params.get('challenges') || params.get('challenge') || '').split(',');
  const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
  const cards = new Map();
  let busy = false;
  const status = (text, error = false) => { if ($('status').textContent!==text) $('status').textContent = text; $('status').classList.toggle('error', error); };
  function element(tag, value, parent) { const e = document.createElement(tag); e.textContent = String(value ?? '—'); parent.append(e); return e; }
  // BEGIN CSV VERSION
  function csvDifferenceText(item) {
    const before='riga '+(item.previousOrdinal+1)+' della versione '+item.previousSequenceNo;
    const here='Riga '+(item.ordinal+1);
    const note=item.uncertain?' (corrispondenza incerta)':'';
    switch(item.action) {
      case 'NEW': return here+' · nuovo oggetto';
      case 'RECOGNIZED': return here+' · già presente alla '+before;
      case 'RETURNED': return here+' · torna attivo, prima alla '+before;
      case 'KEPT': return 'Resta invariato · '+before+note;
      case 'CEASED': return 'Cessa di essere attivo · '+before+note;
    }
  }

  function csvButton(parent,label,run) {
    const button=element('button',label,parent);
    button.type='button';
    button.onclick=async()=>{
      if(button.disabled) return;
      button.disabled=true;
      try { await run(); }
      catch { if(!ThsSession.denied) status('Impossibile completare la richiesta. Aggiorna la pagina.',true); }
      finally { button.disabled=false; }
    };
    return button;
  }

  async function csvRequest(url,auth,payload,read=false) {
    const options={credentials:'same-origin',cache:'no-store',redirect:'error'};
    if(payload) {
      options.method='POST';
      options.headers={'Content-Type':'application/json',[auth.csrfHeader]:auth.csrfToken};
      options.body=JSON.stringify(payload);
    }
    const start=Date.now();
    for(let n=0;n<128 && Date.now()-start<86400000;n++) {
      let response;
      try {
        response=await (!payload?ThsSession.read(url,options):read?
          ThsSession.observation(url,String(payload.offset??payload.revision),options):ThsSession.fetch(url,options));
        if(response.ok && response.status!==202) return await response.json();
        if(response.status!==202 && !ThsSession.temporary(response.status)) {
          const message={403:'Permesso non più disponibile.',409:'La versione è cambiata. Riapri la scheda.',
            410:'La richiesta è scaduta. Ripeti il confronto.',412:'Ricarica la scheda aggiornata.',
            422:'Controlla la scelta e le corrispondenze tra le colonne.'};
          status(message[response.status] || 'Richiesta non disponibile.',true);
          return null;
        }
      } catch(error) {
        if(ThsSession.denied || !ThsSession.interrupted(error)) throw error;
      }
      ThsSession.turn('retry','Attendo il servizio per riprendere la stessa richiesta.');
      const hint=response?.headers.get('Retry-After');
      const delay=/^\d+$/.test(hint)?Number(hint):Math.max(0,((Date.parse(hint)||0)-Date.now())/1000);
      await ThsSession.waitUntil(Date.now()+ThsSession.backoff(n,delay));
      // Recheck the session after an ambiguous write. Only these journalled commands replay the identical bytes.
      if(payload && !read && !(await ThsSession.read('./',{credentials:'same-origin',cache:'no-store'})).ok) return null;
    }
    status('Attesa prolungata. Verifica lo stato prima di proseguire.',true);
    return null;
  }

  function csvPages(parent,auth,id,revision) {
    const panel=element('section','',parent);
    const root='api/'+id+'/csv-version/';
    let hash;
    const history=[];
    async function show(offset) {
      panel.replaceChildren();
      element('p','Verifico i permessi e leggo le differenze…',panel);
      try {
        if(!hash) {
          const state=await csvRequest(root+'lookup',auth,{revision},true);
          if(!state || state.practiceRef!==id || state.revision!==revision) return;
          if(!state.comparisonHash) return status(state.state==='EXPIRED'?'Confronto scaduto. Avvia una nuova revisione.':'Il confronto non è pronto.',true);
          hash=state.comparisonHash;
        }
        const page=await csvRequest(root+'differences',auth,{revision,comparisonHash:hash,offset,limit:25},true);
        if(!page || page.offset!==offset || page.comparisonHash!==hash || page.revision!==revision) return;
        panel.replaceChildren();
        element('h4','Differenze dalla numero '+(offset+1),panel);
        const list=element('ul','',panel);
        for(const change of page.items) element('li',csvDifferenceText(change),list);
        if(history.length) csvButton(panel,'Differenze precedenti',()=>show(history.pop()));
        if(page.nextOffset!==null) csvButton(panel,'Differenze successive',()=>{ history.push(offset); return show(page.nextOffset); });
        csvButton(panel,'Nascondi differenze',()=>{ panel.replaceChildren(); history.length=0; });
      } finally {
        if(!panel.querySelector('ul')) panel.replaceChildren();
      }
    }
    csvButton(parent,'Mostra differenze',()=>{ history.length=0; return show(0); });
  }

  async function csvStandalone(view,auth) {
    const panel=$('cards'), id=params.get('practice'), revision=Number(params.get('revision'));
    const root='api/'+id+'/csv-version/';
    for(const id of ['intro','actions']) $(id).hidden=true;
    $('refresh').onclick=()=>location.reload();
    let finished=false;
    const done=text=>{ finished=true; panel.replaceChildren(); status(text); ThsSession.turn('changes',text); };
    if(view==='destinations') {
      const ref=params.get('selectionRef');
      if(!uuid.test(ref)) return status('Collegamento non valido.',true);
      $('title').textContent='Quale elenco vuoi aggiornare?';
      const url='api/destinations/'+ref;
      async function show(offset) {
        panel.replaceChildren();
        const page=await csvRequest(url+'?offset='+offset+'&limit=25',auth);
        if(!page || page.selectionRef!==ref) return;
        status('Scegli un elenco pubblicato oppure creane uno nuovo.');
        ThsSession.turn('choices','Scegli la destinazione del file.');
        async function choose(mode,optionId) {
          const body={expectedVersion:page.version,commandKey:crypto.randomUUID(),mode,optionId};
          if((await csvRequest(url+'/choose',auth,body))?.state==='SELECTED') done('Scelta registrata. Torna in chat.');
        }
        csvButton(panel,'Crea un nuovo elenco',()=>choose('NEW',null));
        for(const row of page.items) {
          const section=element('article','',panel);
          element('h2',row.name,section);
          if(row.visibleSince) element('p','Visibile dal '+new Date(row.visibleSince).toLocaleString('it-IT')+
            (row.visibleRows===null?'':' · '+row.visibleRows+' righe'),section);
          const button=csvButton(section,'Aggiorna questo elenco',()=>choose('REPLACE',row.optionId));
          if(row.reasonCode==='CSV_BEFORE_VERSIONS') {
            button.disabled=true;
            element('p','Elenco precedente al versionamento. Puoi consultarlo, ma manca una base verificabile per aggiornarlo.',section);
          }
        }
        if(offset) csvButton(panel,'Pagina precedente',()=>show(Math.max(0,offset-25)));
        if(page.nextOffset!==null) csvButton(panel,'Pagina successiva',()=>show(page.nextOffset));
      }
      ThsSession.monitor(()=>finished?location.reload():show(0),{suspend:()=>panel.replaceChildren()});
      return show(0);
    }
    if(!uuid.test(id) || !Number.isInteger(revision) || revision<1) return status('Collegamento non valido.',true);
    if(view==='rename') {
      $('title').textContent='Conferma le colonne rinominate';
      ThsSession.monitor(()=>location.reload(),{suspend:()=>panel.replaceChildren()});
      const {previous,current,configurationHash}=auth.rename;
      status('Abbina ogni colonna rinominata alla nuova intestazione. Lascia vuote le altre.');
      ThsSession.turn('choices','Controlla le corrispondenze prima di confermare.');
      const pairs=new Map(), editor=element('section','',panel);
      const add=()=>{
        const line=element('p','',editor);
        function column(text,names) {
          const label=element('label',text,line), select=element('select','',label);
          element('option','Scegli una colonna',select).value='';
          names.slice(0,512).forEach((name,i)=>{ element('option',(i+1)+' · '+name,select).value=i; });
          return select;
        }
        const from=column('Prima ',previous), to=column('Ora ',current);
        pairs.set(line,{from,to});
        csvButton(line,'Rimuovi',()=>{ pairs.delete(line); line.remove(); });
      };
      add();
      csvButton(panel,'Aggiungi corrispondenza',()=>{ if(pairs.size<512) add(); });
      csvButton(panel,'Conferma rinomina',async()=>{
        const rows=[...pairs.values()].filter(p=>p.from.value || p.to.value);
        if(!rows.length || rows.some(p=>!p.from.value || !p.to.value)) return status('Completa le coppie di colonne.',true);
        const body={revision,configurationHash,commandKey:crypto.randomUUID(),
          pairs:rows.map(p=>({fromOrdinal:Number(p.from.value),toOrdinal:Number(p.to.value)}))};
        if(await csvRequest(root+'rename',auth,body)) done('Rinomina registrata. La nuova revisione sarà verificata.');
      });
      return;
    }
    $('title').textContent='Confronto con la versione pubblicata';
    async function lookup() {
      panel.replaceChildren();
      const info=await csvRequest(root+'lookup',auth,{revision},true);
      if(!info || info.practiceRef!==id || info.revision!==revision) return;
      if(info.comparisonHash) csvPages(panel,auth,id,revision);
      if(!info.renewable) {
        const ready=!!info.comparisonHash;
        const text=ready?'Confronto disponibile.':info.state==='EXPIRED'?'Confronto scaduto. Avvia una nuova revisione.':
          ['STALE','BLOCKED'].includes(info.state)?'Confronto non disponibile. Rileggi la pratica.':'Confronto in corso. Aggiorna per verificarlo.';
        status(text);
        ThsSession.turn(ready?'choices':'blocked',text);
        return;
      }
      status('I tentativi previsti sono esauriti. Puoi autorizzare una nuova serie di tentativi.');
      ThsSession.turn('choices','Indica il motivo e i limiti del rinnovo.');
      const reason=element('select','',element('label','Motivo ',panel));
      for(const [code,text] of Object.entries({RETRY_AFTER_SERVICE_RECOVERY:'Servizio ripristinato',
        RETRY_AFTER_CAPACITY_RECOVERY:'Capacità disponibile',RETRY_AFTER_CONFIGURATION_RECOVERY:'Configurazione corretta',
        RETRY_RECONCILIATION:'Verifica di un esito incerto'})) element('option',text,reason).value=code;
      function amount(label,value,max) {
        const field=element('input','',element('label',label,panel));
        Object.assign(field,{type:'number',min:1,max,value,required:true});
        return field;
      }
      const attempts=amount('Tentativi ',32,128), seconds=amount('Durata in secondi ',3600,86400);
      csvButton(panel,'Rinnova i tentativi',async()=>{
        if(!attempts.reportValidity() || !seconds.reportValidity()) return;
        const body={revision,version:info.version,decisionRef:crypto.randomUUID(),reason:reason.value,
          attempts:attempts.valueAsNumber,seconds:seconds.valueAsNumber};
        if(await csvRequest(root+'renew',auth,body)) done('Rinnovo registrato. Il confronto riprenderà rispettando le attese già stabilite.');
      });
    }
    ThsSession.monitor(async()=>{
      if(finished) return location.reload();
      // Only a new GET can re-open a tab suspended by the session monitor.
      const fresh=await ThsSession.read('./',{credentials:'same-origin',cache:'no-store'});
      if(fresh.ok) { await fresh.text(); return lookup(); }
    },{suspend:()=>panel.replaceChildren()});
    return lookup();
  }
  if(!semantic && ['destinations','csv-version','rename'].includes(params.get('view'))) {
    const context=document.querySelector('meta[name="csv-review"]');
    if(context) {
      csvStandalone(params.get('view'),JSON.parse(context.content)).catch(()=>{
        if(!ThsSession.denied) status('Rileggi la pratica per verificare lo stato.',true);
      });
      return;
    }
  }
  // END CSV VERSION
  function detail(label, value, parent) { const e = document.createElement('details'); element('summary', label, e); element('pre', JSON.stringify(value, null, 2), e); parent.append(e); }
  function sourceLink(parent, label, value) {
    if (!value) return;
    let url;
    try { url = new URL(value); } catch { /* Preserve non-web identifiers as text. */ }
    if (url && ['https:', 'http:'].includes(url.protocol) && !url.username && !url.password) {
      const link = element('a', label, parent);
      link.href = url.href; link.target = '_blank'; link.rel = 'noopener noreferrer';
    } else element('span', label, parent);
  }
  function termDetails(term) {
    const unit = [term?.unit?.label, term?.unit?.iri].filter(Boolean).join(' · ');
    return [term?.datatype && 'Tipo di dato · ' + term.datatype, unit && 'Unità · ' + unit,
      term?.vocabularyRef && 'Vocabolario · ' + term.vocabularyRef].filter(Boolean).join(' · ');
  }
  function duplicateWarnings(card) {
    const warnings = new Set();
    if (Array.isArray(card.possibleDuplicates)) for (const match of card.possibleDuplicates) {
      if (match?.status === 'PENDING') warnings.add('Un possibile doppione è in attesa di revisione.');
      else if (match?.status === 'ACTIVE' && match.semanticId) warnings.add('Possibile doppione già pubblicato · ' + match.semanticId);
    }
    return [...warnings];
  }
  function semanticSummary(card, article, singleDecision = true) {
    const types = {CLASS:'della classe', PROPERTY:'della proprietà', RELATIONSHIP:'della relazione',
      DATATYPE:'del tipo strutturato', VALUE_MAP:'della mappa di valori', VOCABULARY:'del vocabolario',
      CONCEPT:'del concetto', ONTOLOGY:'dell’ontologia'};
    const source = card.adoptionProvenance || {};
    const label = card.label_json?.it || card.local_name || card.semantic_id;
    const english = card.label_json?.en;
    const open = card.status === 'OPEN' && !expired(card);
    const nativeType = !card.adoptionProvenance &&
      {DATATYPE:'il tipo strutturato', VALUE_MAP:'la mappa di valori'}[card.artifact_type];
    const heading = !singleDecision ? 'Termine in revisione' : nativeType
      ? (open ? 'Stai approvando ' + nativeType : 'Richiesta di approvazione ' + types[card.artifact_type])
      : (open ? 'Stai approvando l’adozione' : 'Richiesta di adozione') + ' ' + (types[card.artifact_type] || 'della definizione');
    element('h2', `${heading} «${label}»${english ? ' (' + english + ')' : ''}`, article);
    const facts = document.createElement('dl');
    const fact = (name, value) => { element('dt', name, facts); return element('dd', value, facts); };
    const iri = source.canonicalUri || card.semantic_id;
    const id = fact('Identificativo (IRI)', '');
    sourceLink(id, iri, iri);
    if (source.sourceLocation && source.sourceLocation !== iri) {
      id.append(' · '); sourceLink(id, 'Consulta la fonte', source.sourceLocation);
    }
    if (card.semantic_id && card.semantic_id !== iri) fact('Identificativo nel registro', card.semantic_id);
    const poi = /^https?:\/\/w3id\.org\/italia\/onto\/POI\/?$/.test(card.namespace);
    fact('Ontologia di provenienza (namespace)', poi ? `Punti di interesse (POI) · ${card.namespace}` : card.namespace);
    const publisher = source.publisher;
    const agid = /^https?:\/\/spcdata\.digitpa\.gov\.it\/Amministrazione\/agid\/?$/i.test(publisher);
    fact('Editore (publisher)', agid ? `Agenzia per l’Italia Digitale (AgID) · ${publisher}` : publisher);
    if (card.authority_ref && card.authority_ref !== publisher) fact('Autorità di riferimento', card.authority_ref);
    fact('Descrizione', card.description_json?.it || card.description_json?.en ||
      card.definition_json?.description?.it || 'Descrizione non disponibile nella fonte.');
    /* references */ if (card.definition_json?.contract==='ReferenceDefinitionV1') {
    /* references */ const d=card.definition_json;
    /* references */ fact('Provenienza',d.origin);
    /* references */ fact('Relazione',d.iri);
    /* references */ fact('Inversa',d.inverseIri);
    /* references */ fact('Tipi collegati',d.domain+' → '+d.range);
    /* references */ fact('Numero massimo per voce in uscita',d.maxOut??'Nessun limite dichiarato');
    /* references */ fact('Numero massimo per voce in entrata',d.maxIn??'Nessun limite dichiarato');
    /* references */ for(const p of d.profiles) fact('Confronto '+p.id,p.modes.join(' · ')+(p.precise?' · richiede conferma di precisione':''));
    /* references */ }
    const details = termDetails(card.definition_json);
    if (details) fact('Dettagli del termine', details);
    if (source.license) fact('Licenza', source.license);
    fact('Versione semantica', card.semantic_version); fact('Revisione', card.revision_no);
    const date = new Date(card.expires_at);
    fact('Scadenza della richiesta', Number.isFinite(date.valueOf()) ? date.toLocaleString('it-IT', {timeZoneName:'short'}) : card.expires_at);
    article.append(facts);
    if (card.artifact_type === 'DATATYPE' && card.datatypeReview?.componenti) datatypeSummary(card.datatypeReview, article);
    if (card.artifact_type === 'VALUE_MAP' && hasValueMapReview(card)) valueMapSummary(card.valueMapReview, article);
    const warnings = duplicateWarnings(card);
    if (card.artifact_type === 'VALUE_MAP' && !hasValueMapReview(card)) warnings.push('Dettagli della mappa di valori non disponibili. Ricarica la richiesta per poterla approvare.');
    if (source.licenseWarning || ((singleDecision || card.adoptionProvenance) && !nativeType && !source.license)) warnings.push(source.licenseWarning || 'Licenza non indicata nella fonte.');
    for (const finding of card.validationFindings || []) {
      warnings.push(typeof finding === 'string' ? finding : finding.message || finding.code || JSON.stringify(finding));
    }
    if (warnings.length) {
      const section = document.createElement('section'); section.className = 'warnings';
      element('h3', 'Avvisi da esaminare', section);
      const list = document.createElement('ul');
      for (const warning of warnings) element('li', warning, list);
      section.append(list); article.append(section);
    }
    if (!singleDecision) return;
    element('h3', 'Cosa comporta l’approvazione', article);
    element('p', 'Approvi questa revisione. Con il successivo comando «Pubblica» la definizione diventa pubblicata e utilizzabile nei mapping delle fonti dell’ente. Non modifica dati esistenti e può essere deprecata in seguito.', article);
  }
  function hasValueMapReview(card) {
    const review = card.valueMapReview;
    return !!review?.name && !!review.targetVocabulary?.semanticId && !!review.targetVocabulary?.publicationSetId
      && Array.isArray(review.entries) && review.entries.length > 0 && review.entryCount === review.entries.length
      && review.entries.every(entry => typeof entry?.code === 'string' && typeof entry.concept === 'string');
  }
  function valueMapSummary(review, article) {
    const section = element('section', '', article);
    section.className = 'value-map-review';
    element('h3', review.name, section);
    const facts = element('dl', '', section);
    const fact = (name, value) => { element('dt', name, facts); element('dd', value, facts); };
    const vocabulary = review.targetVocabulary;
    fact('Vocabolario di destinazione', vocabulary.label || vocabulary.semanticId);
    fact('Identificativo (IRI)', vocabulary.semanticId);
    fact('Set di pubblicazione', vocabulary.publicationSetId);
    fact('Numero di voci', review.entryCount);
    if (review.sourceColumn?.fieldName) {
      fact('Colonna sorgente', review.sourceColumn.fieldName);
      if (review.sourceColumn.sourceId) fact('Identificativo della fonte', review.sourceColumn.sourceId);
    }

    const entries = scrollTable('Codici e concetti associati', ['Codice', 'Concetto'], section, 'value-map-scroll');
    for (const entry of review.entries) {
      const row = element('tr', '', entries);
      element('th', entry.code, row).scope = 'row';
      const concept = element('td', entry.conceptLabel || entry.concept, row);
      if (entry.conceptLabel && entry.conceptLabel !== entry.concept) element('small', entry.concept, concept);
    }
    if (!review.changes) return;
    element('h4', 'Differenze rispetto alla versione precedente', section);
    const {added = [], removed = [], changed = []} = review.changes;
    element('p', `${added.length} aggiunti · ${removed.length} rimossi · ${changed.length} modificati`, section);
    if (added.length + removed.length + changed.length === 0) return;
    const changes = scrollTable('Modifiche ai codici', ['Codice', 'Modifica'], section, 'value-map-scroll');
    const changeRow = (code, change) => {
      const row = element('tr', '', changes);
      element('th', code, row).scope = 'row';
      return element('td', change, row);
    };
    for (const code of added) changeRow(code, 'Aggiunto');
    for (const code of removed) changeRow(code, 'Rimosso');
    for (const {code, from, to} of changed) {
      const cell = changeRow(code, 'Modificato');
      element('small', 'Prima · ' + from, cell);
      element('small', 'Dopo · ' + to, cell);
    }
  }
  function datatypeSummary(review, article) {
    const title = 'Componenti del tipo strutturato';
    const scroll = element('div', '', article);
    scroll.className = 'field-scroll datatype-components';
    scroll.tabIndex = 0;
    scroll.setAttribute('role', 'region');
    scroll.setAttribute('aria-label', title);
    const table = element('table', '', scroll);
    element('caption', title, table);
    const header = element('tr', '', element('thead', '', table));
    for (const title of ['Nome', 'Tipo', 'Cardinalità', 'Obbligatorio', 'Vincoli']) {
      element('th', title, header).scope = 'col';
    }
    const body = element('tbody', '', table);
    for (const c of review.componenti) {
      const row = element('tr', '', body);
      element('th', c.etichetta ? c.nome + ' · ' + c.etichetta : c.nome, row).scope = 'row';
      for (const value of [c.tipo, c.cardinalità, c.obbligatorio, c.vincoli]) element('td', value, row);
    }
    if (!review.versionePrecedente && !review.differenze?.length) return;
    element('h3', 'Differenze rispetto alla versione precedente', article);
    element('p', review.versionePrecedente, article);
    if (!review.differenze?.length && review.versionePrecedente !== 'Prima pubblicazione') {
      element('p', 'Nessuna differenza.', article);
    }
    for (const change of review.differenze || []) {
      element('h4', change.campo + ' · ' + change.modifica, article);
      for (const [key, title] of [['prima', 'Prima'], ['dopo', 'Dopo']]) {
        if (Object.prototype.hasOwnProperty.call(change, key)) {
          element('p', title + ' · ' + datatypeChangeText(change[key]), article);
        }
      }
    }
  }
  function datatypeChangeText(value) {
    if (Array.isArray(value)) return value.join(' → ');
    if (value === null || typeof value !== 'object') return String(value);
    if (!Object.hasOwn(value, 'cardinality')) return Object.entries(value).map(([language,label]) => language + ' · ' + label).join(', ');
    const constraints = {minInclusive:'Minimo incluso',maxInclusive:'Massimo incluso',maxLength:'Lunghezza massima',vocabularyRef:'Vocabolario'};
    return [value.name, typeNames[value.type] || value.type, value.cardinality === 'MANY' ? 'Più valori' : 'Un valore',
      value.required ? 'Obbligatorio' : 'Facoltativo', value.labels && datatypeChangeText(value.labels),
      ...Object.entries(value.constraints || {}).map(([key,bound]) => constraints[key] + ' ' + bound)].filter(Boolean).join(' · ');
  }
  const unavailable = 'non disponibile';
  function columnAudience(parent) {
    const levels=element('ol','',parent);
    element('li','Chi lavora in ouf e ha il permesso. La colonna nasce riservata.',levels);
    element('li','Le persone autorizzate, anche attraverso il chatbot. Se apri la colonna, potranno consultarla secondo i loro permessi.',levels);
    element('li','Tutti, su internet. Serve una pubblicazione separata in Open Data.',levels);
    element('small','Se restringi l’accesso, ciò che è già uscito non torna indietro. Le copie già scaricate restano a chi le ha ricevute.',parent);
  }
  const accessNames = {OPEN:'persone autorizzate, anche attraverso il chatbot', PERSONAL:'dato personale', SENSITIVE:'dato sensibile', RESTRICTED:'accesso riservato', ANONYMOUS:'dato anonimo'};
  const limitNames = {maxRows:'Righe massime', maxColumns:'Colonne massime', maxCellChars:'Caratteri massimi per cella'};
  const sectionNames = {FIELD:'Campo', IDENTITY:'Identità', SEMANTIC:'Riferimento semantico', LIMITS:'Limite', COMPOSITION:'Composizione', DATATYPE:'Tipo strutturato'};
  const typeNames = {string:'testo', integer:'numero intero', decimal:'numero decimale', date:'data', datetime:'data e ora',
    geometry:'geometria', concept:'concetto di vocabolario', boolean:'valore vero o falso'};
  const readerRules = {
    IDENTITY:'Mantiene il testo originale, anche quando è vuoto.',
    TEXT_NFC_TRIM_V1:'Uniforma i caratteri Unicode in forma NFC e rimuove gli spazi agli estremi.',
    INTEGER_V1:'Legge un numero intero di sole cifre con segno facoltativo.',
    INTEGER_GROUP_DOT_V1:'Legge un numero intero con il punto tra i gruppi di tre cifre.',
    DECIMAL_DOT_V1:'Legge un numero con il punto decimale.',
    DECIMAL_COMMA_V1:'Legge un numero con la virgola decimale.',
    DECIMAL_GROUP_DOT_COMMA_V1:'Legge un numero con punti per le migliaia e virgola per i decimali.',
    DECIMAL_GROUP_COMMA_DOT_V1:'Legge un numero con virgole per le migliaia e punto per i decimali.',
    BOOLEAN_IT_V1:'Legge come vero sì, si, s, vero, v, true o 1 e come falso no, n, falso, f, false o 0. Ignora maiuscole e spazi esterni.',
    DATE_ISO_V1:'Legge una data valida nel formato anno-mese-giorno.',
    DATE_DMY_V1:'Legge una data valida nel formato giorno/mese/anno.',
    DATE_DMY_DASH_V1:'Legge una data valida nel formato giorno-mese-anno.',
    DATETIME_ISO_OFFSET_V1:'Legge data e ora ISO con scarto orario esplicito e le riporta al tempo universale UTC. I secondi sono facoltativi, con al massimo nove cifre decimali.',
    DATETIME_LOCAL_ROME_V1:'Interpreta anno-mese-giorno e ora locale senza scarto nel fuso di Roma. I secondi sono facoltativi. Al cambio di ora rifiuta gli orari inesistenti o ambigui.',
    GEOJSON_V1:'Legge una geometria GeoJSON in EPSG:4326.',
    WKT_V1:'Legge una geometria WKT 2D o Z nel sistema di coordinate dichiarato. Le ordinate di misura M e ZM non sono ammesse',
    VALUE_MAP_V1:'Rimuove gli spazi esterni e cerca il codice esatto nella mappa pubblicata. Un codice sconosciuto produce un errore'
  };
  function readerText(reader, params = {}, valueMap) {
    if (!reader) return '—';
    const map = reader === 'VALUE_MAP_V1' && valueMap
      ? ['Mappa di valori ' + valueMap.name, 'Vocabolario di destinazione ' + valueMap.targetVocabulary,
         valueMap.entryCount + (valueMap.entryCount === 1 ? ' voce' : ' voci')].join(' · ')
      : params?.valueMapRef;
    return [readerRules[reader] || reader, params?.crs, map].filter(Boolean).join(' · ');
  }
  function expressionText(node, definitions) {
    if (node.items) return 'Elenco in ordine · ' + node.items.map(item => expressionText(item,definitions)).join(' · ');
    if (node.structured) return expressionText(node.structured,definitions);
    if (Object.hasOwn(node,'constructor')) return expressionText(node.constructor,definitions);
    if (node.fieldName) return node.fieldName + ' · ' + readerText(node.reader,node.transformParams);
    if (node.constructorId) {
      const rule = {
        POINT_FROM_LAT_LON_V1:'Crea un punto EPSG:4326 in ordine longitudine, latitudine. Occorrono entrambe le coordinate, entro ±180° e ±90° rispettivamente. Se entrambe mancano il punto è assente, se ne manca una sola la riga presenta un errore.',
        TEXT_JOIN_V1:'Unisce in ordine le parti presenti con il separatore ' + JSON.stringify(node.params?.separator) + '. Se mancano tutte, il testo è assente.',
        LIST_SPLIT_V1:'Divide il testo sul separatore ' + JSON.stringify(node.params?.separator) + ', legge ciascun elemento e scarta quelli assenti. Se non ne resta alcuno, l’elenco è assente. ' + readerText(node.params?.itemReader,node.params?.itemReaderParams)
      }[node.constructorId];
      return rule + ' ' + node.inputs.map(i => i.role + ' = ' + expressionText(i,definitions)).join(' · ');
    }
    const label = definitions[node.typeRef]?.label?.it || node.typeRef;
    return label + ' · ' + node.components.map(c => c.component + ' ← ' +
      expressionText(c,definitions)).join(' · ');
  }
  function definitionText(pin,definitions) {
    return [pin.label?.it || pin.semanticId,...pin.definition.components.map(c =>
      (c.labels?.it || c.name) + ' (' + c.name + ') · ' + (typeNames[c.type] || definitions[c.type]?.label?.it || c.type) +
      ' · ' + (c.cardinality === 'MANY' ? 'più valori' : 'un valore') + ' · ' + (c.required ? 'obbligatorio' : 'facoltativo') +
      (c.constraints ? ' · vincoli ' + JSON.stringify(c.constraints) : ''))].join(' — ');
  }
  function compositionsView(mapping,bindings,article) {
    if (!mapping?.compositions?.length) return;
    const definitions = Object.fromEntries((bindings || []).filter(b => b.definitionSha256 && !b.valueMapRef).map(b => [b.semanticId+'@'+b.publicationSetId,b]));
    element('h3','Proprietà composte',article);
    for (const c of mapping.compositions) {
      element('h4',c.targetPropertyIri + ' · ' + accessNames[c.dataAccessLabel],article);
      element('p',expressionText(c,definitions),article);
    }
    for (const [ref,pin] of Object.entries(definitions)) {
      element('h4','Tipo strutturato · ' + pin.label.it,article);
      element('p',definitionText(pin,definitions),article);
      element('p',ref + ' · ' + pin.definitionSha256,article);
    }
  }
  const unverified = 'etichetta non verificata dal registro';
  function termFor(card, iri) {
    return card.verifiedTerms && Object.hasOwn(card.verifiedTerms,iri) ? card.verifiedTerms[iri] : null;
  }
  function termLabel(card, iri) {
    const term=termFor(card,iri);
    return term?.labelIt ? [term.labelIt,termType(term)].filter(Boolean).join(' · ') : unverified;
  }
  // The plan keeps the words of the day it was proposed. A term named since then is shown with its name.
  function leafReason(card, leaf) {
    const label = termFor(card,leaf.target?.propertyIri)?.labelIt;
    return label ? leaf.reason.replace(/^«Etichetta assente · [^»]*»/,() => '«'+label+'»') : leaf.reason;
  }
  function termIdentifier(card, iri, parent) {
    const reference = element('details','',parent);
    reference.open = false;
    element('summary','Identificativo nel registro',reference);
    element('p',iri,reference);
  }
  // Feedback targets are internal names: only a column name means something to the reader.
  function targetName(card, section, target) {
    if (!card.csvPractice || section === 'FIELD') return target;
    if (section === 'SEMANTIC') return 'significato della riga';
    const groups = card.rowModel.plan.groups, index = groups.findIndex(g => g.id === target);
    return groups.length > 1 && index >= 0 ? 'gruppo ' + (index+1) : 'righe del file';
  }
  function scrollTable(title, headings, parent, kind) {
    const region = element('div','',parent);
    region.className = 'field-scroll ' + kind;
    region.tabIndex = 0;
    region.setAttribute('role','region');
    region.setAttribute('aria-label',title);
    const table = element('table','',region);
    element('caption',title,table);
    const header = element('tr','',element('thead','',table));
    for (const heading of headings) element('th',heading,header).scope = 'col';
    return element('tbody','',table);
  }
  function identityText(target, value, label) {
    if (target === 'sourceKey') return 'Chiave della fonte · ' + (value || []).map(field => field === '$managedRowOrdinal' ? 'posizione della riga nel file' : field).join(', ');
    if (target === 'maxCandidates') return 'Numero massimo di candidati da confrontare · ' + (value ?? unavailable);
    if (target === 'allowAutoNew') return 'Creazione automatica di nuovi oggetti · ' + (value == null ? unavailable : value ? 'Sì. In assenza di corrispondenze si può creare un nuovo oggetto.' : 'No. La creazione richiede una decisione ulteriore.');
    if (target.startsWith('sufficientRules:')) return 'Due righe descrivono lo stesso oggetto se coincidono tutti i segnali della regola «' + value.id + '» · ' + value.signalIds.map(label).join(' e ');
    if (target.startsWith('distinctRules:')) return 'Regola di distinzione «' + value.id + '» · ' + value.signalIds.map(label).join(' e ');
    if (target.startsWith('signal:')) return 'Segnale di confronto · ' + label(value.id) + ' · ' + ({TEXT_V1:'confronto testuale',DECIMAL_V1:'confronto numerico',CONCEPT:'confronto del concetto',JSON_V1:'confronto del valore strutturato'}[value.comparator] || value.comparator);
    if (target === 'exactKey') return 'Due righe descrivono lo stesso oggetto se hanno lo stesso valore per ' + label(value) + '.';
    if (target.startsWith('weighted:')) return 'Segnale di confronto · ' + label(value.property) + ' · peso ' + value.weight + ' · criterio ' + value.comparator +
      (value.tolerance == null ? '' : ' · tolleranza ' + value.tolerance);
    const criteria = {highThreshold:'Soglia di corrispondenza alta',reviewThreshold:'Soglia di revisione',minimumMargin:'Margine minimo fra candidati',
      blockingProperties:'Proprietà usate per selezionare i candidati',blockingDistanceMeters:'Distanza massima in metri',allowSpatialIdentity:'Confronto spaziale per l’identità'};
    if (Object.hasOwn(criteria,target)) return criteria[target] + ' · ' + (Array.isArray(value) ? value.map(label).join(', ') : typeof value === 'boolean' ? (value ? 'sì' : 'no') : value ?? unavailable);
    if (target === 'strategy') return 'Strategia di confronto · ' + ({GOVERNED_IDENTITY:'regole di identità governate',EXACT_SOURCE_KEY:'uguaglianza della chiave della fonte'}[value] || value);
    return 'Criteri di confronto · ' + JSON.stringify(value);
  }
  function provenanceDescription(rule) {
    const kind = {SOURCE_URL:'URL della fonte',CONSULTED_ON:'Data di consultazione'}[rule.type] || rule.type;
    const target = rule.target === 'ROW' ? 'riga (ROW)' : rule.target;
    return [kind,'Ambito ' + target,rule.reason].filter(Boolean).join(' · ');
  }
  function fieldDescription(row) {
    return [row.included ? 'inclusa' : 'esclusa', row.provenance && provenanceDescription(row.provenance), row.property, row.transform && readerText(row.transform,row.transformParams,row.valueMap), row.access, row.sourceKey && 'chiave della fonte', row.signal && 'segnale d’identità',row.authorityOrder?.length && 'ordine delle autorità ' + row.authorityOrder.join(', '), row.reconciliation && 'regole ' + JSON.stringify(row.reconciliation)].filter(Boolean).join(' · ');
  }
  function semanticReference(card, iri, parent, warnings) {
    sourceLink(parent,iri,iri);
    const term = termFor(card,iri);
    if (!term) {
      warnings.push(iri + ' · ' + unverified);
      return;
    }
    element('p',[term.labelIt, 'verificato dal registro semantico', term.artifactType === 'CLASS' ? 'Classe' : 'Proprietà',
      term.descriptionIt || 'descrizione italiana assente', 'Editore: ' + (term.publisher || unavailable),
      'Licenza: ' + (term.license || unavailable), 'versione ' + term.semanticVersion, 'revisione ' + term.revisionId,
      'set ' + term.publicationSetId].join(' · '),parent);
    const details = termDetails(term);
    if (details) element('p',details,parent);
    if (!term.license || term.licenseWarning) warnings.push(term.labelIt + ' · ' + (term.licenseWarning || 'licenza non indicata nel registro.'));
    if (!term.descriptionIt) warnings.push(term.labelIt + ' · descrizione italiana assente nel registro.');
  }
  function showLimit(target, basis, item, warnings) {
    const number = value => value.toLocaleString('it-IT');
    const origin = {DERIVED:'calcolato dall’Onboarding',RESTRICTED:'ristretto dall’agente',ABOVE_CEILING:'superiore al tetto attuale'};
    element('span',limitNames[target] + ' · Valore approvato ' + number(basis.effective) + ' (' + origin[basis.origin] + ')',item);
    const measured = basis.observed != null;
    element('p','Valore reale nel file · ' + (measured ? number(basis.observed) : 'non misurato per questo profilo'),item);
    const maximum = number(basis.installationMaximum);
    const calculation = measured
      ? 'valore reale + ' + number(basis.marginPercent) + ' %, arrotondato per eccesso, almeno + ' + number(basis.minHeadroom) + ', con un minimo di 1 ed entro il massimo d’installazione di ' + maximum
      : 'massimo d’installazione di ' + maximum;
    element('p','Tetto ' + number(basis.ceiling) + ' (' + calculation + ').',item);
    if (basis.origin === 'ABOVE_CEILING') warnings.push(limitNames[target] + ' · Il valore approvato di ' + number(basis.effective) + ' supera il tetto attuale di ' + number(basis.ceiling) + '.');
  }
  function showWarnings(warnings, article) {
    if (!warnings.length) return;
    const section = element('section','',article); section.className = 'warnings'; element('h3','Avvisi da esaminare',section);
    const list = element('ul','',section); for (const warning of warnings) element('li',warning,list);
  }
  function pinnedReference(ref) {
    if (!ref) return ref;
    const {kind,semanticId,semanticVersion,revisionId,publicationSetId} = ref;
    return {kind,semanticId,semanticVersion,revisionId,publicationSetId};
  }
  // Debounce local edits. Once sent, follow the original card by GET only.
  let accessTimer, pendingAccess;
  function queueAccess(card,rows) {
    const item=cards.get(card.challenge_id);
    if (!item || item.card!==card || busy) return;
    item.editing=true;
    controls();
    clearTimeout(accessTimer);
    status('Sto preparando la verifica. Nessuna approvazione è stata inviata.');
    accessTimer=setTimeout(()=>sendAccess(item,rows),600);
  }

  const accessSlot=id=>'ouf-csv-access-v1:'+id;
  const actorOf=response=>response.headers?.get('X-OUF-Review-Actor');
  function sendAccess(item,rows) {
    const {card}=item, id=card.challenge_id;
    if (cards.get(id)!==item || busy) return;
    const selected=rows.filter(r=>r.box.checked);
    const command={configurationHash:card.configuration_hash,expectedVersion:card.lockVersion,
      commandKey:crypto.randomUUID(),openOrdinals:selected.map(r=>r.ordinal)};
    const pending={body:JSON.stringify(command),checked:selected.filter(r=>r.verified?.checked).map(r=>r.ordinal),
      actor:item.actor,attempts:0,started:Date.now(),due:0};
    const previous=item.retryAccess;
    delete item.retryAccess;
    if(previous && pending.actor===previous.actor && JSON.stringify(pending.checked)===JSON.stringify(previous.checked) &&
        JSON.stringify({...command,commandKey:previous.command.commandKey})===JSON.stringify(previous.command))
      pending.body=JSON.stringify(previous.command);
    item.article.inert=true;
    busy=true; controls();
    return reconcileAccess(id,pending,item);
  }

  // Only persist intent and retry limits. Authority, CSRF and attestation come from the server.
  async function reconcileAccess(id,pending,item) {
    const view=ThsSession.epoch;
    pendingAccess={id,pending,item};
    const slot=accessSlot(id);
    const save=()=>sessionStorage.setItem(slot,JSON.stringify(pending));
    function suspend(outcome,detail) {
      if (outcome==='refused' && ['CSV_ACCESS_SELECTION_INVALID','CSV_PERSONAL_REVIEW_REQUIRED','CSV_PROPERTY_ACCESS_CONFLICT'].includes(detail)) {
        sessionStorage.removeItem(slot);
        if (item?.article) item.article.inert=false;
        busy=false; controls();
        status(detail==='CSV_PROPERTY_ACCESS_CONFLICT'?'Accesso invariato. Seleziona tutte le colonne con la stessa proprietà oppure lasciale tutte riservate.':
          detail==='CSV_PERSONAL_REVIEW_REQUIRED'?'Verifica prima che la colonna non contenga dati personali.':
          'Selezione non valida. Controlla che tutte le colonne usate nei calcoli siano pubbliche. Correggi la scelta o aggiorna lo stato.',true);
        return;
      }
      pending.alertOpen=pending.attempts>=128 || Date.now()>=(pending.deadline ?? pending.started+86400000);
      if (outcome==='temporary' || outcome==='interrupted') {
        const retry=detail?.headers?.get('Retry-After');
        const minimum=/^\d+$/.test(retry)?Number(retry)*1000:retry ? Date.parse(retry)-Date.now() || 0 : 0;
        const delay=[5,15,60,300,900][Math.min(4,pending.attempts-1)]*1000;
        pending.due=Date.now()+Math.max(minimum,pending.alertOpen?900000:Math.min(900000,Math.ceil(delay*(1+Math.random()*.2))));
      }
      pending.stopped=!['temporary','waiting','interrupted'].includes(outcome);
      try { save(); } catch { status('Impossibile salvare la verifica. Richiedi assistenza.',true); return; }
      if (pending.stopped) {
        ThsSession.turn?.('unknown');
        status('Impossibile verificare la scelta. Torna alla pratica dalla chat e apri la scheda aggiornata.',true);
        return;
      }
      ThsSession.turn?.('checking');
      status('Verifica delle proprietà in attesa. Il controllo riprenderà automaticamente.');
      accessTimer=setTimeout(()=>reconcileAccess(id,pending,item),Math.max(0,pending.due-Date.now()));
    }

    // Both card reads and the command share the same transport and response rules.
    async function request(kind,challenge,signal,headers) {
      const post=kind==='access';
      const path='api/'+encodeURIComponent(challenge)+(post?'/access':'');
      const options=post?{method:'POST',headers,body:pending.body}:{cache:'no-store',headers:{Accept:'application/json'}};
      let response,data;
      try {
        response=await (post ? ThsSession.fetch : ThsSession.read || ThsSession.fetch)(path,{...options,signal,credentials:'same-origin'});
        if (ThsSession.temporary(response.status)) return suspend('temporary',response);
        if (!post && actorOf(response)!==pending.actor) return suspend('refused');
        const stale=kind==='resume' && response.status===412;
        if (!response.ok && !stale) {
          // A definitive HTTP refusal wins even when its optional detail is unreadable.
          const error=post && [400,413,422].includes(response.status)?await ownerError(response):null;
          return suspend('refused',error?.code);
        }
        data=await response.json();
        if (stale && data?.code==='THS_REVIEW_STALE_CARD') return {data,stale};
      } catch (error) {
        if (view!==ThsSession.epoch) return;
        const interrupted=['TypeError','AbortError','TimeoutError','NetworkError'].includes(error?.name);
        return suspend(interrupted || post && response?.ok?'interrupted':'refused');
      }
      if (post && response.ok && (response.status!==200 || data?.state!=='IN_REVIEW' || !uuid.test(data.challengeId)))
        return suspend('temporary',response);
      if (response.status!==200 || !data) return suspend('refused');
      return {data};
    }
    try {
      if (!/^[a-f0-9]{64}$/.test(pending.actor)) throw new Error();
      if (pending.stopped) return suspend('refused');
      if (pending.due>Date.now()) return suspend('waiting');
      pending.attempts++;
      save();
      const command=JSON.parse(pending.body);
      const signal=AbortSignal.timeout(60000);
      if (!item || pending.attempts>1) {
        const original=await request('resume',id,signal);
        if (!original) return;
        const {data,stale}=original;
        if (stale && data.state==='VERIFYING') return suspend('temporary');
        if (stale && uuid.test(data.replacementChallengeId)) pending.replacement=data.replacementChallengeId;
        if (!stale && !pending.receipt) {
          if (data.card?.challenge_id!==id || !data.card.columnAccess || !canApprove(data)) throw new Error();
          sessionStorage.removeItem(slot);
          render(id,data);
          const current=cards.get(id);
          current.actor=pending.actor;
          if(command.configurationHash===data.card.configuration_hash && command.expectedVersion===data.card.lockVersion)
            current.retryAccess={actor:pending.actor,command,checked:pending.checked};
          busy=false;
          controls();
          status('Scheda riletta. Controlla le proprietà indicate e conferma di nuovo le modifiche mancanti.');
          return;
        }
        if (!pending.receipt && !pending.replacement) return suspend('refused');
        item ??= {flags:[]};
      }
      let result=pending.receipt;
      if (!result && pending.replacement) result={state:'IN_REVIEW',challengeId:pending.replacement};
      if (!result) {
        if (!item.csrfHeader || !item.csrfToken) throw new Error();
        const headers={'Content-Type':'application/json',[item.csrfHeader]:item.csrfToken};
        if (pending.checked.length) headers['X-OUF-CSV-Personal-Checked']=pending.checked.join(',');
        status('Verifica delle proprietà in corso. Attendi prima di confermare.');
        const receipt=await request('access',id,signal,headers);
        if (!receipt) return;
        result=receipt.data;
      }
      if (!pending.replacement) pending.receipt={state:result.state,challengeId:result.challengeId,configurationHash:result.configurationHash,version:result.version,revision:result.revision};
      save();
      if (result.state!=='IN_REVIEW' || !uuid.test(result.challengeId)) throw new Error();
      const next=result.challengeId;
      const received=await request('review',next,signal);
      if (!received) return;
      const review=received.data, fresh=review.card;
      if (fresh.challenge_id!==next || !pending.replacement && (fresh.configuration_hash!==result.configurationHash ||
          fresh.lockVersion!==result.version || fresh.rowModel?.revision!==result.revision) || fresh.rowModel?.result?.status!=='PASS' ||
          !fresh.columnAccess || !canApprove({card:fresh})) throw new Error();
      const fields=new Set(fresh.rowModel.plan.leaves.filter(l=>l.dataAccessLabel==='OPEN').map(l=>l.field));
      const header=fresh.rowModel.source.projection.header;
      const matches=fields.size===command.openOrdinals.length && command.openOrdinals.every(i=>fields.has(header[i])) &&
          (!item.card || JSON.stringify(item.card.rowModel.source.projection.header)===JSON.stringify(header));
      if (!matches && !pending.replacement) throw new Error();
      const focus=document.activeElement?.id;
      if (item.article) { cards.delete(id); cards.set(next,item); }
      render(next,review);
      const current=cards.get(next);
      current.actor=pending.actor;
      for (const flag of current.flags) {
        const old=item.flags.find(f=>f.section===flag.section && f.target===flag.target);
        if (old) { flag.box.checked=old.box.checked; flag.comment.value=old.comment.value; flag.comment.hidden=!old.box.checked; }
      }
      const url=new URL(location.href);
      url.searchParams.delete('challenges'); url.searchParams.set('challenge',next);
      history.replaceState(null,'',url);
      ids[0]=next;
      sessionStorage.removeItem(slot);
      busy=false; controls();
      status(matches?'Verifica riuscita. Esamina le differenze e conferma quando sei pronto.':
        'Le scelte sono cambiate. Verifica la nuova scheda e conferma di nuovo.');
      if (focus && focus!=='approve') $(focus)?.focus();
    } catch { if (view===ThsSession.epoch) suspend('refused'); }
    finally {
      if (!busy) { pendingAccess=null; ThsSession.idle?.(); }
    }
  }

  // One journal per challenge. Keep the immutable request separate from later edits.
  const meaningSlot=id=>'ouf-csv-meanings-v1:'+id;
  const meaningTemporary=({status})=>ThsSession.temporary(status);
  const meaningInvalid=({status})=>[400,413,422].includes(status);
  const meaningDenied='Non hai più l’autorizzazione per modificare questa pratica.';
  function meaningClosed(card) {
    const state=card?.onboardingState, states=[card?.status,state];
    if (csvStopped(state)) return 'La pratica è ferma. Leggi il motivo in cima alla scheda.';
    // A refusal and a request for changes also cancel the card: the state of the practice tells them apart.
    if (state==='CHANGES_REQUESTED') return 'La tua decisione è registrata. Torna alla chat per ricevere la nuova proposta.';
    if (state==='REJECTED') return 'La tua decisione è registrata. Da questa pratica non sarà pubblicato nulla.';
    if (states.some(s=>['CANCELLED','CANCELED','REVOKED'].includes(s))) return 'La pratica è stata annullata o revocata.';
    if (states.some(s=>['CONFIRMED','APPROVED','ACTIVE'].includes(s))) return 'La tua decisione è registrata. In cima alla scheda trovi lo stato della pratica.';
  }
  let meaningTimer, restoringMeanings=false;
  function meaningStatus(item,text,error=false) {
    status(text,error);
    if (item?.article.meanings && item.article.meanings.message.textContent!==text) item.article.meanings.message.textContent=text;
  }
  function meaningJob(item) {
    return item.job ??= {id:item.card.challenge_id,actor:item.actor,attempts:0,due:0,edits:{}};
  }
  function forgetMeaning(id) {
    try { sessionStorage.removeItem(meaningSlot(id)); } catch { /* Storage is optional. */ }
  }
  function persistMeaning(job) {
    try { sessionStorage.setItem(meaningSlot(job.id),JSON.stringify(job)); }
    catch { forgetMeaning(job.id); }
  }
  const alreadyCurrent='L’elenco è già aggiornato.';
  function stopMeaning(item,job,reason=meaningDenied) {
    clearTimeout(meaningTimer);
    forgetMeaning(job.id);
    restoringMeanings=false;
    if (item) item.stale=true;
    if (reason===alreadyCurrent) readFailure='done';
    controls();
    meaningStatus(item,reason,reason!==alreadyCurrent);
  }
  function scheduleMeaning(item,job,due) {
    clearTimeout(meaningTimer);
    job.due=due;
    job.started ??= Date.now();
    if (item) item.editing=true;
    controls();
    persistMeaning(job);
    meaningTimer=setTimeout(()=>runMeaning(item,job),Math.min(2147483647,Math.max(0,due-Date.now())));
  }
  function waitMeaning(item,job,response,stopped,checking=false) {
    const after=response?.headers?.get('Retry-After');
    const retry=/^\d+$/.test(after) ? Number(after)*1000 : (Date.parse(after)-Date.now() || 0);
    if (stopped) delete job.polls;
    let delay;
    if (checking) {
      job.polls=(job.polls || 0)+1;
      job.failures=0;
      delay=Math.min(15,3*job.polls);
    } else {
      job.failures=(job.failures || 0)+1;
      delay=[5,15,60,300,900][Math.min(4,job.failures-1)];
    }
    meaningStatus(item,stopped || (checking?'Sto controllando le tue scelte':'Controllo in attesa. Riprenderò automaticamente.'));
    job.alertOpen=job.attempts>=128 || Date.now()>=job.started+86400000;
    const pause=job.alertOpen?900000:Math.min(checking?15000:900000,Math.ceil(delay*1000*(1+Math.random()*.2)));
    job.notBefore=Date.now()+Math.max(0,retry);
    scheduleMeaning(item,job,Date.now()+Math.max(retry,pause));
  }
  const stoppedMeaning = data => data?.state==='STALE' && typeof data.message==='string' ? data.message : null;
  // A missing or unreadable reply cannot establish the outcome of a command.
  async function meaningRequest(item,job,path,options) {
    const request=options.method ? ThsSession.fetch : ThsSession.read || ThsSession.fetch;
    const response=await request(path,{...options,credentials:'same-origin'});
    if (response.status===403) return stopMeaning(item,job);
    if (meaningTemporary(response)) return waitMeaning(item,job,response);
    let data;
    try { data=await response.json(); } catch { /* The HTTP status can still identify a content error. */ }
    if (response.status===401 && data?.code==='THS_SESSION_EXPIRED') {
      meaningStatus(item,'Accedi di nuovo per riprendere il controllo.');
      return;
    }
    if (options.method && meaningInvalid(response)) return {response,data:data || {}};
    if (!data || typeof data!=='object') return waitMeaning(item,job,response);
    const actor=actorOf(response), known=/^[a-f0-9]{64}$/.test(actor);
    if (known && actor!==job.actor) return stopMeaning(item,job);
    const closed=meaningClosed(data.card || data);
    if (closed) return response.ok && data.card ? settleMeaning(item,job,data,closed) : stopMeaning(item,job,closed);
    if (!known && !options.method && response.ok) return waitMeaning(item,job,response);
    return {response,data};
  }
  function rememberMeaning(job,row) {
    const {column,choice,base}=row;
    job.edits[column.ordinal]=row.pending || {base,choice,key:column.use==='KEY'?column.options[0]?.optionId:undefined};
  }
  function queueMeanings(item,row) {
    const job=meaningJob(item);
    if (row) {
      delete job.rejected;
      rememberMeaning(job,row);
    }
    /* discovery */ if (item.article.meanings.discovery?.defer()) { persistMeaning(job); controls(); return; }
    if (job.body || job.read) {
      controls();
      persistMeaning(job);
      return;
    }
    delete job.recheck;
    meaningStatus(item,'Sto salvando le tue scelte.');
    scheduleMeaning(item,job,Date.now()+600);
  }
  function meaningBody(item) {
    const {card,article}=item;
    const columns=article.meanings.rows.filter(r=>decided(r.choice)).map(r=>({ordinal:r.column.ordinal,...r.choice}));
    if (!columns.length) return null;
    const complete=article.meanings.ready() && !pendingRows(rowBook(card)) &&
      (!article.meanings.confirmChoices || item.job.confirmed);
    const body={contract:'ouf.csv-meaning-selection.v1',configurationHash:card.configuration_hash,
      expectedVersion:card.lockVersion,commandKey:crypto.randomUUID(),complete:!!complete,columns};
    const prior=item.job.retryBody;
    delete item.job.retryBody;
    if (prior) {
      const previous=JSON.parse(prior);
      if (JSON.stringify({...body,commandKey:previous.commandKey})===prior) return prior;
    }
    return JSON.stringify(body);
  }
  function finishMeaning(item,job,text) {
    restoringMeanings=false;
    item.editing=false;
    item.closing=false;
    item.job=null;
    const view=item.article.meanings;
    for (const row of view.rows) {
      if (row.pending || !sameChoice(row.choice,row.base)) rememberMeaning(meaningJob(item),row);
    }
    if (item.job) {
      if (job.rejected) Object.assign(item.job,{rejected:job.rejected,reasons:job.reasons});
      persistMeaning(item.job);
    }
    if (!item.job || item.job.id!==job.id) forgetMeaning(job.id);
    meaningStatus(item,text);
    controls();
  }
  function readMeaning(item,id=item.card.challenge_id) {
    const job=meaningJob(item);
    job.read=id;
    item.editing=true;
    controls();
    return runMeaning(item,job);
  }
  // Final decisions have no command key. Reconcile by reading only.
  function reconcileMeaningDecision(item,response,id) {
    const job=meaningJob(item);
    job.read=uuid.test(id)?id:job.id;
    job.attempts=1;
    waitMeaning(item,job,response);
  }
  function swapMeaning(item,job,data) {
    const id=data.card.challenge_id;
    if (item && id!==job.id) cards.set(id,item);
    try { render(id,data); }
    catch (error) {
      if (id!==job.id) cards.delete(id);
      throw error;
    }
    if (id!==job.id) {
      cards.delete(job.id);
      const url=new URL(location.href);
      url.searchParams.delete('challenges'); url.searchParams.set('challenge',id);
      history.replaceState(null,'',url);
      ids[0]=id;
    }
    const current=cards.get(id);
    current.actor=job.actor;
    return current;
  }
  // A decided or stopped practice is only read. Draw the card again: the previous one still shows the choices as open.
  function settleMeaning(item,job,data,reason) {
    clearTimeout(meaningTimer);
    let current;
    try {
      if (data.card.challenge_id!==(job.read || job.id)) throw new Error();
      current=swapMeaning(item,job,data);
    } catch { return stopMeaning(item,job,reason); }
    forgetMeaning(job.id);
    restoringMeanings=false;
    controls();
    meaningStatus(current,reason);
  }
  function replaceMeaning(item,job,data) {
    const {card}=data;
    const focus=document.activeElement, offset=focus?.getBoundingClientRect?.().top;
    const focusedRow=item?.article.meanings.rows.findIndex(r=>r.box.contains(focus));
    const position=window.scrollY;
    const current=swapMeaning(item,job,data);
    const view=current.article.meanings;
    const previous=new Map(item?.flags.map(f=>[f.section+'\n'+f.target,f]) || []);
    for (const flag of current.flags) {
      const old=previous.get(flag.section+'\n'+flag.target);
      if (old) {
        flag.box.checked=old.box.checked;
        flag.comment.value=old.comment.value;
        flag.comment.hidden=!old.box.checked;
        /* discovery */ if (flag.share && old.share) flag.share.checked=old.share.checked;
      }
    }
    if (item?.consent && current.consent) current.consent.value=item.consent.value;
    let changed=false, conflict=false;
    // What this page has sent is its own starting point, even when the person went on editing during the check.
    const sent=new Map(job.sent);
    for (const row of view.rows) {
      const edit=job.edits[row.column.ordinal];
      /* discovery */ if (job.discovery && item) CsvDiscovery.compare(item,row,edit,choiceTitle);
      if (!edit || sameChoice(row.base,edit.choice)) continue;
      // The verification has already refused this attempt. Only the person can make it again.
      if (row.column.refused && sameChoice(row.column.refused.choice,edit.choice)) continue;
      const choice=meaningChoice(row.column,edit.choice,row.warning);
      const lost=!choice || edit.key && edit.key!==row.column.options[0]?.optionId;
      if (lost || row.base && !sameChoice(row.base,edit.base) && !sameChoice(row.base,sent.get(row.column.ordinal))) {
        row.notice=lost?'La proposta è cambiata. Scegli di nuovo.':'Questa colonna è cambiata in un’altra finestra. Controlla la scelta mostrata.';
        /* discovery */ if (job.discovery && lost) row.notice=CsvDiscovery.lost(item,row,edit,choiceTitle);
        if (!lost) row.pending=edit;
        conflict=true;
      } else if (!decided(edit.choice)) {
        row.choice={...choice,open:undefined};
        row.review='Scegli di nuovo chi potrà leggerla.';
      } else {
        row.review='';
        row.choice=choice;
        changed=true;
      }
      row.sync?.();
    }
    // Keep unsent checks in the live view only, after reconciling saved choices.
    if (item && item.card.challenge_id===card.challenge_id &&
        item.card.onboarding_version_id===card.onboarding_version_id &&
        item.card.configuration_hash===card.configuration_hash && item.card.rowModel.revision===card.rowModel.revision) {
      for (const row of view.rows) {
        const old=item.article.meanings.rows[row.column.ordinal];
        if (old?.pendingCheck && old.field===row.field && old.warning===row.warning &&
            !row.notice && !row.column.refused && sameChoice(old.choice,row.choice) &&
            (row.column.use!=='KEY' || old.column.options[0]?.optionId===row.column.options[0]?.optionId)) {
          row.pendingCheck=true;
          row.sync?.();
        }
      }
    }
    if (job.rejected) view.showConflicts(job.rejected,job.reasons);
    else view.update();
    if (focus?.id && focus.id!=='approve') {
      if (focusedRow>=0 && view.rows[focusedRow]) view.build(view.rows[focusedRow]);
      const target=$(focus.id) || $(focus.id.startsWith('row-')?'rows-title':'column-'+focusedRow);
      target?.focus({preventScroll:true});
      if (target && offset!=null) window.scrollBy(0,target.getBoundingClientRect().top-offset);
      else window.scrollTo(0,position);
    } else window.scrollTo(0,position);
    finishMeaning(current,job,!canApprove(current)?'Scheda aggiornata. Controlla lo stato della pratica.':
      view.recordProblem?'Controlla l’avviso accanto ad «Approva e pubblica».':
      job.rejected?'Controlla le colonne indicate e correggi la scelta.':
      job.rowsRefused?job.rowsRefused:
      job.rows && !job.receipt?'Scheda aggiornata. Controlla quali righe entrano prima di approvare.':
      job.linksChanged?linksChanged:
      job.tooLarge?tooLarge:
      conflict?'Alcune colonne sono cambiate. Controlla le scelte indicate.':
      view.rows.some(r=>r.column.refused && !decided(r.choice))?'Almeno una scelta non è riuscita. Scegli di nuovo nelle colonne indicate.':
      current.article.matchesAccess() && !approvalBlocked(card)?'Scelte verificate. Controllale prima di approvare.':'Scheda aggiornata. Controlla le scelte.');
    if (job.recheck) {
      if (!conflict && view.rows.some(r=>r.column.refused && !decided(r.choice))) return;
      if (!changed && !conflict && !card.meaningReview.settled && !view.ready() && sent.size &&
          [...sent].every(([ordinal,choice])=>sameChoice(view.rows[ordinal]?.base,choice)))
        return meaningStatus(current,'Le tue scelte sono salvate. Puoi completare le altre colonne.');
      if (changed || job.rows || !card.meaningReview.settled && view.ready()) {
        const retry=meaningJob(current);
        retry.recheck=true;
        if (job.id===card.challenge_id && !job.rows && canApprove(current)) retry.retryBody=job.body || job.retryBody;
        persistMeaning(retry);
        meaningStatus(current,'Scheda riletta. Controlla le scelte ancora da registrare e conferma di nuovo.');
        if (!job.rows && !view.confirmChoices && canApprove(current)) {
          const confirm=element('button','Conferma di nuovo le scelte',view.message.parentNode || current.article);
          confirm.type='button';
          confirm.onclick=()=>{
            if (cards.get(card.challenge_id)!==current || current.editing || busy || !canApprove(current)) return;
            confirm.disabled=true;
            queueMeanings(current);
          };
        }
      }
      return;
    }
    if (!job.rejected && canApprove(current) && (changed || !card.meaningReview.sameFile && view.ready() && !card.meaningReview.settled)) {
      if (job.stale || job.receipt) {
        const retry=meaningJob(current);
        retry.started=job.started;
        retry.attempts=job.attempts;
        retry.failures=job.failures;
        if (job.stale===card.lockVersion || job.receipt && !changed) return waitMeaning(current,retry);
      }
      queueMeanings(current);
    }
  }
  async function runMeaning(item,job) {
    if (item && (cards.get(job.id)!==item || item.job!==job)) return;
    const view=ThsSession.epoch;
    job.started ??= Date.now();
    if (job.due>Date.now()) return scheduleMeaning(item,job,job.due);
    let lastResponse;
    try {
      if (!uuid.test(job.id) || !/^[a-f0-9]{64}$/.test(job.actor)) throw new Error();
      if (!item && !job.body) job.read ??= job.id;
      if (!job.body && !job.read) {
        if (!canApprove({card:item.card})) job.read=job.id;
        else {
          job.body=meaningBody(item);
          job.sent=JSON.parse(job.body || '{}').columns?.map(({ordinal,...choice})=>[ordinal,choice]);
          if (!job.body) return finishMeaning(item,job,'Scegli un significato per la colonna.');
        }
      }
      job.attempts++;
      persistMeaning(job);
      const command=job.body && JSON.parse(job.body);
      // The choices on the rows are always the complete ones, and always verified.
      const whole=job.rows || command?.complete;
      if (item && whole && (item.card.meaningReview.sameFile || item.card.listVersion?.mode==='REPLACE')) {
        item.closing=true;
        controls();
      }
      const signal=AbortSignal.timeout(60000);
      let auth=item;
      if (!item || job.read || job.attempts>1) {
        const id=job.read || job.id;
        if (!uuid.test(id)) throw new Error();
        const read=await meaningRequest(item,job,'api/'+id,{signal,cache:'no-store',headers:{Accept:'application/json'}});
        if (!read) return;
        const {response,data}=read, fresh=data.card;
        lastResponse=response;
        if (job.body) job.recheck=true;
        if ([409,412].includes(response.status)) {
          if (data.closed) return stopMeaning(item,job,closedReview(data));
          if (uuid.test(data.replacementChallengeId)) {
            job.read=data.replacementChallengeId;
            job.body=null;
            delete job.receipt;
            if (job.read!==id && !job.redirected && !response.headers?.get('Retry-After')) {
              job.redirected=true;
              return runMeaning(item,job);
            }
          }
          // A replacement may take another read even after VERIFYING disappears.
          const checking=response.status===412 && (data.code || data.detail)==='THS_REVIEW_STALE_CARD' &&
            (data.state==='VERIFYING' || !data.state && !!job.polls);
          return waitMeaning(item,job,response,stoppedMeaning(data),checking);
        } else {
          if (response.status!==200 || fresh.challenge_id!==id) throw new Error();
          if (!canApprove({card:fresh}) || termVerificationWaiting(fresh)) {
            if (uuid.test(data.replacementChallengeId)) {
              job.read=data.replacementChallengeId;
              job.body=null;
            }
            // The check is over: what is missing now is a fault, with its longer waits.
            return waitMeaning(item,job,response);
          }
          if (!fresh.meaningReview) throw new Error();
          if (job.read) {
            const receipt=job.receipt;
            if (receipt && (fresh.configuration_hash!==receipt.configurationHash || fresh.lockVersion!==receipt.version ||
                fresh.rowModel.revision!==receipt.revision || fresh.rowModel.result.status!=='PASS')) throw new Error();
            if (item && JSON.stringify(item.card.rowModel.source.projection.header)!==JSON.stringify(fresh.rowModel.source.projection.header)) throw new Error();
            return replaceMeaning(item,job,data);
          }
          // A successful owner read decides what remains to be confirmed. A timer
          // cannot submit the frozen body, even if its version still matches.
          if (job.body) return replaceMeaning(item,job,data);
        }
        auth=data;
      }
      if (!auth.csrfHeader || !auth.csrfToken) throw new Error();
      meaningStatus(item,job.rows?'Sto ricontando le righe.':whole?'Sto controllando le tue scelte':'Sto salvando le tue scelte.');
      const reply=await meaningRequest(item,job,'api/'+job.id+(job.rows?'/rows':'/meanings'),{method:'POST',signal,
        headers:{'Content-Type':'application/json',[auth.csrfHeader]:auth.csrfToken},body:job.body});
      if (!reply) return;
      const {response,data:result}=reply;
      lastResponse=response;
      if (job.rows && response.status===200 && result.state==='REFUSED' && uuid.test(auth.card.onboarding_version_id)) {
        forgetMeaning(job.id);
        const url=new URL(location.href);
        url.search='';
        url.searchParams.set('practice',auth.card.onboarding_version_id);
        location.replace(url);
        return;
      }
      if (response.status===202 && result.state==='VERIFYING' && whole) return waitMeaning(item,job,response,null,true);
      const code=result.code || result.detail;
      if ([409,412].includes(response.status) && (staleError({code}) || ['CSV_REVIEW_STALE','CSV_STALE_VERSION'].includes(code))) {
        job.recheck=true;
        job.stale=command.expectedVersion;
        job.body=null;
        job.read=uuid.test(result.replacementChallengeId)?result.replacementChallengeId:job.id;
        meaningStatus(item,'La scheda è cambiata. Sto ricontrollando le tue scelte.');
        return waitMeaning(item,job,response,null,response.status===412 && result.state==='VERIFYING');
      }
      if (job.rows && meaningInvalid(response)) {
        job.rowsRefused=rowRefusals[code] || 'Le scelte sulle righe non sono state accettate. Controllale e riprova.';
        if (item) return finishMeaning(item,job,job.rowsRefused);
        if (!auth.card) throw new Error();
        return replaceMeaning(null,job,auth);
      }
      if (meaningInvalid(response)) {
        const groups=Array.isArray(result.conflicts)?[...result.conflicts]:[result.ordinals || result.positions || []];
        if (Array.isArray(result.missing)) for (const ordinal of result.missing) groups.push([ordinal]);
        job.rejected=groups;
        job.reasons=Array.isArray(result.conflictReasons)?result.conflictReasons:[];
        if (!item) {
          if (!auth.card) throw new Error();
          return replaceMeaning(null,job,auth);
        }
        const view=item.article.meanings;
        const sent=new Map(command.columns.map(({ordinal,...choice})=>[ordinal,choice]));
        const newer=view.rows.some(r=>decided(r.choice) && !sameChoice(r.choice,sent.get(r.column.ordinal)));
        view.showConflicts(groups,job.reasons);
        if (newer) view.recordProblem='';
        finishMeaning(item,job,view.recordProblem?'Controlla l’avviso accanto ad «Approva e pubblica».':
          groups.flat().length?'Controlla le colonne indicate e correggi la scelta.':
          'Il salvataggio non è riuscito. Controlla e correggi le scelte.');
        if (expired(item.card)) return readMeaning(item);
        if (newer) {
          delete meaningJob(item).rejected;
          queueMeanings(item);
        }
        return;
      }
      if (response.status!==200 || !Number.isInteger(result.version) || result.version<command.expectedVersion) throw new Error();
      if (whole && result.state==='CURRENT') return stopMeaning(item,job,alreadyCurrent);
      const sent=new Map((command.columns || []).map(({ordinal,...choice})=>[ordinal,choice]));
      const verified=result.state==='IN_REVIEW' && whole && uuid.test(result.challengeId) &&
        Number.isInteger(result.revision) && typeof result.configurationHash==='string';
      const saved=result.state==='SAVED' && !whole && result.confirmed===sent.size &&
        Array.isArray(result.conflicts) && result.total===auth.card.meaningReview.total;
      if (!verified && !saved) throw new Error();
      if (job.rows) settledRows(auth.card,command);
      else for (const [ordinal,edit] of Object.entries(job.edits)) {
        const base=sent.get(Number(ordinal)) || null;
        if (sameChoice(edit.choice,base)) delete job.edits[ordinal];
        else edit.base=base;
      }
      if (verified) {
        job.polls ||= 1;
        job.receipt={version:result.version,configurationHash:result.configurationHash,revision:result.revision};
        job.read=result.challengeId;
      } else {
        if (!item) job.read=job.id;
        else {
          const {card,article}=item;
          card.lockVersion=result.version;
          card.meaningReview.settled=false;
          const view=article.meanings;
          for (const row of view.rows) row.base=sent.get(row.column.ordinal) || null;
          /* discovery */ view.discovery?.reset();
          view.showConflicts(result.conflicts,result.conflictReasons);
          finishMeaning(item,job,result.conflicts.length?'Le tue scelte sono salvate. Controlla le colonne indicate.':'Le tue scelte sono salvate.');
          if (expired(card)) return readMeaning(item);
          if (!view.confirmChoices && view.ready() && !pendingRows(rowBook(card)) || Object.values(job.edits).some(edit=>decided(edit.choice))) queueMeanings(item);
          return;
        }
      }
      job.body=null;
      return runMeaning(item,job);
    } catch { if (view===ThsSession.epoch) return waitMeaning(item,job,lastResponse); }
  }

  const meaningReasons = {
    PROPERTY_LABEL:'Il titolo richiama il nome di questa informazione.',
    LINK_LABEL:'Il titolo richiama il collegamento con la riga.',
    CLASS_LABEL:'Il titolo indica il tipo di elemento descritto.',
    IDENTIFYING_SUBPROPERTY:'Questa informazione aiuta a distinguere gli elementi.',
    SOLE_PROPERTY:'È l’unica informazione prevista per questo elemento.',
    CLASS_NAMED_PROPERTY:'Il nome riprende il tipo di elemento.',
    GENERIC_NAME:'Può indicare il nome dell’elemento.',
    GENERIC_IDENTIFIER:'Può indicare il codice dell’elemento.',
    TYPE_COMPATIBLE:'Il formato dei dati è adatto.',
    CODE_SHAPE:'I dati hanno la forma di un codice.',
    TEXT_SHAPE:'I dati hanno la forma di un testo.',
    ABBREVIATION:'Il titolo sembra abbreviato.'
  };
  function meaningText(value) {
    return typeof value==='string' && !/(?:\b[A-Za-z][\w+.-]*:\S|[A-Z]{2,}_[A-Z_0-9]+|\b[a-f0-9]{32,}\b)/u.test(value) ? value : '';
  }
  // A proposal can name a vocabulary before the owner has compared the column.
  function comparisonLines({counts,vocabulary,reader}) {
    if (counts===undefined && !vocabulary && (reader?.id || reader)!=='VALUE_MAP_V2') return [];
    const measured=part=>Number.isSafeInteger(part?.total) && Number.isSafeInteger(part.positive ?? part.matched);
    if (!measured(counts?.rows) || !measured(counts.distinct))
      return ['Se scegli questa proposta, ouf confronta i valori della colonna con l’elenco prima di proseguire.'];
    const {rows,distinct}=counts, classes=Object.hasOwn(rows,'positive');
    const known=c=>classes?c.positive:c.matched;
    const doubt=classes?rows.doubt:0, other=classes?rows.negative:rows.unmatched, different=known(distinct);
    const lines=[[(rows.total===1?'Riga riconosciuta: ':'Righe riconosciute: ')+known(rows)+' su '+rows.total+'.',
      doubt && 'Da verificare: '+doubt+'.',
      other && (classes?'Non presenti nell’elenco: ':'Non riconosciute: ')+other+'.',
      rows.missing && 'Vuote: '+rows.missing+'.'].filter(Boolean).join(' ')];
    const later=[doubt && 'Le righe da verificare non fermano il caricamento: il valore resta in attesa di una decisione.',
      other && 'Se un valore non è '+(classes?'nell’elenco':'riconosciuto')+
        ', il testo originale resta riservato e le altre informazioni della riga vengono caricate.'].filter(Boolean);
    if (later.length) lines.push(later.join(' '));
    // Semantic judges the support on the codes, which stay there. A handful of recognized values is what the counts can tell.
    if (different<5) lines.push((different===1?'È stato riconosciuto un solo valore, che potrebbe':
      'Sono stati riconosciuti solo '+different+' valori diversi, che potrebbero')+
      ' comparire anche in altri elenchi. Verifica che l’elenco sia quello giusto.');
    return lines;
  }
  function optionView(option,key,technical) {
    const label=meaningText(option?.label).trim();
    const role='Serve a distinguere le righe';
    if (technical) return {title:role,lines:['Nessun altro significato. Il valore non sarà pubblicato.']};
    const lines=[];
    if (key && label) lines.push('Serve anche a distinguere le righe.');
    const path=(option?.path || []).map(meaningText).filter(Boolean);
    if (path.length) lines.push(path.join(' → '));
    const definition=meaningText(option?.definition);
    if (definition) lines.push(definition);
    return {title:label || (key?role:''),lines};
  }
  function explainOption(option,parent,titles,proof) {
    const reasons=(option.reasons || []).map(code=>Object.hasOwn(meaningReasons,code) ? meaningReasons[code] : '').filter(Boolean);
    if (reasons.length) element('span',reasons.join(' '),parent);
    const reader=option.reader?.id || option.reader;
    const list=titles && Object.hasOwn(titles,option.vocabulary) ? meaningText(titles[option.vocabulary]) : '';
    const how=list ? 'Confronto con l’elenco ufficiale «'+list+'».' :
      option.vocabulary || reader==='VALUE_MAP_V2' ? 'Confronto con un elenco ufficiale.' :
      reader==='INTEGER_V1' ? 'Lettura come numero intero.' :
      reader==='DATE_ISO_V1' ? 'Lettura come data di calendario.' :
      Object.hasOwn(dateForms,reader) ? 'Lettura come data scritta '+dateForms[reader]+'.' : 'Lettura come testo.';
    element('span',how+unreadableCells(proof,reader),parent).className='state';
    if (doubtfulDates(proof,reader)) element('span',dateQuestion,parent).className='warnings';
    for (const line of comparisonLines(option)) element('span',line,parent);
  }

  function meaningProblem(positions,reason) {
    const names='Le colonne '+positions.slice(0,4).map(n=>n+1).join(', ')+(positions.length>4?'…':'');
    if (reason==='CONDITION') return 'Questa colonna serve a distinguere i gruppi di righe. Scegli un significato invece di escluderla.';
    if (positions.length<2) return 'Controlla il significato e chi può leggere questa colonna.';
    if (!reason || reason==='SAME_MEANING') return names+' usano lo stesso significato. Cambia una scelta o escludi una delle colonne.';
    if (reason==='DEPENDENCY') return names+' vanno usate insieme: una serve a leggere l’altra. Includile tutte oppure escludile tutte.';
    if (reason==='ACCESS_TOGETHER') return names+' vanno lette insieme. Rendile tutte pubbliche oppure mantienile tutte riservate.';
    if (reason==='ACCESS') return names+' usano la stessa definizione per elementi diversi, e chi può leggerla si decide una volta sola. Rendile tutte pubbliche oppure tutte riservate, o scegli un altro significato per una di loro.';
    if (reason==='RULE') return names+' usano la stessa definizione con letture diverse. Scegli per tutte la stessa lettura, un altro significato per una di loro, oppure escludine una.';
    return names+' hanno scelte che non possono stare insieme. Cambiane almeno una.';
  }
  function choiceTitle(choice,options,keyView) {
    if (choice.action==='EXCLUDE') return 'Escludi questa colonna';
    if (choice.action==='KEEP') return keyView?.title;
    return meaningText(options.find(o=>o.optionId===choice.optionId)?.label);
  }
  function refusedChoice({refused,options},keyView) {
    const {reason,choice}=refused;
    const title=choiceTitle(choice,options,keyView);
    return (title?'La scelta «'+title+'»'+(choice.open?' con lettura pubblica':''):'La tua scelta')+' non è riuscita. '+
      (keyView?keyView.lines.join(' · ')+' ':'')+
      (reason==='ABSTAINED'?'La verifica non ha trovato corrispondenze abbastanza sicure fra i dati e l’elenco ufficiale. ':
        reason==='REFUSED'?'Il servizio di verifica non ha accettato la proposta. ':
        reason==='BLOCKED'?'La verifica ha trovato un problema nei dati o nel significato. ':'')+
      'Scegli un’altra possibilità. Le altre colonne sono conservate.';
  }

  // A partial choice stays local until the person has also decided who may read it.
  function meaningChoice(column,choice,warning) {
    if (!choice) return null;
    const {action,optionId}=choice;
    if (column.use==='VALUE' && action==='EXCLUDE') return {action,open:false,checked:false};
    const key=column.use==='KEY';
    const option=key ? column.options[0] : column.options.find(o=>o.optionId===optionId);
    if (!option || action!==(key?'KEEP':'SELECT')) return null;
    if (choice.open && !option.openable) return null;
    if (choice.open && warning && choice.checked!==true) return null;
    const open=choice.open===true;
    return {action,...(key?{}:{optionId}),open,checked:!!(warning && choice.checked && open)};
  }
  const decided=choice=>typeof choice?.open==='boolean';
  const sameChoice=(a,b)=>a?.action===b?.action && a?.optionId===b?.optionId && a?.open===b?.open && a?.checked===b?.checked;

  function termType(term) {
    if (!term) return '';
    if (term.vocabularyRef) return 'Elenco ufficiale';
    const type=({integer:'Numero intero',int:'Numero intero',long:'Numero intero',decimal:'Numero decimale',
      double:'Numero decimale',float:'Numero decimale',string:'Testo',date:'Data',dateTime:'Data e ora',
      boolean:'Sì o no'})[term.datatype?.split('#').pop()] || '';
    return [type,term.unit?.label && 'Unità '+term.unit.label].filter(Boolean).join(' · ');
  }
  const csvWait='Sto ricontrollando le colonne. Le scelte si riapriranno qui. Tieni aperta la chat. Se l’hai chiusa, riaprila e chiedi di riprendere questa pratica.';
  const listWarning='I nomi che confermi diventeranno parte del catalogo comune. Controlla che non contengano nomi di persone o altre informazioni riservate.';
  const incompleteList='Servono da 1 a 50 voci complete, senza abbreviazioni. Cerca un elenco esistente oppure scegli «Non usare questa colonna».';
  const termProblem=reason=>({
    CSV_TERM_VALUES_INCOMPLETE:incompleteList,
    CSV_TERM_DUPLICATE:'Ci sono nomi o codici uguali. Correggili oppure cerca un significato esistente.',
    CSV_TERM_DECISION_CONFLICT:'La scheda ha già una decisione diversa. Controlla i significati disponibili nella pratica.',
    CONFIRM_RETRY:'Il catalogo non ha registrato la richiesta. Ricontrolla il gruppo e conferma di nuovo.',
    TERM_REJECTED:'Puoi correggere le definizioni e preparare un nuovo gruppo.',
    CSV_TERM_INTEGRITY:'Il catalogo ha restituito dati incoerenti. Ho sospeso la proposta per una verifica.',
    SEMANTIC_ID_CONFLICT:'Un significato simile è già in preparazione o disponibile. Interrompi la proposta e cerca nel catalogo prima di continuare.',
    CSV_TERM_PLAN_CHANGED:'La proposta è cambiata in un’altra finestra. Rileggo le scelte salvate.',
    CSV_TERM_CONTEXT_CHANGED:'La pratica è cambiata. Riapri la scheda aggiornata e ricontrolla le colonne.',
    CSV_TERM_GROUP_LIMIT:'La proposta non entra in una sola scheda. Riduci il gruppo prima di riprovare.',
    CSV_TERM_INCOMPATIBLE:'Controlla i nomi, il tipo e l’unità. Usa solo numeri interi o un elenco completo.',
    SEM_REVIEW_BATCH_STALE_CARD:'La scheda è scaduta o cambiata. Serve una nuova scheda e una nuova conferma.',
    LOGIN_REQUIRED:'Accedi di nuovo per riprendere la proposta.',
    REVIEW_REQUIRED:'La proposta è inviata. Ora tocca a una persona autorizzata a controllarla.',
    REVOKED:'Non hai più il permesso di continuare. Le operazioni sono sospese.'
  })[reason] || 'Non posso verificare tutti i significati. Ho fermato la proposta per evitare di pubblicare dati sbagliati.';

  // Keep the search in memory only. Reattach after a fresh card AND plan for the same person.
  let pendingSearch;
  function termActions(card,summary) {
    const id=card.challenge_id, url='api/'+id+'/term-plan';
    const root=element('section','',summary);
    root.className='term-plan';
    root.setAttribute('aria-label','Significati delle colonne');
    const help=element('p','Controllo quali significati puoi proporre.',root);
    help.setAttribute('role','status');
    const notice=element('p','',root);
    notice.setAttribute('role','alert');
    const group=element('div','',root);
    const tools=[];
    let plan, sending=false, timer, failures=0;
    /* discovery */ let reloadPlan=false;
    const view=ThsSession.epoch;
    const here=()=>view===ThsSession.epoch && cards.get(id)?.card===card;
    const focus=e=>{ e.tabIndex=-1; e.focus(); };
    function button(parent,title,action) {
      const b=element('button',title,parent);
      b.type='button';
      b.onclick=()=>{ if (!sending && here()) action(); };
      return b;
    }
    function field(parent,title,value,limit) {
      const label=element('label',title,parent);
      const input=element('input','',label);
      input.type='text'; input.autocomplete='off'; input.value=value || ''; input.maxLength=limit;
      return input;
    }
    function later(ms,action) {
      if (ThsSession.resumption) {
        timer?.cancel();
        timer=ThsSession.resumption(()=>{ if (here()) return action(); },{busy:()=>sending});
        timer.schedule(Date.now()+ms);
      } else {
        clearTimeout(timer);
        timer=setTimeout(()=>{ if (here()) action(); },ms);
      }
    }
    async function request(path='',payload,results) {
      if (!here() || sending) return;
      const item=cards.get(id);
      sending=true;
      notice.textContent='';
      root.setAttribute('aria-busy','true');
      const options={cache:'no-store',credentials:'same-origin',redirect:'error',headers:{Accept:'application/json'}};
      if (payload) {
        options.method='POST';
        options.headers['Content-Type']='application/json';
        options.headers[item.csrfHeader]=item.csrfToken;
        options.body=JSON.stringify({contract:'ouf.csv.term-plan.v1',requestId:results ? pendingSearch.requestId : crypto.randomUUID(),expectedVersion:plan.version,...payload});
      }
      let response,data;
      try {
        const init={...options,owner:'terms:'+id,observation:!!results};
        response=results && ThsSession.observation
          ? await ThsSession.observation(url+path,'search', {...init,current:here,onPause(){
              help.textContent='Il catalogo non risponde. Riprovo automaticamente la ricerca.';
            }})
          : await (payload ? ThsSession.fetch : ThsSession.read || ThsSession.fetch)(url+path,init);
        data=await response.json();
      } catch { /* Reconcile with the server, including a lost decision response. */ }
      finally { sending=false; root.removeAttribute('aria-busy'); timer?.drain?.(); }
      if (!here()) return;
      /* discovery */ if (reloadPlan) { reloadPlan=false; return request(); }
      if (!response || ThsSession.temporary(response.status) || response.ok && !data) {
        const delay=[5,15,60,300,900][Math.min(4,failures++)];
        help.textContent='Il servizio non risponde. Ricontrollo la proposta salvata appena possibile.';
        return later(1000*Math.max(Number(response?.headers?.get('Retry-After'))||0,Math.min(900,delay*(1+Math.random()*.2))),()=>results?request(path,payload,results):request());
      }
      if (results) pendingSearch=null;
      if (!response.ok || data?.contract!=='ouf.csv.term-plan.v1') {
        notice.textContent=termProblem(response.status===401?'LOGIN_REQUIRED':response.status===403?'REVOKED':data?.code);
        if (data?.code==='CSV_TERM_PLAN_CHANGED') {
          for (const t of tools) t.editor.replaceChildren();
          later(1000,async()=>{
            await request();
            if (here() && !notice.textContent) notice.textContent="Questa proposta è stata aggiornata in un'altra finestra. Ho recuperato la versione più recente.";
          });
        }
        if (!plan) help.textContent='Puoi scegliere fra le proposte già disponibili o escludere la colonna.';
        return;
      }
      failures=0;
      if (results) {
        if (!Array.isArray(data.results?.items) || typeof data.results.mayBeIncomplete!=='boolean') {
          notice.textContent='Risultati non verificabili. Riprova la ricerca.';
          return;
        }
        help.textContent='';
        return results(data.results);
      }
      // A late decision belongs to the old card. Follow its owner-provided replacement
      // before offering edits. Loading the detached result itself must not loop.
      if (data.detached && data.originalChallenge===id && plan?.state==='PUBLISHING')
        return location.reload();
      plan=data;
      /* discovery */ item.article?.meanings?.discovery?.plan(plan);
      draw();
      if (!payload && pendingSearch) {
        const saved=pendingSearch;
        pendingSearch=null;
        if (saved.actor && saved.actor===item.actor && saved.id===id && saved.version===plan.version &&
            saved.hash===card.configuration_hash && plan.canEdit && plan.canSearch && !plan.reason)
          tools.find(t=>t.ordinal===saved.ordinal)?.resume(saved);
      }
      if (payload && !path) {
        for(const t of tools) t.editor.replaceChildren();
        focus(help);
      }
    }

    function draw() {
      group.replaceChildren();
      const {state,columns=[],reason,canEdit,canPublish,itemCount,completedCount}=plan;
      for(const tool of tools) tool.update();
      if ((state==='DONE' || plan.targetStop) && plan.originalChallenge===id && uuid.test(plan.replacementChallengeId) && id!==plan.replacementChallengeId) {
        /* discovery */ if (cards.get(id)?.article?.meanings?.discovery) return cards.get(id).article.meanings.discovery.replace(plan.replacementChallengeId);
        location.replace('?challenge='+plan.replacementChallengeId);
        return;
      }
      if (plan.awaitingCsv && state!=='DONE') {
        help.textContent=csvWait+' Il file resta riservato.';
        return later(ThsSession.pollDelay?.('terms:'+id,5000) ?? 5000,()=>request());
      }
      ThsSession.pollDelay?.('terms:'+id,null);
      if (plan.targetStop) element('p',plan.targetStop==='INCOMPATIBLE'?
        'Il significato scelto non è compatibile. Scegli un altro significato nella pagina delle colonne.':
        plan.targetStop==='CATALOG_CHANGED'?'Il catalogo è cambiato. Ricontrolla le scelte nella pagina delle colonne.':
        'Non ho potuto verificare i significati. Controlla la pratica e i permessi nella pagina delle colonne.',group);
      if (plan.detached && !plan.choice && !plan.correction)
        element('p','La scheda è cambiata. Nessuna decisione risulta registrata sul gruppo. Ricontrolla la proposta.',group);
      if (plan.detached && plan.published) element('p','Significati pubblicati. La scheda è cambiata. Verifica le colonne prima di usarli.',group);
      if (plan.correction) element('p',termProblem(plan.correction)+(plan.fittingItemCount!=null?' In una scheda entrano '+plan.fittingItemCount+' voci.':''),group);
      if (plan.pendingDuplicate) element('p','Un significato simile è in preparazione. I suoi dettagli sono riservati.',group);
      for (const d of plan.publishedDuplicates || []) element('p','Confronta «'+d.label+'» con il significato già pubblicato '+d.semanticId+' prima di decidere.',group);
      if (reason==='WAITING') {
        help.textContent='La proposta è salvata. Ricontrollo lo stato del catalogo alle '+new Date(plan.retryAt).toLocaleTimeString('it-IT')+'. Puoi chiudere e riaprire la pagina.';
        if (plan.alertOpen) element('p','Attesa prolungata. Ho registrato un avviso e continuo a verificare.',group);
      } else if (reason) help.textContent=plan.published && reason==='CSV_TERM_CONTEXT_CHANGED'
        ? 'I significati sono stati pubblicati. Il file nel frattempo è cambiato. Controlla quali significati utilizzare.' : termProblem(reason);
      else if (canEdit) {
        help.textContent='Tocca a te. Scegli un significato per ogni colonna. Puoi preparare più proposte e controllarle insieme prima di pubblicarle.';
        if (state==='CANCELLED' && !plan.published && !plan.targetStop && !plan.correction) element('p',plan.choice==='REJECTED'?'Hai rifiutato il gruppo.':plan.choice==='CHANGES_REQUESTED'?
          'Hai chiesto modifiche. Puoi preparare una proposta corretta.':'Proposta interrotta.',group);
      } else if (state==='READY') {
        help.textContent=!plan.canDecide?'La scheda è pronta. Serve una persona autorizzata a decidere.':plan.reconfirm?'Non risulta una decisione sulla scheda attuale. Controllala e conferma di nuovo.':'Tocca a te. Controlla tutti i significati prima di decidere.';
        if (plan.canReview && plan.canPropose && plan.expiresAt) later(Math.max(100,Date.parse(plan.expiresAt)-Date.now()),()=>request('/advance',{}));
      }
      else help.textContent=state==='PREPARING' && plan.reconfirm?'Sto rinnovando la scheda. Ti chiederò una nuova conferma.':state==='PREPARING'?'Preparo il gruppo. Ho raccolto '+completedCount+' significati su '+itemCount+'.':
        state==='PUBLISHING'?'Verifico la decisione per tutto il gruppo.':'Controllo i significati pubblicati e aggiorno le scelte.';
      if (reason==='CONFIRM_RETRY' && plan.canPropose)
        button(group,'Conferma di nuovo la preparazione',()=>request('/advance',{confirmRetry:true}));
      if (plan.reconciling && plan.canReview && reason && !['WAITING','LOGIN_REQUIRED'].includes(reason))
        button(group,'Verifica la decisione nel catalogo',()=>request('/advance',{}));
      if (reason==='LOGIN_REQUIRED' || reason==='REVIEW_REQUIRED' && plan.canReview)
        button(group,'Ricontrolla i permessi e riprendi',()=>request('/advance',{}));
      if (plan.canPropose && !canPublish)
        element('p','Puoi preparare i nuovi significati. Per pubblicarli servirà la conferma di una persona autorizzata.',group);
      if (!plan.canPropose && canEdit) element('p','Non puoi creare nuovi significati da questa scheda.',group);
      if (columns.length) {
        element('h3','Hai preparato '+itemCount+' nuovi significati.',group);
        for (const col of columns) {
          const field=card.rowModel.source.projection.header[col.ordinal];
          element('p',field+' · '+col.label+' · '+(col.entries?'Elenco «'+col.vocabularyLabel+'»':termType(col)),group);
          if (col.description) element('p',col.description,group);
          if (col.entries) {
            const list=element('ul','',group);
            for (const e of col.entries) element('li',e.label+(e.notation?' · '+e.notation:''),list);
          }
          if (canEdit && columns.length>1) button(group,'Togli dalla proposta «'+col.label+'»',()=>
            request('',{columns:columns.filter(c=>c!==col)}));
        }
        if (columns.some(c=>c.entries)) element('p',listWarning,group);
        if (state==='EDITING' && !reason && plan.canPropose) {
          element('p','Invio questi nomi al catalogo per i controlli. La pubblicazione richiederà ancora una conferma.',group);
          button(group,'Prepara il gruppo per la conferma',()=>request('/advance',{start:true}));
        }
        if (state==='READY' && plan.canDecide) {
          const choose=(decision,other)=>request('/decision',{decision,expectedContentHash:plan.hash,...other});
          if (canPublish) {
            element('p','Tutti i significati saranno disponibili anche per gli altri file. Il file e i suoi dati richiedono un’approvazione separata.',group);
            const label=element('label','',group), check=element('input','',label);
            check.type='checkbox';
            element('span','Dopo la pubblicazione, aggiorna le scelte per queste colonne.',label);
            const publish=button(group,'Approva e pubblica tutti i significati',()=>choose('APPROVED',{refresh:true}));
            publish.disabled=true;
            check.onchange=()=>{ publish.disabled=!check.checked; };
          }
          if (plan.canReject) {
            element('p','Se rifiuti o chiedi modifiche, nessuna voce del gruppo sarà pubblicata.',group);
            const note=field(group,'Motivo per tutto il gruppo, da 10 a 500 caratteri','',500);
            const refuse=decision=>{
              if ([...note.value.replace(/\s/gu,'')].length<10) {
                notice.textContent='Scrivi almeno 10 caratteri, senza contare gli spazi.';
                return note.focus();
              }
              choose(decision,{comment:note.value.trim()});
            };
            button(group,'Chiedi modifiche a tutto il gruppo',()=>refuse('CHANGES_REQUESTED'));
            button(group,'Rifiuta tutto il gruppo',()=>refuse('REJECTED'));
          }
        }
        if (state==='EDITING' || state==='READY' || state==='PREPARING' && !plan.busyUntil) {
          element('p','Se interrompi, le bozze già inviate rimangono nel catalogo senza essere pubblicate.',group);
          button(group,'Interrompi la proposta',()=>request('/advance',{cancel:true}));
        }
      }
      if (plan.canDetach) button(group,'Torna alla pratica senza aggiornare le colonne',()=>request('/advance',{cancel:true}));
      if (!reason && plan.busyUntil || reason==='WAITING' || !reason && ['PREPARING','PUBLISHING','REFRESHING'].includes(state)) {
        const due=Date.parse(plan.busyUntil || plan.retryAt) || 0;
        later(Math.max(100,Math.min(2147483647,due-Date.now())),()=>request('/advance',{}));
      }
    }

    function attach(parent,column) {
      const area=element('div','',parent), editor=element('div','',parent);
      const ordinal=column.ordinal;
      function edit(kind,saved) {
        editor.replaceChildren();
        const old=plan.columns?.find(c=>c.ordinal===ordinal && c.kind===kind);
        if (kind==='SEARCH') {
          const query=field(editor,'Parole da cercare nel catalogo',saved?.query || '',256);
          query.focus();
          element('p','La ricerca riguarda i significati pubblicati per questo tipo di dati. Non scrivere valori riservati.',editor);
          const show=({items,mayBeIncomplete})=>{
            results.replaceChildren();
            if (mayBeIncomplete) element('p','Potrebbero essercene altri: aggiungi una parola per restringere la ricerca',results);
            if (!items?.length && !mayBeIncomplete) element('p','Non ho trovato un significato adatto. Prova con altre parole.',results);
            else element('p','Se scegli un significato, controllo che sia adatto alla colonna. Non creo bozze e non pubblico dati.',results);
            if (plan.columns?.length && plan.state!=='CANCELLED') element('p','Concludi o interrompi la proposta in corso prima di usare un altro significato.',results);
            for (const term of items || []) {
              element('p',[term.label,term.description,termType(term)].filter(Boolean).join(' · '),results);
              if (!plan.columns?.length || plan.state==='CANCELLED') button(results,'Usa '+term.label,()=>
                request('',{ordinal,revisionId:term.revisionId,refresh:true}));
            }
            focus(results);
          };
          const search=()=>{
            if (!query.value.trim()) return query.focus();
            pendingSearch=saved || {id,ordinal,query:query.value.trim(),version:plan.version,
              hash:card.configuration_hash,actor:cards.get(id).actor,requestId:crypto.randomUUID()};
            saved=null;
            return request('',{query:pendingSearch.query},show);
          };
          button(editor,'Cerca nel catalogo',search);
          const results=element('div','',editor);
          if (saved) search();
          return;
        }
        let source;
        if (kind==='ENUM') {
          element('p',listWarning,editor);
          const book=valueBook(card);
          source=book.columns.get(ordinal);
          if (!source) {
            wantValues(card,ordinal,true);
            const waiting=element('p','Leggo le voci dal file.',editor);
            const check=()=>{
              if (!here() || !waiting.isConnected) return;
              if (book.columns.has(ordinal)) return edit(kind);
              waiting.textContent=book.message || 'Leggo le voci dal file.';
              if (book.reading || book.again) setTimeout(check,500);
            };
            return check();
          }
          if (!source.distinct || source.distinct>50 || source.values.length!==source.distinct || source.values.some(v=>v.length!==2)) {
            return focus(element('p',incompleteList,editor));
          }
          element('p','Voci diverse trovate nel file · '+source.distinct+'. Correggi i nomi prima di aggiungerli.',editor);
        }
        const label=field(editor,'Nome del significato',old?.label,90);
        label.focus();
        let description,unit,vocabulary;
        const entries=[];
        if (kind==='QUANTITY') {
          element('p','Tipo · Numero intero. I numeri con decimali non sono ammessi.',editor);
          description=field(editor,'Che cosa misura?',old?.description,1000);
          unit=field(editor,'Unità',old?.unit?.label,128);
        } else {
          vocabulary=field(editor,'Nome dell’elenco',old?.vocabularyLabel,90);
          source.values.forEach(([value],i)=>{
            const before=old?.entries.find(e=>e.sourceIndex===i);
            element('p','Nel file · '+visibleText(value),editor);
            entries.push([field(editor,'Nome pubblico della voce '+(i+1),before?.label ?? value,90),
              field(editor,'Codice facoltativo della voce '+(i+1),before?.notation,256)]);
          });
          const hint=element('p','',editor);
          hint.setAttribute('role','status');
          const normalized=value=>value.normalize('NFKC').toUpperCase().replace(/\s+/gu,'');
          function checkCodes() {
            const matches=entries.length && entries.every(([name,code])=>
              code.value.trim() && normalized(code.value)===normalized(name.value));
            const text=matches?'Se il codice è uguale al nome, lascialo vuoto: così ouf ti chiede conferma quando un valore è quasi uguale.':'';
            if (hint.textContent!==text) hint.textContent=text;
          }
          for (const [name,code] of entries) name.oninput=code.oninput=checkCodes;
          checkCodes();
        }
        element('p','Salvo la proposta per questa colonna. Potrai rivederla prima di inviarla.',editor);
        const error=element('p','',editor);
        error.setAttribute('role','alert');
        button(editor,old?'Salva le correzioni':'Aggiungi alla proposta',()=>{
          const col={ordinal,kind,label:label.value.trim()};
          const invalid=[label,description,unit,vocabulary,...entries.map(e=>e[0])].find(f=>f && (!f.value.trim() || [...f.value].length>f.maxLength));
          if (invalid) {
            error.textContent='Completa il campo con un nome o una descrizione entro '+invalid.maxLength+' caratteri.';
            return invalid.focus();
          }
          if (kind==='QUANTITY') Object.assign(col,{description:description.value.trim(),datatype:'http://www.w3.org/2001/XMLSchema#integer',unit:{label:unit.value.trim()}});
          else {
            col.vocabularyLabel=vocabulary.value.trim();
            col.entries=entries.map(([name,code],sourceIndex)=>({sourceIndex,label:name.value.trim(),...(code.value.trim()?{notation:code.value.trim()}:{})}));
            const equal=values=>new Set(values.map(v=>v.normalize('NFKC').toUpperCase().replace(/\s+/gu,' '))).size!==values.length;
            if (equal(col.entries.map(e=>e.label)) || equal(col.entries.map(e=>e.notation).filter(Boolean))) {
              error.textContent='Due voci hanno lo stesso nome o codice. Distingui le voci prima di continuare.';
              return;
            }
          }
          request('',{columns:[...(plan.columns || []).filter(c=>c.ordinal!==ordinal),col]});
        });
      }
      function update() {
        area.replaceChildren();
        if (!plan?.canEdit || plan.reason) return;
        if (plan.canSearch) {
          element('p','Puoi cercare un significato già pubblicato senza creare una proposta.',area);
          button(area,'Cerca con altre parole',()=>edit('SEARCH'));
        }
        if (plan.canPropose) {
          element('p','Apri un modulo per descrivere un numero intero o controllare le voci del file. Non invio nulla al catalogo.',area);
          button(area,'Proponi un numero con unità',()=>edit('QUANTITY'));
          button(area,'Proponi un elenco',()=>edit('ENUM'));
        }
      }
      tools.push({editor,update,ordinal,resume:saved=>edit('SEARCH',saved)});
      update();
    }
    /* discovery */ attach.refresh=()=>{ timer?.cancel?.(); if (sending) reloadPlan=true; else return request(); };
    Promise.resolve().then(()=>request());
    return attach;
  }

  function meaningView(card,article,flag) {
    const {columns,total,conflicts}=card.meaningReview, {plan,source}=card.rowModel;
    if (card.meaningReview.contract!=='ouf.csv-meaning-review.v1' || total!==columns.length || total<1 || total>1024 ||
        source.projection.header.length!==total || columns.some((c,i)=>c.ordinal!==i || !['VALUE','KEY'].includes(c.use))) {
      throw new Error('Non è possibile leggere le proposte per tutte le colonne.');
    }
    const editable=canApprove({card});
    element('h2',meaningText(card.reviewSnapshot.file.fileName) || 'Colonne della tabella',article);
    const offerTerms=editable && termActions(card,article);
    const summary=element('section','',article);
    summary.setAttribute('aria-label','Scelte sulle colonne');
    summary.className='meaning-progress';
    const progress=element('strong','',summary);
    progress.setAttribute('role','status');
    const next=element('button','Vai alla prossima colonna da scegliere',summary);
    next.type='button';
    const message=element('p','',summary);
    let confirmChoices;
    if (card.meaningReview.sameFile && editable && !card.meaningReview.settled) {
      element('p','Questo file è identico a quello già pubblicato. Controlla le scelte. Se sono le stesse, la pratica si chiude senza approvazione.',summary);
      confirmChoices=element('button','Conferma le scelte',summary);
      confirmChoices.type='button';
      confirmChoices.onclick=()=>{
        const item=cards.get(card.challenge_id);
        if (!item || !canApprove(item) || busy || item.card!==card || !view.ready() || pendingRows(rowBook(card))) return;
        item.closing=true;
        meaningJob(item).confirmed=true;
        queueMeanings(item);
      };
    }
    if (card.meaningReview.baseUnavailable)
      element('p','Non riesco a leggere la versione pubblicata. Non posso verificare quali colonne siano pubbliche. Puoi scegliere le colonne ora o ricaricare la pagina più tardi.',summary);
    element('p','Il file originale resta riservato.',article);
    element('p','Il file contiene '+source.observed.rowCount+' righe e '+total+' colonne.',article);
    const fileRows=card.rowCounts && element('section','',article);
    element('h3','Che cosa rappresenta una riga?',article);
    element('p',meaningText(plan.grain) || meaningText(termFor(card,plan.roots.record)?.labelIt),article);
    flag('SEMANTIC','grain',article);
    rowNumbers(card,article);
    for (const [i,group] of plan.groups.entries()) {
      const prefix=plan.groups.length>1 ? 'Gruppo '+(i+1)+' · ' : '';
      element('p',prefix+(group.action==='EXCLUDE'?'Righe escluse':group.key.length?'Le righe si distinguono in base a '+group.key.map(meaningText).join(' e ')+'.':'ouf numera le righe.'),article);
      flag('IDENTITY',group.id,article);
    }
    element('p','Gli avvisi sono indicativi. Anche senza avvisi il file può contenere dati personali o sensibili. In quel caso fermati e usa un file idoneo o il percorso dedicato.',article).className='warnings';
    if (editable) element('p','Se nessuna proposta è adatta, indica cosa contiene la colonna e premi «Chiedi modifiche all’agente».',article);
    const list=element('div','',article);
    const recap=element('section','',article);
    recap.setAttribute('aria-label','Riepilogo delle colonne chiave');
    element('h3','Colonne che distinguono le righe',recap);
    const localKeys=new Set(plan.leaves.filter(l=>l.target?.role==='LOCAL_KEY').map(l=>l.field));
    const rows=columns.map(column=>{
      const {ordinal}=column, field=source.projection.header[ordinal];
      const keyView=column.use==='KEY' && optionView(column.options[0],true,localKeys.has(field));
      if (keyView) {
        const name=meaningText(column.title) || 'Colonna '+(ordinal+1);
        element('p',[name,keyView.title,...keyView.lines].join(' · '),recap);
      }
      const warning=Object.hasOwn(card.personalWarnings || {},field) && card.personalWarnings[field];
      const base=meaningChoice(column,column.choice,warning);
      const previous=editable && !card.meaningReview.baseUnavailable && column.published;
      const suggested=previous && meaningChoice(column,{...previous,checked:false,open:false},warning);
      const review=!column.choice && suggested && previous.open && warning ? 'Controlla i dati personali e scegli di nuovo chi potrà leggerla.' : '';
      if (review) suggested.open=undefined;
      const box=element('section','',list);
      box.className='csv-column meaning-column pending-column';
      const body=element('div','',box);
      const side=element('div','',box);
      const note=element('div','',box);
      flag('FIELD',field,note);
      return {column,field,review,keyView,warning,base,choice:column.choice ? base : suggested || null,suggested,box,body,side};
    });
    let cursor=-1;
    const view=article.meanings={rows,build,message,update,showConflicts,confirmChoices,ready:()=>!view.recordProblem &&
      rows.length===total && rows.every(r=>decided(r.choice) && !r.problem && !r.notice)};
    /* discovery */ if (editable && card.termVerification==='COMPLETE' && typeof CsvDiscovery!=='undefined')
      /* discovery */ view.discovery=CsvDiscovery.mount({card,summary,element,uuid,terms:offerTerms,current:()=>cards.get(card.challenge_id),
        /* discovery */ available:item=>!busy && canApprove(item),controls,queueMeanings,readMeaning,meaningJob});
    article.matchesAccess=()=>view.drawn && card.meaningReview.settled===true && card.rowModel.result.status==='PASS' && view.ready() && rows.every(r=>sameChoice(r.choice,r.base)) &&
      !(fileRows && pendingRows(rowBook(card)));
    if (fileRows) rowsView(rowBook(card),fileRows,{source:'api/'+card.challenge_id+'/rows',counts:card.rowCounts,card});
    // The key keeps its place. Any other column goes where the chosen proposal says.
    const showLinks=linksView(card,article,()=>rows.flatMap(({field,column,choice})=>{
      if (column.use==='KEY') return linkLeaf(plan.leaves.find(l=>l.field===field),choice?.open===true,!!column.options[0]?.openable);
      const option=column.options.find(o=>o.optionId===choice?.optionId);
      return option ? {field,node:option.node,open:choice.open===true,openable:!!option.openable,inputs:option.inputs} : [];
    }),card.meaningReview.nodes,left=>{
      for (const row of rows) {
        row.left=left.get(row.field);
        if (row.outside) showOutside(row.outside,row.left);
      }
    });
    function update() {
      const count=rows.filter(r=>decided(r.choice) && !r.notice && !r.problem).length;
      const message=view.recordProblem ? 'Controlla quale colonna descrive la riga.' :
        rows.some(r=>r.problem || r.notice) ? 'Colonne da ricontrollare: '+(total-count)+'.' :
        'Hai confermato '+count+(count===1?' colonna':' colonne')+' su '+total+'.';
      if (progress.textContent!==message) progress.textContent=message;
      const ready=view.ready();
      if (confirmChoices) ThsSession.limit(confirmChoices,!ready);
      next.disabled=ready;
      recap.hidden=!ready || !rows.some(row=>row.keyView);
      showLinks?.();
    }
    function showConflicts(groups,reasons=[]) {
      const involved=new Map();
      view.recordProblem='';
      for (const [i,group] of groups.entries()) {
        if (reasons?.[i]==='CSV_RECORD_PROPERTY_REQUIRED') {
          const direct=columns.filter(c=>c.options.some(o=>o.describesRecord))
            .map(c=>(c.ordinal+1)+' ('+(meaningText(c.title) || 'Senza titolo')+')');
          const suggestion=direct.length
            ? 'Scegli un significato che riguarda la riga stessa per almeno una di queste colonne: '+direct.join(', ')+'. Oppure segna'
            : 'Per proporre un significato che riguarda la riga stessa, segna';
          view.recordProblem='Nessuna colonna scelta descrive direttamente la riga. '+suggestion+
            ' «Nessuna di queste» per una colonna che descrive la riga, scrivi che cosa contiene e premi «Chiedi modifiche all’agente».';
          continue;
        }
        const positions=Array.isArray(group)?group:[group];
        const problem=meaningProblem(positions,reasons?.[i]);
        for (const ordinal of positions) {
          const known=involved.get(ordinal);
          if (!known?.includes(problem)) involved.set(ordinal,known?known+' '+problem:problem);
        }
      }
      for (const row of rows) {
        row.problem=involved.get(row.column.ordinal) || '';
        if (row.alert && row.alert.textContent!==(row.notice || row.problem)) row.alert.textContent=row.notice || row.problem;
      }
      update();
    }
    function build(row) {
      if (row.sync) return;
      const {column,warning,box,body,side}=row, {ordinal,options,use}=column;
      box.className='csv-column meaning-column';
      const title=meaningText(column.title) || 'Senza titolo';
      const heading=element('h4','Colonna '+(ordinal+1)+' di '+total+' — '+title,body);
      heading.id='column-'+ordinal;
      const prior=row.suggested && element('p',column.published.open
        ? "Nella versione precedente era aperta. Per aprirla di nuovo verifica i valori e scegli chi potrà leggerla."
        : 'Come nella versione pubblicata.',body);
      if (column.previousLabel && !column.choice) {
        const label=meaningText(column.previousLabel);
        element('p',"L'ultima volta avevi scelto "+(label?'«'+label+'»':'un significato')+". Non posso confermare che sia ancora lo stesso. Scegli di nuovo.",body);
      }
      heading.tabIndex=-1;
      box.setAttribute('aria-labelledby',heading.id);
      valuesView(card,ordinal,row.field,side,box);
      row.alert=element('p',row.notice || row.problem,body);
      row.alert.id='conflict-'+ordinal;
      row.alert.className='meaning-conflict';
      row.alert.setAttribute('role','alert');
      const group=element('fieldset','',body);
      element('legend','Che cosa contiene questa colonna?',group);
      group.setAttribute('aria-describedby',row.alert.id);
      group.disabled=!editable;
      const key=use==='KEY';
      if (column.catalogChanged) element('p','Il catalogo è cambiato. Alcune proposte non sono più disponibili.'+
        (column.choice?' La tua scelta è conservata.':' Controlla questa colonna.'),group).className='warnings';
      if (column.refused) element('p',refusedChoice(column,row.keyView),group).className='warnings';
      if (column.complete===false) element('p','La ricerca non ha potuto esaminare tutti i percorsi disponibili.',group);
      else if (!options.length) element('p','Non ho trovato un significato verificato per questa colonna.',group);
      const proof=readerProof(card,ordinal), partial=key?[]:partialDates(proof);
      if (partial.length) element('p',partial.map(line=>line+'. ').join('')+
        dateRule(card.readerProofs.partialRule,proof),group);
      const integers=key?'':partialIntegers(card.readerProofs?.partialRule,proof);
      if (integers) element('p',integers,group);
      function radio(parent,name,id,text,select,option,lines=[]) {
        const label=element('label','',parent);
        const input=element('input','',label);
        input.type='radio'; input.id=id; input.name=name+'-'+ordinal; input.autocomplete='off';
        element('strong',text,label);
        for (const line of lines) element('span',line,label);
        if (option) explainOption(option,label,card.meaningReview.vocabularyTitles,proof);
        const detail=option && termType(termFor(card,option.propertyIri));
        if (detail) element('span',detail,label);
        input.onchange=()=>{ if (input.checked) select(); };
        return input;
      }
      function change(choice,review='') {
        const item=cards.get(card.challenge_id);
        if (!item || item.stale || item.closing || item.card!==card || busy || !canApprove({card})) return;
        row.notice=row.pending=null;
        const nextChoice=meaningChoice(column,choice,warning);
        if (!sameChoice(row.choice,nextChoice)) row.pendingCheck=false;
        row.review=review;
        row.choice=review ? {...nextChoice,open:undefined} : nextChoice;
        view.recordProblem='';
        row.sync();
        update();
        queueMeanings(item,row);
      }
      const buttons=options.map((option,i)=>{
        const {title,lines}=row.keyView || optionView(option,false,false);
        return radio(group,'meaning','meaning-'+ordinal+'-'+i,title || 'Proposta '+(i+1),
          ()=>{
            /* discovery */ if (row.added?.has(option.optionId) && row.choice?.optionId!==option.optionId) return change({action:'SELECT',optionId:option.optionId,open:false});
            const keep=row.choice?.open===true;
            const review=!keep?'':!option.openable?'Questo significato non può essere pubblico. Scegli di nuovo la visibilità o il significato.':
              option.requiresReopening?'Questa proprietà è riservata finché non la riapri. Scegli di nuovo chi potrà leggerla.':
              warning?'Controlla i dati personali e scegli di nuovo chi potrà leggerla.':'';
            change({action:key?'KEEP':'SELECT',optionId:option.optionId,open:!!keep && !review},review);
          },option,lines);
      });
      if (!key && offerTerms) offerTerms(group,column);
      /* discovery */ if (!key) view.discovery?.attach(body,row);
      if (!key) element('p','Se la escludi, la colonna rimane nel file originale e non entra nei dati caricati.',group);
      const exclude=!key && radio(group,'meaning','exclude-'+ordinal,'Non usare questa colonna',()=>change({action:'EXCLUDE'}));
      if (warning) element('p',meaningText(warning) || 'Possibili dati personali.',body).className='warnings';
      columnAudience(body);
      const privacy=element('fieldset','',body);
      element('legend','Chi potrà leggerla?',privacy);
      const closed=radio(privacy,'access','private-'+ordinal,'Mantieni riservata',()=>change({...row.choice,open:false}));
      let checked;
      if (warning) {
        const label=element('label','',privacy);
        checked=element('input','',label);
        checked.type='checkbox'; checked.id='checked-'+ordinal; checked.autocomplete='off';
        element('span','Ho verificato: non contiene dati personali',label);
        checked.onchange=()=>{
          row.pendingCheck=checked.checked && !row.choice?.open;
          if (!checked.checked && row.choice?.open) return change({...row.choice,open:false},'Scegli di nuovo chi potrà leggerla.');
          opened.disabled=!checked.checked;
          help.hidden=checked.checked;
        };
      }
      const opened=radio(privacy,'access','public-'+ordinal,'Apri alle persone autorizzate',()=>change({...row.choice,open:true,checked:checked?.checked}));
      const reopen=options.some(o=>o.requiresReopening) && element('p','Questa proprietà è chiusa. Anche se scegli «Apri alle persone autorizzate», resterà riservata finché non la riapri dalla pubblicazione.',privacy);
      const help=element('p','Per aprire questa colonna, seleziona prima «Ho verificato».',privacy);
      help.id='help-'+ordinal;
      opened.setAttribute('aria-describedby',help.id);
      row.outside=outsideNotice(body);
      showOutside(row.outside,row.left);
      const fixed=element('p','Questa colonna resterà riservata.',body);
      const review=element('p','',body);
      review.className='warnings';
      const resolve=element('div','',body);
      row.sync=()=>{
        const choice=row.choice;
        if (prior) prior.hidden=!sameChoice(choice,row.suggested);
        row.alert.textContent=row.notice || row.problem;
        resolve.hidden=!row.notice;
        if (row.notice && row.base) {
          const keep=element('button','Mantieni la scelta mostrata',resolve);
          keep.type='button';
          keep.onclick=()=>change(row.base);
          if (row.pending) {
            const local=row.pending.choice;
            const title=choiceTitle(local,options,row.keyView);
            const restore=element('button','Ripristina la mia scelta · '+title+(local.open?' · Pubblica':''),resolve);
            restore.type='button';
            restore.onclick=()=>change(local);
          }
        }
        const index=choice?.action==='KEEP'?0:options.findIndex(o=>o.optionId===choice?.optionId);
        row.requiresReopening=!!options[index]?.requiresReopening;
        if (reopen) reopen.hidden=!row.requiresReopening;
        buttons.forEach((b,i)=>b.checked=i===index);
        if (exclude) exclude.checked=choice?.action==='EXCLUDE';
        review.hidden=!row.review;
        review.textContent=row.review || '';
        privacy.hidden=!row.review && (!options.some(o=>o.openable) || choice?.action==='EXCLUDE' || !!choice && !options[index]?.openable);
        privacy.disabled=!editable || index<0 || privacy.hidden;
        fixed.hidden=!!row.review || index<0 || !!options[index]?.openable;
        closed.checked=index>=0 && choice?.open===false;
        opened.checked=choice?.open===true;
        if (checked) {
          checked.checked=!!choice?.checked || !!row.pendingCheck;
          checked.disabled=index>=0 && !options[index]?.openable;
        }
        opened.disabled=!options[index]?.openable || !!warning && !checked.checked;
        help.hidden=!warning || !options[index]?.openable || !opened.disabled;
      };
      row.sync();
      row.focus=()=>{ heading.focus({preventScroll:true}); heading.scrollIntoView({block:'center'}); };
    }
    next.onclick=()=>{
      for (let i=0;i<rows.length;i++) {
        cursor=(cursor+1)%rows.length;
        const row=rows[cursor];
        if (!decided(row.choice) || row.problem || row.notice) { build(row); row.focus(); break; }
      }
    };
    showConflicts(conflicts,card.meaningReview.conflictReasons);
    // Keep the order and native tab sequence, yielding between blocks on long files.
    let index=0;
    function draw() {
      const end=Math.min(rows.length,index+16);
      while (index<end) build(rows[index++]);
      view.drawn=index===rows.length;
      if (!view.drawn) requestAnimationFrame(()=>{ if (article.isConnected) draw(); });
      else if (cards.get(card.challenge_id)?.article===article) controls();
    }
    draw();
    if (editable) element('p','Con «Approva e pubblica» avvii subito la pubblicazione.',article);
    if (card.termVerification!=='COMPLETE') element('p','Alcuni significati sono ancora da verificare.',article).className='warnings';
  }

  // What is happening to the table, for the person who approves it. The reason is written by the owner.
  const csvLoading='approvata, caricamento in corso';
  const csvStates={IN_REVIEW:'in revisione',CHANGES_REQUESTED:'modifiche richieste',REJECTED:'rifiutata',STALE:'da correggere',
    CANCELLED:'annullata',REVOKED:'revocata',APPROVED:'approvata',CANDIDATE_FROZEN:csvLoading,RESERVED:csvLoading,
    PUBLISHED:csvLoading,INSTALLED:csvLoading,AUTHORIZED:csvLoading,OUTCOME_READY:csvLoading,VISIBLE:'pubblicata',
    HELD:'ferma',BLOCKED:'ferma'};
  const csvDecisions={APPROVED:'Hai approvato questa proposta',REJECTED:'Hai rifiutato questa proposta',
    CHANGES_REQUESTED:'Hai chiesto modifiche a questa proposta'};
  const moment=value=>{
    const date=new Date(value);
    return value && Number.isFinite(date.valueOf()) ? ' ('+date.toLocaleString('it-IT',{timeZone:'Europe/Rome',dateStyle:'long',timeStyle:'short'})+')' : '';
  };
  const csvMessage=text=>text?.replace(/ (Codice |e comunica il codice )LOT_INSTALL_HELD(?::[A-Z_]+)?\.$/,
    (_,prefix)=>prefix==='Codice '?'':'.');
  const csvStopped=state=>['HELD','BLOCKED'].includes(state);
  function csvOutcome(card,article,session) {
    const section=element('section','',article);
    section.id='csv-outcome';
    section.setAttribute('role','status');
    const state=element('strong','',section), reason=element('p','',section), decision=element('p','',section);
    const totals=element('p','',section);
    const anomaly=element('p','',section);
    const proceed=element('button','',section);
    proceed.type='button';
    const link=article.publishedLink=element('a','',section);
    link.hidden=true;
    const large=card.capacity;
    if (large?.linkedColumns.length) {
      const names=large.linkedColumns.map(ordinal=>card.rowModel.source.projection.header[ordinal]).join(', ');
      element('p','Colonne che creano oggetti collegati: '+names+'. '+(card.meaningReview
        ? 'Per escluderle scegli «Escludi questa colonna» qui sotto.'
        : 'Per escluderle segnalale qui sotto e premi «Chiedi modifiche».'),section);
    }
    article.showOutcome=({onboardingState,progress,decision:taken,publishedDataUrl,rowCounts})=>{
      section.className=large || csvStopped(onboardingState)?'warnings':'state';
      // Written only when it changes, or a screen reader would repeat it at every read.
      const texts=['Stato: '+(csvStates[onboardingState] || 'da verificare'),csvMessage(progress?.message) || '',
        taken?.outcome==='APPROVED' && taken.actor ? 'Approvazione di '+taken.actor+moment(taken.at)+'.' :
        csvDecisions[taken?.outcome] ? csvDecisions[taken.outcome]+moment(taken.at)+'.' : ''];
      for (const [i,part] of [state,reason,decision].entries()) {
        if (part.textContent!==texts[i]) part.textContent=texts[i];
        part.hidden=!texts[i];
      }
      const counts=onboardingState==='VISIBLE' && rowCounts && Number.isInteger(rowCounts.entered) && Number.isInteger(rowCounts.held)
        ? 'Righe entrate: '+rowCounts.entered+' · ferme: '+rowCounts.held+' · identiche: '+(rowCounts.codes?.['!IDENTICAL_COPY'] || 0) : '';
      if (totals.textContent!==counts) totals.textContent=counts;
      totals.hidden=!counts;
      const pending=onboardingState==='VISIBLE' && progress?.anomalyReviewPending===true;
      proceed.hidden=anomaly.hidden=!pending;
      proceed.textContent=pending?'Prosegui con i dati pubblicati':'';
      if (pending) {
        const {revision,version:expectedVersion,outcomeReceiptRef}=progress;
        const names=progress.loadOutcome.anomalyOrdinals.map(i=>card.rowModel.source.projection.header[i]);
        anomaly.textContent=(names.length?'Colonne con anomalie: '+names.join(', ')+'. ':'')+
          'Puoi proseguire senza modificare i dati pubblicati. I dubbi sui vocabolari restano da decidere.';
        proceed.onclick=async()=>{
          if (proceed.disabled) return;
          proceed.disabled=true;
          try {
            const response=await ThsSession.fetch('api/'+card.challenge_id+'/continue-visible',{
              method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json',[session.csrfHeader]:session.csrfToken},
              body:JSON.stringify({expectedVersion,revision,outcomeReceiptRef})});
            if (!response.ok) throw await ownerError(response);
            const saved=await response.json();
            if (saved.practiceRef!==progress.onboardingVersionId || saved.revision!==revision ||
                saved.outcomeReceiptRef!==outcomeReceiptRef || saved.anomalyReviewPending!==false) throw new Error();
            proceed.hidden=true;
            anomaly.textContent='Scelta registrata. Torna alla chat per proseguire dalla stessa revisione.';
          } catch (error) {
            anomaly.textContent=error.code==='CSV_FILE_CHANGED'?
              'Il file è cambiato. Questa revisione richiede il file originale.':
              'Scelta non verificata. Riapri la scheda per controllare lo stato prima di proseguire.';
          }
        };
      }
      if (/^https?:\/\//.test(publishedDataUrl)) {
        link.href=publishedDataUrl;
        if (link.hidden) link.textContent='Apri i tuoi dati pubblicati';
        link.hidden=false;
      } else { link.hidden=true; link.removeAttribute?.('href'); }
    };
    article.showOutcome(card);
  }

  function csvReview(card, article, flag) {
    if (card.meaningReview) return meaningView(card,article,flag);
    const {plan,source,revision,result} = card.rowModel, previous = card.previousPlan;
    const joined = (...parts) => parts.filter(Boolean).join(' · ');
    const unknown=new Map();
    function label(iri) {
      if (termFor(card,iri)?.labelIt) return termLabel(card,iri);
      if (!unknown.has(iri)) unknown.set(iri,unknown.size+1);
      return 'Significato da verificare '+unknown.get(iri);
    }
    const accessReason=leaf=>leaf.accessReason==='Riservata per difetto.' ? 'È la scelta iniziale per proteggere i dati.' : leaf.accessReason;
    const technical = ref => card.localKeyEnabled && ref?.role==='LOCAL_KEY';
    const target = ref => technical(ref) ? 'Serve solo a distinguere le righe. Il valore non sarà pubblicato.' : ref ? label(ref.propertyIri) : 'Nessuna proprietà verificata';
    function classTerm(iri,parent) {
      element('p',joined(label(iri),termFor(card,iri)?.descriptionIt),parent);
      termIdentifier(card,iri,parent);
    }
    const shared=new Map();
    for (const leaf of plan.leaves) {
      const iri=leaf.target?.propertyIri;
      if (iri && leaf.action==='INCLUDE') shared.set(iri,(shared.get(iri)||0)+1);
    }
    function meaning(ref,parent,plain=false) {
      const iri=!technical(ref) && ref?.propertyIri;
      element('p',iri ? label(iri) : target(ref),parent);
      if (shared.get(iri)>1) {
        const index=plan.nodes.findIndex(n=>n.id===ref.node);
        const node=plan.nodes[index];
        const object=node ? label(node.path.at(-1).classIri)+' (collegamento '+(index+1)+')' : label(plan.roots[ref.node]);
        element('p','Oggetto: '+object,parent);
        element('p','Le colonne con questa proprietà condividono la stessa autorizzazione. Puoi aprirle solo tutte insieme.',parent);
      }
      if (iri && !plain) termIdentifier(card,iri,parent);
    }
    const identity = group => group.action === 'EXCLUDE' ? 'Righe escluse' :
      !group.key.length ? 'ouf numera le righe.' : 'Due righe si distinguono in base a ' + group.key.join(' e ') +
      (group.scope === 'LOT' ? ' nel file corrente.' : ' anche tra caricamenti.');
    function condition({field,in:values}) {
      const filled=values.filter(Boolean).map(v=>'«'+v+'»').join(' o ');
      return '«'+field+'» '+[filled && 'vale '+filled,values.includes('') && 'è vuota'].filter(Boolean).join(' oppure ');
    }
    const conditions = (group,groups) => group.when.length ? 'Righe in cui '+group.when.map(condition).join(', e inoltre ') :
      groups.length>1 ? 'Tutte le altre righe del file' : 'Tutte le righe del file';
    const reading = id => ({IDENTITY:'testo',TEXT_NFC_TRIM_V1:'testo normalizzato senza spazi esterni',
      DECIMAL_COMMA_V1:'numero con virgola',DECIMAL_DOT_V1:'numero con punto',INTEGER_V1:'numero intero',
      DATE_ISO_V1:'data',DATE_DMY_V1:'data giorno/mese/anno',DATE_DMY_DASH_V1:'data giorno-mese-anno',DATETIME_ISO_OFFSET_V1:'data e ora con fuso',VALUE_MAP_V1:'valore da tabella',
      VALUE_MAP_V2:'voce del vocabolario verificato'})[id] || 'Lettura da verificare';
    function jointReading(rule,rows,distinct) {
      const ways=[...new Set(rule.routes.map(route=>route.criterion==='LABEL'?'per nome':'per codice'))];
      const date=rule.validity.field
        ? 'Per ogni riga usiamo la data della colonna «'+rule.validity.field+'».'
        : 'Usiamo la data di osservazione perché la fonte è dichiarata corrente.';
      if (rule.engineHash) {
        const counts=(label,c)=>label+' '+c.total+'. Abbinati '+c.positive+', senza corrispondenza '+c.negative+
          ', dubbi '+c.doubt+', mancanti '+c.missing+'.';
        return ['Confronto '+ways.join(' e ')+'.',date,counts('Valori distinti',distinct),counts('Righe',rows),
          'I dubbi restano da decidere e non bloccano il caricamento. Gli originali restano riservati.'].join(' ');
      }
      const other=rows.unmatched-rows.ambiguous-rows.conflicting-rows.outOfPeriod;
      return ['Confronto '+ways.join(' e ')+'.',date,
        'Righe riconosciute '+rows.matched+' su '+rows.total+'. Righe non riconosciute '+(rows.unmatched+rows.missing)+'.',
        'Righe con dati assenti '+rows.missing+', ambigue '+rows.ambiguous+', in conflitto '+rows.conflicting+
          ', fuori periodo '+rows.outOfPeriod+', senza corrispondenza o con data non utilizzabile '+other+'.',
        'I valori originali non riconosciuti restano riservati.'].join(' ');
    }
    function reader(leaf) {
      const rule=leaf.codelist?.rule;
      if (rule) {
        const summary=card.codelists?.find(item=>item.field===leaf.field);
        if (!summary) return 'Ricevuta mancante. Richiedi una nuova verifica.';
        const {distinct,rows}=summary;
        if (!distinct || !rows) return 'Confronto con il vocabolario. I conteggi non sono disponibili. Richiedi una nuova verifica.';
        if (['ouf.codelist.rule.v2','ouf.codelist.rule.v3'].includes(leaf.codelist.contract)) return jointReading(rule,rows,distinct);
        const match=rule.match;
        const criterion=({NOTATION:'notazione',NOTATION_LEVEL:'notazione al livello '+match.level,
          PAIR:'codice e descrizione in «'+match.descriptionField+'» ('+match.language+')',
          LOCAL_MAP:'mappa locale approvata'})[match.criterion];
        const transforms={TRIM_ASCII:'elimina gli spazi esterni',COLLAPSE_ASCII:'riduci gli spazi multipli',
          UPPER_ASCII:'converti in maiuscolo',LOWER_ASCII:'converti in minuscolo',
          PAD_LEFT:'completa con zeri fino a '+rule.normalization.width+' cifre',STRIP:'togli gli zeri iniziali'};
        const steps=Object.values(rule.normalization).map(k=>transforms[k]).filter(Boolean);
        if (!['STRIP','PAD_LEFT'].includes(rule.normalization.leadingZeros)) steps.push('conserva gli zeri iniziali');
        const date=rule.validity.field?'campo «'+rule.validity.field+'»':rule.validity.date || 'giorno di osservazione';
        const before=card.previousPlan?.leaves?.find(item=>item.field===leaf.field)?.codelist;
        return ['Vocabolario '+(termFor(card,rule.vocabulary.schemeIri)?.labelIt || rule.vocabulary.schemeIri)+' · edizione '+rule.vocabulary.edition+'.',
          'Confronto per '+criterion+' alla data del '+date+'.',steps.join(', ')+'.',
          'Codici distinti riconosciuti '+distinct.matched+' su '+distinct.total+'. Righe valorizzate riconosciute '+
            rows.matched+' su '+(rows.total-rows.missing)+'. Codici ambigui '+distinct.ambiguous+'.',
          distinct.unmatched?'Codici in sospeso '+distinct.unmatched+'. Righe in sospeso '+rows.unmatched+'. Gli originali restano riservati. Le altre informazioni saranno pubblicate. Dopo un aggiornamento approvato la verifica ripartirà automaticamente.':'Copertura completa.',
          before?(before.ruleHash===leaf.codelist.ruleHash?'Regola invariata.':'Regola modificata rispetto alla revisione precedente.'):'Nuova regola.'
        ].join(' ');
      }
      if (leaf.action==='EXCLUDE') return 'Non verrà acquisita';
      // Plain objects inherit Object.prototype.constructor.
      if (Object.hasOwn(leaf,'constructor')) {
        const {constructorId,inputs,params}=leaf.constructor;
        const input = i => '«'+i.fieldName+'» ('+reading(i.reader)+')';
        if (constructorId==='TEXT_JOIN_V1')
          return 'Unisci le parti non vuote in questo ordine, '+inputs.map(input).join(', ')+
            '. Separatore '+JSON.stringify(params.separator).replace(/^" +"$/,s=>s.length===3?'uno spazio':(s.length-2)+' spazi')+'.';
        const axis = {lat:'latitudine',lon:'longitudine'};
        return 'Crea un punto geografico da '+inputs.map(i=>axis[i.role]+' '+input(i)).join(' e ')+
          '. Salva prima la longitudine e poi la latitudine (WGS 84).';
      }
      const steps=(leaf.transformations || []).map(step=>({
        SPACES_V1:'elimina gli spazi esterni e riduci quelli interni a uno',
        UPPER_ASCII_V1:'converti in maiuscolo le lettere a–z',
        LOWER_ASCII_V1:'converti in minuscolo le lettere A–Z'
      })[step]);
      if (leaf.nativeList) return leaf.nativeList.kind==='LIST' ? 'Identificativo della lista' :
        'Voce della lista indicata da «'+leaf.nativeList.listField+'»';
      if (!steps.length && leaf.reader==='IDENTITY') return 'Valore originale';
      return [...steps,'leggi come '+reading(leaf.reader)].join(' → ');
    }
    const use = leaf => technical(leaf.target) ? 'Solo uso locale' : leaf.action === 'EXCLUDE' ? 'Esclusa' : leaf.target?.role === 'IDENTITY' ? 'Identità' : 'Proprietà';
    const access = leaf => ({OPEN:'Persone autorizzate, anche attraverso il chatbot',ANONYMOUS:'Anche chi non ha effettuato l’accesso',
      RESTRICTED:'Solo persone autorizzate',PERSONAL:'Persone autorizzate ai dati personali',
      SENSITIVE:'Persone autorizzate ai dati sensibili'})[leaf.dataAccessLabel] || 'Da verificare';
    element('h2',(card.reviewSnapshot.file.fileName || 'Tabella CSV')+' · revisione ' + revision,article);
    // The server serves this card only to the person who uploaded the file.
    element('p','Il file caricato da te contiene ' + source.observed.rowCount +
      ' righe di dati e ' + plan.leaves.length + ' colonne.',article);
    element('h3','Che cosa rappresenta una riga?',article);
    element('p',plan.grain,article);
    classTerm(plan.roots.record,article);
    flag('SEMANTIC','grain',article);
    rowNumbers(card,article);
    for (const [index,group] of plan.groups.entries()) {
      const row = element('section','',article);
      element('h4',(plan.groups.length>1?'Gruppo '+(index+1)+' di '+plan.groups.length+' · ':'')+conditions(group,plan.groups),row);
      if (card.localKeyEnabled && group.action==='INCLUDE' && group.key.length) {
        const components=group.key.map(k=>plan.leaves.find(l=>l.field===k));
        const count=plan.groups.length===1 ? source.observed.rowCount : null;
        if (count!=null) element('p',count+' righe interessate nel file corrente.',row);
        if (result.status==='PASS') {
          element('p','Nessun valore manca nelle colonne usate per distinguere le righe. Ogni riga si distingue dalle altre e nessuna colonna è superflua.',row);
          if (components.some(l=>technical(l.target))) {
            if (components.length>1) element('p','Queste colonne insieme distinguono le righe, nell’ordine indicato.',row);
            else element('p',group.key[0]+' distingue tutte le righe'+(count==null?' del gruppo':'')+
              '. Posso usarlo come codice locale senza attribuirgli un significato pubblico. Il codice non sarà pubblicato come proprietà.',row);
          }
        } else if (result.rules?.some(r=>r.status==='FAIL' && r.code.startsWith('KEY_')))
          element('p','Non riesco a distinguere tutte le righe. Puoi indicare altre colonne, chiarire cosa rappresentano le righe o caricare un file corretto.',row);
        else element('p','Verificherò se queste colonne distinguono tutte le righe.',row);
        element('p','Prima di collegare queste righe a quelle di un altro caricamento occorre verificare che la fonte sia la stessa e che il codice abbia mantenuto lo stesso significato.',row);
      }
      element('p',identity(group) + ' ' + group.reason,row);
      if (group.classIri) classTerm(group.classIri,row);
      flag('IDENTITY',group.id,row);
    }
    if (card.personalWarnings) accessColumns(card,article,flag,reader,target,meaning,label,accessReason);
    else {
      element('h3','Colonne, alternative e lacune',article);
      const table=scrollTable('Decisione per ogni colonna del file',['Colonna del file','Valori nel file','Che cosa significa','Come verrà letta',
        'Utilizzo','Chi può leggerla','Motivo e alternative','Da modificare'],article,'csv-columns');
      for (const leaf of plan.leaves) {
        const tr = element('tr','',table), excluded=leaf.action==='EXCLUDE';
        element('th',leaf.field,tr).scope='row';
        valuesView(card,source.projection.header.indexOf(leaf.field),leaf.field,element('td','',tr),tr);
        const term=element('td','',tr);
        meaning(leaf.target,term,['ouf.codelist.rule.v2','ouf.codelist.rule.v3'].includes(leaf.codelist?.contract));
        const description=termFor(card,leaf.target?.propertyIri)?.descriptionIt;
        if (description) element('p',description,term);
        if (leaf.verdict !== 'FIT') element('p','Corrispondenza da verificare.',term);
        const how=element('td',reader(leaf),tr);
        readerCoverage(card,leaf,how);
        if (card.vocabularyUnverified && !excluded && leaf.reader==='IDENTITY')
          element('p','I valori non sono stati confrontati con un elenco di termini riconosciuti.',how);
        element('td',use(leaf),tr);
        columnAudience(element('td',excluded ? 'Nessuno' : joined(access(leaf),accessReason(leaf)),tr));
        const choices = element('td',leafReason(card,leaf),tr);
        for (const choice of leaf.alternatives) element('p',joined(target(choice.target),choice.fact),choices);
        if (leaf.dependsOn.length) element('p','Dipende da ' + leaf.dependsOn.join(', '),choices);
        flag('FIELD',leaf.field,element('td','',tr));
      }
    }
    if (previous) {
      element('h3','Cosa cambia rispetto alla revisione precedente?',article);
      for (const note of card.previousFeedback || []) element('p',(note.section==='FIELD'?note.target:'Osservazione')+' · '+(note.agentNote || note.comment || 'Da verificare'),article);
      const changes=scrollTable('Confronto con la revisione precedente',
        ['Voce','Prima','Adesso','Perché è cambiata','Altre voci ricontrollate'],article,'csv-changes');
      function compare(name,a,b,explain) {
        const before=a?explain(a,previous):'Assente', after=b?explain(b,plan):'Rimossa';
        const same=JSON.stringify(a)===JSON.stringify(b) && before===after;
        const row=element('tr','',changes);
        element('th',name,row).scope='row';
        for (const text of [before,after,
          same?'Invariata':card.progress?.accessRevision?'Scelta di accesso nella scheda':plan.change?.answer || b && leafReason(card,b) || 'Nuova verifica',
          (plan.change?.recheck||[]).filter(f=>f!==name).join(', ') || '—']) element('td',text,row);
      }
      compare('Significato della riga',previous,plan,p=>joined(p.grain,label(p.roots.record)));
      for(const [key,field,title,describe] of [
        ['leaves','field','',l=>joined(target(l.target),use(l),reader(l),access(l),leafReason(card,l))],
        ['groups','id','Gruppo ',(g,p)=>conditions(g,p.groups)+' · '+identity(g)+' '+g.reason],
        ['nodes','id','Collegamento ',n=>n.path.map(p=>label(p.propertyIri)+' verso '+label(p.classIri)).join(', ')],
        ['valueMaps','valueMapRef','Tabella di valori ',m=>m.definition.kind==='INDEX_REF'
          ? 'Indice del vocabolario verificato'
          : m.definition.entries.map(e=>e.code+' → '+label(e.concept)).join(', ')]
      ]) {
        const old=new Map(previous[key].map(v=>[v[field],v])), current=new Map(plan[key].map(v=>[v[field],v]));
        let index=0;
        for(const id of new Set([...current.keys(),...old.keys()])) compare(key==='groups' && old.size<2 && current.size<2 ? 'Righe del file' : title?title+(++index):id,
          old.get(id),current.get(id),describe);
      }
    }
    if (card.rowCounts) rowsView(rowBook(card),element('section','',article),{source:'api/'+card.challenge_id+'/rows',counts:card.rowCounts,card});
    element('p',result.status==='PASS'?'Le regole proposte per leggere il file e distinguere le righe hanno superato i controlli.':'La verifica richiede un intervento.',article);
    if(card.onboardingState==='IN_REVIEW') {
      element('p','Se approvi, OUF preparerà il caricamento con queste regole ed esclusioni. I dati saranno consultabili solo dopo i controlli e l’elaborazione.',article);
      element('p','Per correggere una scelta seleziona «Da modificare» e premi «Chiedi modifiche all’agente». Potrai esaminare la nuova proposta.',article);
    }
    detail('Dettagli tecnici',{caricatoDa:card.reviewSnapshot.owner,significatiDaVerificare:[...unknown.keys()],modello:card.rowModel,precedente:previous},article);
  }

  // The date forms a proof can count. The proof of the practice says which ones it did.
  const dateForms={DATE_ISO_V1:'anno-mese-giorno',DATE_DMY_V1:'giorno/mese/anno',DATE_DMY_DASH_V1:'giorno-mese-anno'};
  // A fixed example: the values of the file never reach this page.
  const dateQuestion='In questa colonna nessun giorno supera 12, quindi le date si possono leggere in due modi. '+
    'Con questa proposta 03/04/2026 è il 3 aprile 2026. Se nel file è il 4 marzo, escludi la colonna o chiedi modifiche.';
  function readerProof(card,index) {
    const column=card.readerProofs?.columns[index];
    return column?.ordinal===index ? column : null;
  }
  const countedDates=proof=>proof ? Object.keys(dateForms).filter(reader=>Object.hasOwn(proof,reader)) : [];
  // The owner decides whether a few unreadable cells leave the reader in place: the page only reads its answer.
  const applies=(proof,reader)=>proof?.nonNullCount>0 && Object.hasOwn(proof,reader) &&
    (proof[reader].invalidCount===0 || proof.partial===true && proof[reader].validCount>0);
  const completeDate=proof=>countedDates(proof).find(reader=>applies(proof,reader));
  const doubtfulDates=(proof,reader)=>Object.hasOwn(dateForms,reader) &&
    (proof?.reader===reader && proof.requiresConfirmation===true || completeDate(proof)===reader && proof?.[reader]?.ambiguousCount>0);
  function partialDates(proof) {
    if (completeDate(proof)) return [];
    return countedDates(proof).filter(reader=>proof[reader].validCount).map(reader=>{
      const {validCount,invalidCount}=proof[reader];
      return validCount+(validCount===1?' valore su ':' valori su ')+proof.nonNullCount+
        (validCount===1?' è una data ':' sono date ')+dateForms[reader]+', '+invalidCount+' no';
    });
  }

  // Mostly numbers. Leading zeros and oversized numbers make a code, not a number with mistakes.
  function partialIntegers(rule,proof) {
    const counts=proof?.INTEGER_V1;
    if (!Number.isSafeInteger(counts?.validCount) || !Number.isSafeInteger(counts.invalidCount) || applies(proof,'INTEGER_V1') || counts.validCount*2<=proof.nonNullCount || counts.leadingZeroCount || counts.overLimitCount) return '';
    const {validCount,invalidCount}=counts;
    return validCount+' valori su '+proof.nonNullCount+' sono numeri interi, '+invalidCount+' no. '+
      'Per leggere la colonna come numero intero, '+(!rule || rule.minReadablePerMille===1000 ? 'ogni valore deve essere un numero intero.' :
      'i valori devono essere numeri interi: tutti, oppure almeno il '+String(rule.minReadablePerMille/10).replace('.',',')+'% quando sono almeno '+rule.minValues+'.');
  }

  // Unreadable cells and cells already empty in the file are two different numbers.
  function unreadableCells(proof,reader) {
    if (proof?.partial!==true) return '';
    if (proof.reader===reader && !Number.isSafeInteger(proof.nonNullCount))
      return ' Le celle illeggibili resteranno vuote nel dato. Il file originale resta conservato.';
    if (!applies(proof,reader)) return '';
    const {validCount,invalidCount}=proof[reader], empty=proof.nullCount+proof.blankCount;
    return ' '+validCount+' valori su '+proof.nonNullCount+' sono leggibili. '+
      (invalidCount===1?'1 non lo è: resterà vuoto':invalidCount+' non lo sono: resteranno vuoti')+
      ' nel dato, l’originale resta conservato.'+
      (!empty?'':empty===1?' Un’altra cella è già vuota nel file.':' Altre '+empty+' celle sono già vuote nel file.');
  }
  function dateRule(rule,proof) {
    if (!rule || rule.minReadablePerMille===1000)
      return 'Per leggere la colonna come data, ogni valore deve essere una data valida e nello stesso formato.';
    return 'Per leggere la colonna come data, i valori devono essere date valide nello stesso formato: tutti, oppure almeno il '+
      String(rule.minReadablePerMille/10).replace('.',',')+'% quando sono almeno '+rule.minValues+
      ' e quelli che restano sono illeggibili, non scritti in un altro formato.'+
      (countedDates(proof).some(reader=>proof[reader].ambiguousCount>0)?
        ' Qui inoltre nessun giorno supera 12: con celle illeggibili l’ordine fra giorno e mese non è certo.':'');
  }

  function readerCoverage(card,leaf,parent) {
    const model=card.rowModel;
    const index=model.source.projection.header.indexOf(leaf.field);
    const column=readerProof(card,index);
    if (!column) return;
    if (!Number.isSafeInteger(column.nonNullCount)) {
      const reading=leaf.reader==='INTEGER_V1'?'numero intero':
        Object.hasOwn(dateForms,leaf.reader)?'data '+dateForms[leaf.reader]:'testo';
      element('p','Lettura proposta come '+reading+'. I conteggi di verifica non sono disponibili.',parent);
      if (doubtfulDates(column,leaf.reader))
        element('p',dateQuestion,parent).className='warnings';
      return;
    }
    const n=column.nonNullCount, integer=column.INTEGER_V1, date=completeDate(column), partial=partialDates(column);
    const messages=['CSV testuale', 'Valori significativi '+n, 'Celle vuote '+column.nullCount, 'Celle di soli spazi '+column.blankCount];
    const typed=leaf.reader==='INTEGER_V1' || Object.hasOwn(dateForms,leaf.reader);
    if (!n) messages.push('Nessun valore da verificare');
    else if (leaf.target?.role==='IDENTITY' || model.plan.groups.some(g=>g.key?.includes(leaf.field)))
      messages.push('La chiave conserva il testo originale');
    else if (integer.overLimitCount) messages.push('Interi oltre 256 cifre '+integer.overLimitCount);
    else if (integer.leadingZeroCount) messages.push('Valori che perderebbero gli zeri iniziali '+integer.leadingZeroCount);
    else if (applies(column,'INTEGER_V1') || date) {
      const {validCount,invalidCount}=column[date || 'INTEGER_V1'];
      messages.push((date?'Date '+(date==='DATE_ISO_V1'?'ISO':dateForms[date])+' valide ':'Interi validi ')+validCount+' su '+n);
      if (invalidCount) messages.push('Celle illeggibili '+invalidCount+(typed?': resteranno vuote nel dato, l’originale resta conservato':''));
      if (integer.outsideIntCount) messages.push(integer.outsideIntCount+' oltre i limiti a 32 bit');
      if (typed) {
        const range=model.evidence.find(e=>e.id==='reader-'+index)?.ref;
        messages.push(leaf.reader==='INTEGER_V1'?'Il segno + viene eliminato e −0 diventa 0':'Data di calendario senza fuso');
        if (leaf.target?.propertyIri) messages.push('Proprietà '+leaf.target.propertyIri);
        if (range) messages.push('Intervallo '+range);
        messages.push('Per mantenere il testo chiedi una modifica del piano');
      } else messages.push('Lettura tipizzata non scelta');
    } else if (partial.length) messages.push(...partial);
    else messages.push('Interi non validi '+integer.invalidCount+', date '+
      (Object.hasOwn(column,'DATE_DMY_V1')?'':'ISO ')+'non valide '+n);
    element('p',messages.join(' · '),parent);
    if (doubtfulDates(column,leaf.reader)) element('p',dateQuestion,parent).className='warnings';
  }

  function accessColumns(card,article,flag,reader,target,meaning,label,accessReason) {
    const {plan,source}=card.rowModel, rows=[], notices=new Map();
    const fields=new Map(plan.leaves.map(leaf=>[leaf.field,leaf]));
    const editable=card.columnAccess && canApprove({card});
    article.matchesAccess=()=>rows.every(r=>r.box.checked===r.opened && (!r.opened || !r.verified || r.verified.checked));
    let showLinks;
    const changed=()=>{ showLinks?.(); queueAccess(card,rows); };
    const local=leaf=>card.localKeyEnabled && leaf.target?.role==='LOCAL_KEY';
    const counts={open:0,restricted:0,excluded:0,technical:0};
    for (const leaf of plan.leaves)
      counts[local(leaf)?'technical':leaf.action==='EXCLUDE'?'excluded':leaf.dataAccessLabel==='OPEN'?'open':'restricted']++;
    element('h3','Chi potrà leggere i dati',article);
    element('p','Proprietà aperte alle persone autorizzate '+counts.open+' · Riservate '+counts.restricted+' · Colonne escluse '+counts.excluded+
      (counts.technical?' · Colonne a solo uso locale '+counts.technical:''),article);
    element('p',card.linksChoice ? 'Il file originale resta riservato.' :
      'Il file originale e i collegamenti restano riservati. Aprire una proprietà ne permette la lettura alle persone autorizzate, anche attraverso il chatbot.',article);
    element('p','Tipo di file nel catalogo · '+label(plan.roots.dataset),article);
    termIdentifier(card,plan.roots.dataset,article);
    if (editable) {
      element('p','Le modifiche vengono verificate automaticamente. Solo la conferma finale autorizza il caricamento.',article);
      const warning=element('section','',article);
      warning.className='warnings';
      element('p','Gli avvisi sono indicativi. Anche senza avvisi il file può contenere dati personali o sensibili. In quel caso fermati e usa un file idoneo o il percorso dedicato.',warning);
    }
    source.projection.header.forEach((field,ordinal)=>{
      const leaf=fields.get(field), excluded=leaf.action==='EXCLUDE', opened=leaf.dataAccessLabel==='OPEN';
      const box=element('section','',article);
      box.className='csv-column';
      const row=element('div','',box);
      valuesView(card,ordinal,field,element('div','',box),box);
      element('h4',field,row);
      columnAudience(row);
      meaning(leaf.target,row,['ouf.codelist.rule.v2','ouf.codelist.rule.v3'].includes(leaf.codelist?.contract));
      if (local(leaf)) {
        element('p','Solo per distinguere le righe nel file corrente. Il valore originale rimane nel file riservato.',row);
        readerCoverage(card,leaf,row);
        element('p',leaf.reason,row);
        if (Object.hasOwn(card.personalWarnings,field)) element('p',card.personalWarnings[field],row).className='warnings';
        flag('FIELD',field,row);
        return;
      }
      const property=termFor(card,leaf.target?.propertyIri);
      const details=termDetails(property);
      if (details) element('p',details,row);
      const description=property?.descriptionIt;
      if (description) element('p',description,row);
      if (card.localKeyEnabled && leaf.target?.role==='IDENTITY') {
        element('p','Il codice distingue le righe e viene conservato anche come dato.',row);
        if (editable && card.termVerification==='COMPLETE' && property && leaf.verdict==='FIT' && card.rowModel.result.status==='PASS') {
          element('p','Puoi chiedere di usarlo solo per distinguere le righe. Se lo conservi come dato, puoi scegliere chi lo legge.',row);
          const change=element('button','Usa solo per distinguere le righe',row);
          change.type='button';
          change.onclick=()=>{
            const item=cards.get(card.challenge_id);
            const note=item?.flags.find(f=>f.section==='FIELD' && f.target===field);
            if (!note || busy || item.editing || item.card!==card) return;
            if (note.box.checked && note.comment.value.startsWith('Usa solo come chiave locale.')) return;
            if (note.comment.value.length>470) {
              status('Abbrevia il commento prima di chiedere il solo uso locale.',true);
              return;
            }
            note.box.checked=true;
            note.comment.hidden=false;
            note.comment.value='Usa solo come chiave locale. '+note.comment.value;
            controls();
            status('Premi «Chiedi modifiche all’agente» per richiedere un nuovo piano e una nuova verifica.');
          };
        }
      }
      const use=({IDENTITY:'Distingue le righe del file',METADATA:'Descrive il file',
        PROPERTY:leaf.target?.node==='record'?'Descrive la riga':'Descrive un oggetto collegato'})[leaf.target?.role];
      element('p',excluded?'Esclusa. Il valore non verrà acquisito né pubblicato.':(use || 'Proprietà')+' · '+reader(leaf),row);
      readerCoverage(card,leaf,row);
      if (leaf.verdict!=='FIT' && !excluded) element('p','Corrispondenza da verificare.',row);
      if (leaf.dependsOn.length) element('p','Dipende da '+leaf.dependsOn.join(', ')+'. Per renderla pubblica apri anche queste colonne.',row);
      if (!excluded && card.vocabularyUnverified && leaf.reader==='IDENTITY') element('p','I valori non sono stati confrontati con un elenco di termini riconosciuti.',row);
      element('p',leafReason(card,leaf),row);
      for (const choice of leaf.alternatives) element('p','Alternativa · '+[target(choice.target),choice.fact].filter(Boolean).join(' · '),row);
      element('p',excluded?'Nessun accesso. '+accessReason(leaf):
        (opened?'Aperta alle persone autorizzate, anche attraverso il chatbot. ':
        'Riservata. Solo chi lavora in ouf e ha il permesso potrà leggerla. ')+accessReason(leaf),row);
      if (!card.linksChoice && opened && leaf.target?.role==='IDENTITY') element('p','Il collegamento interno tra le righe resta protetto.',row);
      const reason=Object.hasOwn(card.personalWarnings,field) && card.personalWarnings[field];
      if (reason) element('p',reason,row).className='warnings';
      if (editable && !excluded && leaf.target?.propertyIri) {
        const verified=reason?csvCheck(row,'Ho verificato: non contiene dati personali',field,opened):null;
        const box=csvCheck(row,'Apri alle persone autorizzate, anche attraverso il chatbot',field,opened);
        box.id='csv-open-'+ordinal;
        notices.set(field,outsideNotice(row));
        rows.push({ordinal,field,box,verified,opened});
        if (verified) {
          const help=element('p','Per aprire questa colonna, seleziona prima «Ho verificato».',row);
          help.id='csv-help-'+ordinal;
          box.setAttribute('aria-describedby',help.id);
          help.hidden=verified.checked;
          box.disabled=!verified.checked;
          verified.onchange=()=>{
            help.hidden=verified.checked;
            box.disabled=!verified.checked;
            if (box.disabled && box.checked) { box.checked=false; changed(); }
          };
        }
        box.onchange=changed;
      }
      flag('FIELD',field,row);
    });
    showLinks=linksView(card,article,()=>plan.leaves.filter(l=>l.action==='INCLUDE').map(leaf=>{
      const row=rows.find(r=>r.field===leaf.field);
      return linkLeaf(leaf,row ? row.box.checked : leaf.dataAccessLabel==='OPEN',!!row);
    }),plan.nodes,left=>{ for (const [field,notice] of notices) showOutside(notice,left.get(field)); });
  }
  function csvCheck(parent,text,field,checked) {
    const label=element('label','',parent), box=element('input','',label);
    box.type='checkbox'; box.checked=checked;
    box.setAttribute('aria-label',text+' · '+field);
    element('span',text,label);
    return box;
  }
  // The values of the file, for the person who loaded it. They stay in the memory of this page: never in its storage.
  const valueBooks=new Map();
  function valueBook(card) {
    // The practice keeps its file: a card drawn again after a choice finds the values where they were.
    const key=card.onboarding_version_id || card.challenge_id;
    if (!valueBooks.has(key)) valueBooks.set(key,{columns:new Map(),index:new Map(),views:new Map(),wanted:new Set(),attempts:0});
    return valueBooks.get(key);
  }
  const number=n=>n.toLocaleString('it-IT');
  // Characters that would act on the page are shown as signs. The value is always written as text.
  const visibleText=text=>text.replace(/\r\n|[\p{Cc}\p{Zl}\p{Zp}]|(?![\u200c\u200d])\p{Cf}/gu,sign=>sign==='\t'?'⇥':
    /[\r\n]/.test(sign)?'↵':'⟨U+'+sign.codePointAt(0).toString(16).toUpperCase().padStart(4,'0')+'⟩');
  function valuesView(card,ordinal,field,parent,box) {
    const book=valueBook(card);
    parent.className='csv-values';
    parent.setAttribute('role','group');
    parent.setAttribute('aria-label','Valori di '+field+' nel file');
    element('p','Valori nel file',parent).className='csv-values-title';
    // Silent until the person asks for another value: many columns are filled together.
    const live=element('div','',parent);
    live.setAttribute('aria-live','off');
    live.setAttribute('aria-atomic','true');
    const value=element('bdi','',live), place=element('p','',live), note=element('p','',live);
    value.className='csv-value';
    const steps=element('div','',parent);
    const button=(sign,name,id,delta)=>{
      const b=element('button',sign,steps);
      b.type='button'; b.className='secondary'; b.id=id+ordinal;
      b.setAttribute('aria-label',name+' di '+field);
      b.onclick=()=>{
        const column=book.columns.get(ordinal), next=(book.index.get(ordinal) || 0)+delta;
        live.setAttribute('aria-live','polite');
        if (!column) return wantValues(card,ordinal,true);
        if (next<0 || next>=column.values.length) return;
        book.index.set(ordinal,next);
        view.show();
      };
      return b;
    };
    const less=button('−','Valore precedente','value-before-',-1), more=button('+','Valore successivo','value-after-',1);
    const view={show() {
      const column=book.columns.get(ordinal), at=book.index.get(ordinal) || 0;
      const [text,rows,length]=column?.values[at] || [];
      // The button that is off keeps the focus: the keyboard stays where it was.
      less.setAttribute('aria-disabled',String(!column || at===0));
      more.setAttribute('aria-disabled',String(column ? at+1>=column.values.length : !!book.message && !book.again));
      value.textContent=text===undefined ? '' : (text.trim() ? visibleText(text) : '(solo spazi)')+(length ? '…' : '');
      value.hidden=text===undefined;
      const empty=column?.empty ? 'Celle vuote: '+number(column.empty)+'.' : '';
      place.textContent=!column ? book.message || (book.reading ? 'Leggo i valori…' : 'Premi + per vedere i valori.') :
        text===undefined ? 'In questa colonna tutte le celle sono vuote.' :
        'Valore '+(at+1)+' di '+number(column.distinct)+' · in '+(rows===1?'1 riga':number(rows)+' righe');
      note.textContent=[length && 'Valore accorciato: ha '+number(length)+' caratteri.',
        column && column.distinct>column.values.length && 'Qui puoi scorrere solo i primi '+column.values.length+' valori diversi.',
        text!==undefined && empty].filter(Boolean).join(' ');
      note.hidden=!note.textContent;
    }};
    book.views.set(ordinal,view);
    view.show();
    // Only what is near the screen is asked for. Without this aid of the browser, the person asks with +.
    if (typeof IntersectionObserver==='function' && !book.columns.has(ordinal)) {
      const near=new IntersectionObserver(seen=>{
        if (!seen.some(entry=>entry.isIntersecting)) return;
        near.disconnect();
        if (book.views.get(ordinal)===view) wantValues(card,ordinal);
      },{rootMargin:'400px'});
      near.observe(box);
    }
  }
  const showValues=book=>{ for (const view of book.views.values()) view.show(); };
  function wantValues(card,ordinal,asked) {
    const book=valueBook(card);
    if (book.columns.has(ordinal)) return;
    book.wanted.add(ordinal);
    if (asked && book.again) {
      clearTimeout(book.timer);
      Object.assign(book,{message:'',again:false,timer:null,attempts:0});
    }
    // A new card is a new occasion after a change of the previous one.
    if (book.stale && book.stale!==card.challenge_id) Object.assign(book,{message:'',stale:null});
    if (!book.message && !book.reading) readValues(card,book);
  }
  async function readValues(card,book) {
    const view=ThsSession.epoch;
    const from=Math.min(...book.wanted);
    const current=[...cards.values()].find(item=>item.card.csvPractice && valueBook(item.card)===book)?.card || card;
    book.reading=true;
    showValues(book);
    let response, data;
    try {
      response=await (ThsSession.read || ThsSession.fetch)(`api/${encodeURIComponent(current.challenge_id)}/values?from=${from}`,
        {credentials:'same-origin',cache:'no-store',redirect:'error',headers:{Accept:'application/json'},onPause(){
          book.message='I valori per ora non si possono leggere. Riprovo da solo.';
          showValues(book);
        }});
      data=await response.json();
    } catch { /* A lost reply is only a delay. */ }
    if (view!==ThsSession.epoch) return;
    book.reading=false;
    const status=response?.status;
    if (response?.ok && data?.columns?.some(column=>column.ordinal===from)) {
      for (const column of data.columns) {
        book.columns.set(column.ordinal,column);
        book.wanted.delete(column.ordinal);
      }
      book.message='';
      book.attempts=0;
      showValues(book);
      if (book.wanted.size) return readValues(card,book);
      return;
    }
    if ([401,404].includes(status)) book.columns.clear(); // Whoever is reading now has not been recognised.
    const checking=status===412 && data?.state==='VERIFYING';
    if (checking || response && !response.ok && !meaningTemporary(response)) {
      if (!checking) {
        book.again=false;
        book.stale=status===412 ? current.challenge_id : null;
        book.message=({401:'Accedi di nuovo per vedere i valori.',404:'Non puoi vedere i valori di questa scheda.',
          409:'Il file nel deposito non è più quello della pratica: i valori non si possono mostrare.',
          410:'Il file non è più nel deposito: i valori non si possono mostrare. La scheda resta valida.',
          412:'La scheda è cambiata. Aggiorna lo stato per rivedere i valori.'})[status] || 'Non riesco a mostrare i valori. Premi + per riprovare.';
        return showValues(book);
      }
    }
    // The wait is for the values only: the choices and the decision go on.
    book.again=true;
    book.attempts++;
    const retry=Number(response?.headers?.get('Retry-After')) || 0;
    const delay=Math.max(retry,Math.min(900,[5,15,60,300,900][Math.min(4,book.attempts-1)]*(1+Math.random()*.2)));
    book.message=checking ? 'I valori tornano al termine del controllo.' : 'I valori per ora non si possono leggere. Riprovo da solo.';
    book.timer=setTimeout(()=>{
      Object.assign(book,{message:'',again:false,timer:null});
      readValues(card,book);
    },delay*1000);
    showValues(book);
  }

  // The rows of the file: which ones enter, which ones stay out and why. RowCsvRows decides: here the person reads and answers.
  // What the person has chosen and not yet sent stays in the memory of this page, beside the last answer of the server.
  const rowBooks=new Map();
  function rowBook(card) {
    const key=card.onboarding_version_id || card.challenge_id;
    if (!rowBooks.has(key)) rowBooks.set(key,{attempts:0,local:null});
    return rowBooks.get(key);
  }
  const keyOf=columns=>JSON.stringify(columns);
  function savedRows({choices}) {
    const notRecords=new Set();
    for (const [first,last] of choices.notRecords) for (let i=first;i<=last;i++) notRecords.add(i);
    return {notRecords,guaranteed:new Set(choices.guaranteed.map(keyOf))};
  }
  const sameSet=(a,b)=>a.size===b.size && [...a].every(value=>b.has(value));
  const sameRows=(a,b)=>sameSet(a.notRecords,b.notRecords) && sameSet(a.guaranteed,b.guaranteed);
  const pendingRows=book=>!!book.local && (!!book.changed?.size || !(book.data && sameRows(book.local,savedRows(book.data))));
  // Another window may have saved other choices in the meantime: the changes made here go on top of those.
  function moveRows(book) {
    const saved=savedRows(book.data), local=book.local, base=book.sent && sameRows(saved,book.sent) ? book.sent : book.base;
    const move=(mine,from,now)=>new Set([...now].filter(value=>mine.has(value) || !from.has(value)).concat([...mine].filter(value=>!from.has(value))));
    book.sent=null;
    if (!local) return;
    // A key that the plan no longer has would make the server refuse every other choice.
    const keys=new Set([...saved.guaranteed,...book.data.questions.map(question=>keyOf(question.key))]);
    const next={notRecords:move(local.notRecords,base.notRecords,saved.notRecords),
      guaranteed:new Set([...move(local.guaranteed,base.guaranteed,saved.guaranteed)].filter(key=>keys.has(key)))};
    // An explicit No also counts when the original question was unanswered.
    if (book.changed) {
      const available=new Map(book.data.questions.map(q=>[keyOf(q.key),q]));
      for (const key of book.changed) {
        const question=available.get(key);
        // A lost response can hide an accepted answer. Version zero still means unanswered.
        if (!question || question.version>0 && question.guaranteed===local.guaranteed.has(key)) book.changed.delete(key);
        else if (local.guaranteed.has(key)) next.guaranteed.add(key);
        else next.guaranteed.delete(key);
      }
    }
    book.base=saved;
    book.local=!book.changed?.size && sameRows(next,saved) ? null : next;
  }
  // Before the approval, never among the details: a file without a code cannot follow a row that changes.
  function rowNumbers(card,parent) {
    const facts=card.rowCounts?.rowNumbers;
    if (!facts) return;
    const {nearest,equalRows,equalGroups}=facts, rows=card.rowCounts.rows;
    const box=element('section','',parent);
    box.className='warnings';
    box.setAttribute('aria-label','Elenco senza un codice');
    const say=(strong,text)=>{ const line=element('p','',box); element('strong',strong,line); element('span',' '+text,line); };
    say('Questo elenco non ha un codice.','ouf numera le righe. Il numero serve solo a ouf: non è un codice e non si vede nei dati pubblicati.');
    if (nearest) {
      const name='«'+visibleText(nearest.column)+'»';
      element('p',nearest.distinct===rows ? name+' è diversa in ogni riga. È un codice della fonte? Se lo è, chiedi modifiche.' :
        'La colonna più vicina a un codice è '+name+': ha '+number(nearest.distinct)+' valori diversi su '+rowCount(rows)+
        '. Se è un codice assegnato dalla fonte, chiedi modifiche.',box);
    }
    if (equalRows) element('p','Nelle colonne caricate '+rowCount(equalRows)+' sono uguali fra loro'+
      (equalGroups>1?', in '+number(equalGroups)+' gruppi':'')+'. Entrano tutte.',box);
    say('Se in futuro correggi una riga, per ouf sarà una riga nuova.','Quella vecchia non si vedrà più e i link verso di lei non funzioneranno. Per evitarlo serve una colonna con un codice.');
  }
  const rowCount=n=>n===1?'1 riga':number(n)+' righe';
  // Every row of the file is in one of these numbers.
  function rowSentence({rows,entered,held,excluded,codes}) {
    const copies=codes['!IDENTICAL_COPY'] || 0, removed=codes['!NOT_A_RECORD'] || 0;
    return rowCount(rows)+': '+[number(entered)+(entered===1?' entra':' entrano'),number(held)+' in quarantena',
      number(copies)+(copies===1?' copia identica':' copie identiche'),
      number(removed)+(removed===1?' che hai indicato come non dato':' che hai indicato come non dati'),
      number(excluded)+(excluded===1?' esclusa da regola':' escluse da regola')].join(', ')+'.';
  }
  function rowCells({cells,width},parent) {
    const text=cells.map(cell=>cell.trim() ? visibleText(cell) : '(vuota)').join(' | ');
    const more=width-cells.length;
    element('bdi',text+(more>0 ? ' | … e '+(more===1?'un’altra cella':'altre '+more+' celle') : ''),parent).className='csv-row-cells';
  }
  // source: where the rows are read. card: only when there is one, and with it the choices.
  // answer: without a card, sends what the person says about the keys.
  function rowsView(book,section,{source,counts,card,answer}) {
    section.className='csv-rows';
    const title=element('h3','Quali righe entrano?',section);
    title.id='rows-title';
    title.tabIndex=-1;
    section.setAttribute('aria-labelledby',title.id);
    const total=element('p','',section), links=element('div','',section), body=element('div','',section), note=element('p','',section);
    total.className='csv-rows-total';
    note.setAttribute('role','status');
    const view=book.view={source,show,answer};
    book.data=null;
    book.message='';
    clearTimeout(book.timer);
    function showTotal(counts) {
      if (!counts) return;
      total.textContent=rowSentence(counts);
      links.replaceChildren();
      const relations=counts.relations;
      if (!relations?.held) return;
      const {held,total:attempted,groups}=relations;
      element('p',(held===1?'Resta in quarantena 1 collegamento':'Restano in quarantena '+number(held)+' collegamenti')+
        ' su '+number(attempted)+'. '+
        (held===attempted ? 'Nessun collegamento tra le righe può essere pubblicato. Le righe entrano comunque.' :
          'Le righe di partenza entrano comunque.'),links);
      for (const group of groups) {
        const box=element('details','',links);
        box.open=true;
        element('summary','In quarantena · '+group.text+' · '+number(group.count)+
          (group.count===1?' collegamento':' collegamenti'),box);
        const privacy=group.count===1?'Il collegamento resta privato. ':'I collegamenti restano privati. ';
        element('p',privacy+(group.code==='MULTIPLE_MATCHES'
          ? 'Verifica le righe con lo stesso codice.'
          : 'Verifica il codice e la presenza della riga nel file.'),box);
      }
    }
    showTotal(counts);
    function show() {
      note.textContent=book.message || (book.data ? '' : 'Leggo le righe del file…');
      note.hidden=!note.textContent;
      if (book.again && !view.retry) {
        view.retry=element('button','Riprova',section);
        view.retry.type='button';
        view.retry.className='secondary';
        view.retry.onclick=()=>{ view.retry.remove(); view.retry=null; Object.assign(book,{again:false,message:'',attempts:0}); show(); readRows(book,view); };
      }
      if (book.data && !view.drawn) {
        view.drawn=true;
        showTotal(book.data);
        drawRows(book,view,body,card);
      }
    }
    show();
    return readRows(book,view);
  }
  const rowProblems={401:'Accedi di nuovo per vedere le righe.',404:'Non puoi vedere le righe di questa scheda.',
    409:'Il file nel deposito non è più quello della pratica: le righe non si possono mostrare.',
    410:'Il file non è più nel deposito: le righe non si possono mostrare.',
    412:'La scheda è cambiata. Aggiorna lo stato per rivedere le righe.'};
  // One reading of the owner. Waits are for these data only: the rest of the page goes on.
  async function askRows(path,onPause) {
    let response, data;
    try {
      response=await (ThsSession.read || ThsSession.fetch)(path,{onPause,credentials:'same-origin',cache:'no-store',redirect:'error',headers:{Accept:'application/json, text/csv'}});
      data=response.ok && path.endsWith('/list') ? await response.blob() : await response.json();
    } catch { /* A lost reply is only a delay. */ }
    const code=response?.status;
    if (response?.ok && data) return {data};
    const checking=code===412 && data?.state==='VERIFYING';
    const wait=checking || !response || response.ok || meaningTemporary(response);
    return {wait,checking,after:Number(response?.headers?.get('Retry-After')) || 0,replacement:data?.replacementChallengeId,
      message:rowProblems[code] || 'Non riesco a leggere le righe del file.',again:false};
  }
  async function readRows(book,view) {
    const answer=await askRows(view.source,()=>{
      if (book.view!==view) return;
      book.message='Le righe per ora non si possono leggere. Riprovo da solo.';
      view.show();
    });
    if (book.view!==view) return; // Another card has taken the place of this one.
    if (answer.data) {
      Object.assign(book,{data:answer.data,message:'',again:false,attempts:0});
      moveRows(book);
      view.show();
      if (!view.answer) controls();
      return;
    }
    if (view.moved?.(answer)) return;
    if (!answer.wait) {
      if (view.answer) ThsSession.turn?.('unknown');
      Object.assign(book,{message:answer.wait?'Per ora non riesco a leggere le righe del file.':answer.message,again:answer.wait || answer.again});
      return view.show();
    }
    book.attempts++;
    book.message=answer.checking ? 'Le righe tornano al termine del controllo.' : 'Le righe per ora non si possono leggere. Riprovo da solo.';
    const delay=Math.max(answer.after,Math.min(900,[5,15,60,300,900][Math.min(4,book.attempts-1)]*(1+Math.random()*.2)));
    book.timer=setTimeout(()=>readRows(book,view),delay*1000);
    view.show();
  }
  function drawRows(book,view,body,card) {
    const data=book.data, saved=savedRows(data), boxes=new Map(), groups=[];
    const editable=!!card && data.editable===true && canApprove({card,editing:false});
    const asking=!!view.answer && data.answerable===true;
    const chosen=()=>book.local || saved;
    const outside=data.rows-data.entered, quoted=name=>'«'+visibleText(name)+'»';
    let bar;
    view.sync=sync;
    function edit(change) {
      if (card && cards.get(card.challenge_id)?.closing) return;
      const now=chosen();
      const next={notRecords:new Set(now.notRecords),guaranteed:new Set(now.guaranteed)};
      change(next);
      book.local=next;
      book.base=saved;
      sync();
      if (!asking) controls();
    }
    function sync() {
      const {notRecords,guaranteed}=chosen();
      for (const [row,list] of boxes) for (const box of list) box.checked=notRecords.has(row);
      for (const {box,ranges,count} of groups) {
        let n=0;
        for (const [first,last] of ranges) for (let i=first;i<=last;i++) if (notRecords.has(i)) n++;
        box.checked=n===count;
        box.indeterminate=n>0 && n<count;
      }
      for (const question of data.questions) if (question.yes) {
        const key=keyOf(question.key);
        question.yes.checked=guaranteed.has(key);
        if (asking) {
          question.no.checked=!question.yes.checked && (question.version>0 || book.changed.has(key));
          question.yes.disabled=question.no.disabled=!!book.sending;
        }
      }
      if (!bar) return;
      const waiting=pendingRows(book), item=card && cards.get(card.challenge_id);
      const busyElsewhere=waiting && !!item?.editing && !item.job?.rows;
      bar.text.textContent=asking ? waiting ? 'Registra la risposta, poi torna alla chat.' : 'La risposta è quella già contata qui sopra.' : busyElsewhere ? 'Controllo in corso. Potrai applicare le scelte sulle righe quando finisce.' : waiting ? 'Hai cambiato le scelte sulle righe. Applicale per ricontare le righe e ricontrollare i valori: l’approvazione si riattiva dopo.' :
        'Le scelte sulle righe sono quelle già contate qui sopra.';
      bar.box.className=waiting ? 'warnings csv-rows-bar' : 'csv-rows-bar';
      ThsSession.limit(bar.apply,!waiting || busyElsewhere || !!book.sending);
      bar.undo.disabled=!waiting || !!book.sending;
    }
    function rowItem(item,list,why=true) {
      const line=element('li','',list), name='Riga '+number(item.line);
      if (editable && item.removable) {
        const label=element('label','',line), box=element('input','',label);
        box.type='checkbox';
        box.autocomplete='off';
        box.id='row-'+(boxes.get(item.row)?.length || 0)+'-'+item.row;
        box.setAttribute('aria-label',name+': non è un dato');
        element('span','Non è un dato',label);
        box.onchange=()=>edit(next=>{ if (box.checked) next.notRecords.add(item.row); else next.notRecords.delete(item.row); });
        boxes.set(item.row,[...boxes.get(item.row) || [],box]);
      }
      element('strong',name,line);
      if (why && item.reason) element('span',' · '+item.reason+'. ',line);
      else element('span',' ',line);
      rowCells(item,line);
    }
    function rowList(items,parent,why) {
      const list=element('ul','',parent);
      for (const item of items) rowItem(item,list,why);
      return list;
    }
    if (outside) element('p',!data.entered ? 'Finché il file e le regole restano così, non entra nessuna riga.' : data.held ? 'Le righe in quarantena restano ferme finché non sono corrette. Le altre entrano lo stesso.' :
      'Le righe che non entrano sono elencate qui sotto con il motivo.',body);
    for (const {key,column,rows} of data.spread) element('p','Le righe si distinguono con '+key.map(quoted).join(' e ')+
      ' insieme. Con la sola colonna '+quoted(column)+', '+(rows?rowCount(rows)+' avrebbero lo stesso valore di altre.':'nessuna riga avrebbe lo stesso valore di un’altra.'),body);
    for (const [i,question] of data.questions.entries()) {
      const names=question.key.map(quoted).join(' e ');
      if (!editable && !asking) {
        if (question.guaranteed) element('p','Hai indicato che '+names+(question.key.length===1?' è assegnato':' insieme sono assegnati')+
          ' dalla fonte: di ogni gruppo di righe uguali ne entra una.',body);
        continue;
      }
      const group=element('fieldset','',body);
      const lines=question.examples[0], last=lines.length>1 ? lines.slice(0,-1).map(number).join(', ')+' e '+number(lines.at(-1)) : number(lines[0]);
      element('legend',(question.sets===1 ? 'Le righe '+last+' sono uguali.' :
        rowCount(question.rows)+' sono copie di altre: per esempio le righe '+last+' sono uguali.')+' '+names+
        (question.key.length===1 ? ' è assegnato' : ' insieme sono assegnati')+' dalla fonte, uno diverso per ogni cosa?',group);
      const answer=(id,text,yes)=>{
        const label=element('label','',group), input=element('input','',label);
        input.type='radio'; input.name='rows-key-'+i; input.id=id+i; input.autocomplete='off';
        element('span',text,label);
        input.onchange=()=>{ if (input.checked && !book.sending) edit(next=>{
          const key=keyOf(question.key);
          if (asking) {
            if (yes===question.guaranteed && (yes || question.version>0)) book.changed.delete(key);
            else book.changed.add(key);
          }
          if (yes) next.guaranteed.add(key); else next.guaranteed.delete(key);
        }); };
        return input;
      };
      question.yes=answer('row-yes-','Sì: ne entra una per ogni gruppo di righe uguali.',true);
      question.no=answer('row-no-','No, oppure non lo so: restano ferme tutte.',false);
      element('p',asking ? 'Se non rispondi restano ferme tutte.' : 'Se non rispondi puoi approvare lo stesso: restano ferme tutte.',group);
    }
    const addBar=(label,apply)=>{
      const box=element('div','',body);
      bar={box,text:element('p','',box),apply:element('button',label,box),undo:element('button','Annulla le modifiche',box)};
      for (const button of [bar.apply,bar.undo]) button.type='button';
      bar.apply.id='row-apply'; bar.undo.id='row-undo'; bar.undo.className='secondary';
      bar.apply.onclick=apply;
      bar.undo.onclick=()=>{ book.local=null; book.changed?.clear(); for (const {no} of data.questions) no.checked=false; sync(); if (!asking) controls(); $('rows-title')?.focus(); };
    };
    if (asking) addBar('Registra la risposta',()=>view.answer(bar.apply));
    for (const [i,group] of data.groups.entries()) {
      const box=element('details','',body);
      box.open=group.held;
      element('summary',(group.held?'In quarantena · ':'')+group.text+' · '+rowCount(group.count),box);
      if (editable && group.removable && group.count>1) {
        const label=element('label','',box), all=element('input','',label);
        all.type='checkbox'; all.id='row-all-'+i; all.autocomplete='off';
        element('span','Nessuna di queste '+rowCount(group.count)+' è un dato',label);
        all.onchange=()=>edit(next=>{
          for (const [first,last] of group.ranges) for (let row=first;row<=last;row++) if (all.checked) next.notRecords.add(row); else next.notRecords.delete(row);
        });
        groups.push({box:all,ranges:group.ranges,count:group.count});
      }
      rowList(group.shown,box);
      if (group.count>group.shown.length) element('p','Qui vedi le prime '+group.shown.length+'. Le altre sono nell’elenco da scaricare.',box);
    }
    const {first,last}=data.entering;
    if (first.length) {
      const box=element('details','',body);
      box.open=editable;
      element('summary',last.length ? 'Controlla le prime e le ultime righe che entrano' : 'Controlla le righe che entrano',box);
      if (editable) element('p','Un titolo, una nota o un totale non sono dati: se ne trovi, indicali.',box);
      rowList(first,box,false);
      if (last.length) {
        if (data.entered>first.length+last.length) element('p','… '+(data.entered-first.length-last.length===1?'un’altra riga':'altre '+rowCount(data.entered-first.length-last.length))+' …',box);
        rowList(last,box,false);
      }
    }
    if (editable) {
      const search=element('div','',body), label=element('label','Cerca una riga per numero',search);
      search.className='csv-rows-search';
      const input=element('input','',label), go=element('button','Mostra la riga',search);
      input.type='text'; input.inputMode='numeric'; input.id='row-number'; input.autocomplete='off'; input.maxLength=9;
      go.type='button'; go.className='secondary'; go.id='row-find';
      element('p','È il numero che vedi aprendo il file in un foglio di calcolo: la riga 1 è l’intestazione.',search);
      const result=element('p','',search), found=element('ul','',search);
      result.setAttribute('role','status');
      const find=async()=>{
        const value=input.value.trim().replace(/\./g,'');
        if (!/^[1-9][0-9]{0,8}$/.test(value)) { result.textContent='Scrivi il numero di una riga.'; return; }
        go.disabled=true;
        result.textContent='Cerco la riga…';
        const answer=await askRows(view.source+'?line='+value,()=>{
          result.textContent='Ricerca in pausa. Riprovo da solo.';
        });
        go.disabled=false;
        if (book.view!==view) return;
        const item=answer.data?.item;
        result.textContent=item ? (item.reason ? '' : 'Questa riga entra.') : answer.data ? 'Nel file non c’è una riga di dati con questo numero.' :
          answer.wait ? 'Per ora non riesco a leggere la riga. Riprova fra poco.' : answer.message;
        if (!item) return;
        if (![...boxes.get(item.row) || []].some(box=>found.contains(box))) rowItem(item,found);
        sync();
      };
      go.onclick=find;
      input.onkeydown=event=>{ if (event.key==='Enter') { event.preventDefault(); if (!go.disabled) find(); } };
      addBar('Applica le scelte sulle righe',()=>applyRows(card,book));
    }
    if (outside) {
      const box=element('div','',body), button=element('button','Scarica l’elenco delle righe che non entrano',box), told=element('p','',box);
      button.type='button'; button.className='secondary'; button.id='row-list';
      element('p','Il file contiene per ogni riga il numero, il motivo e le celle originali. Conservalo come il file di partenza.',box).className='note';
      told.setAttribute('role','status');
      button.onclick=async()=>{
        button.disabled=true;
        told.textContent='Preparo l’elenco…';
        const answer=await askRows(view.source+'/list',()=>{
          told.textContent='Scaricamento in pausa. Riprovo da solo.';
        });
        if (book.view!==view) return;
        button.disabled=false;
        told.textContent=answer.data ? 'Elenco scaricato.' : answer.wait ? 'Per ora non riesco a preparare l’elenco. Riprova fra poco.' : answer.message;
        if (!answer.data) return;
        const link=document.createElement('a'), url=URL.createObjectURL(answer.data);
        link.href=url; link.download='righe-non-caricate.csv';
        link.click();
        setTimeout(()=>URL.revokeObjectURL(url),60000);
      };
    }
    sync();
  }
  // The same journal of the choices on the columns: one command at a time, and the same bytes until its answer is known.
  function applyRows(card,book) {
    const item=cards.get(card.challenge_id);
    /* discovery */ if (item?.article.meanings?.discovery?.locked()) return;
    if (!item || item.card!==card || busy || !canApprove(item) || !pendingRows(book)) return;
    const job=meaningJob(item);
    // The new card starts from what the server has saved: what this page shows comes back on it.
    for (const row of item.article.meanings.rows) if (decided(row.choice)) rememberMeaning(job,row);
    job.rows=true;
    if (card.meaningReview.sameFile || card.listVersion?.mode==='REPLACE') item.closing=true;
    book.sent=book.local;
    job.body=JSON.stringify({configurationHash:card.configuration_hash,expectedVersion:card.lockVersion,commandKey:crypto.randomUUID(),
      notRecords:[...book.local.notRecords].sort((a,b)=>a-b),guaranteed:[...book.local.guaranteed].sort().map(key=>JSON.parse(key))});
    // Disabling the submit button drops keyboard focus before the replacement card arrives.
    if (document.activeElement?.id==='row-apply') $('rows-title')?.focus({preventScroll:true});
    meaningStatus(item,'Sto ricontando le righe.');
    scheduleMeaning(item,job,Date.now());
  }
  const rowRefusals={CSV_ALL_ROWS_QUARANTINED:'Con queste scelte non entrerebbe nessuna riga. Cambiale e riprova.',
    CSV_ROW_CHOICE_INVALID:'Una delle scelte sulle righe non è possibile. Controllale e riprova.'};
  function settledRows(card,command) {
    const book=rowBook(card), sent={notRecords:new Set(command.notRecords),guaranteed:new Set(command.guaranteed.map(keyOf))};
    if (book.local && sameRows(book.local,sent)) book.local=null;
  }

  // The link of the refusal in the chat: no row can enter, so there is no card to approve yet.
  function refusedRows(id) {
    $('title').textContent='Nessuna riga può entrare';
    $('intro').textContent='In questa tabella nessuna riga può essere caricata. Qui trovi il motivo di ognuna. Non devi approvare nulla.';
    $('actions').hidden=$('refresh').hidden=true;
    document.querySelector('.note').hidden=true;
    status('Correggi il file e caricalo di nuovo. Se invece il file è giusto, torna alla chat e chiedi di rivedere che cosa distingue una riga dall’altra.');
    const article=element('article','',$('cards'));
    article.className='card';
    const name=element('h2','Righe del file',article), section=element('section','',article), book={attempts:0,local:null,changed:new Set()};
    const source='api/practices/'+id+'/rows';
    function mount() {
      if (book.sending) return;
      ThsSession.turn?.('reading');
      section.replaceChildren();
      const ready=rowsView(book,section,{source,answer:send});
      const show=book.view.show;
      book.view.show=()=>{
        if (book.data) {
          told(book.data);
          if (book.conflict) status(book.changed.size ?
            'Le risposte sono cambiate in un’altra finestra. Ho ricaricato i conteggi e conservato le tue scelte non inviate. Controllale e registrale.' :
            'La proposta è cambiata. Ho ricaricato le domande disponibili.',true);
          else if (book.request && book.changed.size && book.data.answerable)
            status('Ho riletto le righe. Controlla la scelta. Premi di nuovo «Registra la risposta» per confermarla.',true);
          book.conflict=false;
        }
        show();
      };
      book.view.moved=moved;
      return ready;
    }
    function told({fileName,entered,answerable}) {
      name.textContent=meaningText(fileName) || 'Righe del file';
      if (entered) {
        $('title').textContent='Una parte delle righe può entrare';
        $('intro').textContent='Hai risposto alla domanda sulle righe uguali. Il caricamento non è iniziato.';
        if (answerable) ThsSession.turn?.('choices','Puoi correggere le risposte oppure tornare in chat e chiedere di continuare.',()=>document.querySelector('[id^=row-yes-]'));
        else ThsSession.turn?.('uploaded');
        status('Torna alla chat e chiedi di continuare. Prima del caricamento vedrai la scheda da approvare.');
      } else {
        $('title').textContent='Nessuna riga può entrare';
        if (!answerable) {
          $('intro').textContent='Nessuna riga può essere caricata. Qui trovi i motivi.';
          ThsSession.turn?.('blocked');
          return status('Correggi il file oppure torna alla chat per rivedere la proposta.');
        }
        $('intro').textContent='In questa tabella nessuna riga può essere caricata così com’è. Qui trovi il motivo di ognuna e una domanda.';
        ThsSession.turn?.('choices','Rispondi sulle righe uguali, poi premi «Registra la risposta».',()=>document.querySelector('[id^=row-yes-]'));
        status('Rispondi alla domanda qui sotto: se la risposta è sì, una parte delle righe può entrare. Se è no, correggi il file e caricalo di nuovo.');
      }
    }
    // The same answer sent twice has the same effect, so a lost reply only asks to press again.
    async function send() {
      if (book.sending || !book.changed.size) return;
      const {basisHash,version,csrfHeader,csrfToken,questions}=book.data;
      const versions=questions.filter(q=>book.changed.has(keyOf(q.key))).map(({key,version})=>({key,version}));
      const guaranteed=versions.map(q=>q.key).filter(key=>book.local.guaranteed.has(keyOf(key)));
      const intent={configurationHash:basisHash,expectedVersion:version,notRecords:[],guaranteed,versions};
      const fingerprint=JSON.stringify(intent);
      if (book.request?.fingerprint!==fingerprint)
        book.request={fingerprint,body:JSON.stringify({...intent,commandKey:crypto.randomUUID()})};
      book.sending=true;
      book.view.sync();
      ThsSession.turn?.('saving');
      status('Sto registrando la risposta.');
      let response;
      try {
        response=await ThsSession.fetch(source,{method:'POST',credentials:'same-origin',cache:'no-store',redirect:'error',
          headers:{'Content-Type':'application/json',[csrfHeader]:csrfToken},
          body:book.request.body});
      } catch { /* Reload the owner state before allowing another answer. */ }
      book.sending=false;
      if (!book.view) return;
      ThsSession.idle?.();
      if (response?.ok || response?.status===412) {
        book.request=null;
        book.conflict=!response.ok;
        if (response.ok) {
          book.local=null;
          book.changed.clear();
        }
        mount();
        $('rows-title').focus();
        return;
      }
      book.view.sync();
      ThsSession.turn?.('unknown');
      if (!response || ThsSession.temporary(response.status)) return mount();
      status(response && response.status<500 && response.status!==429 ? response.status===403 || response.status===404 ? 'Non puoi rispondere per questa tabella.' :
        'La risposta non è stata accettata. Ricarica la pagina e riprova.' : 'Non so se la risposta è stata registrata. Premi di nuovo «Registra la risposta».',true);
    }
    // The practice has gone on, and its card tells the rest.
    const moved=({replacement,checking,wait})=>{
      if (uuid.test(replacement)) {
        const url=new URL(location.href);
        url.search='';
        url.searchParams.set('challenge',replacement);
        location.replace(url);
        return true;
      }
      ThsSession.turn?.(wait?'checking':'unknown');
      if (!wait) status('Qui non c’è nulla da vedere. Torna alla chat per lo stato della pratica.',true);
      else if (checking) status('La proposta è cambiata ed è in controllo. Aprirò la scheda appena è pronta.');
      return false;
    };
    ThsSession.monitor?.(mount,{busy:()=>book.sending,suspend(){
      name.textContent='';
      section.replaceChildren();
      clearTimeout(book.timer);
      book.view=null;
    }});
    mount();
  }

  // What is read together with the row. RowCsvLinks decides: these are its rules, for the choices it has not checked yet.
  const linkLeaf=(leaf,open,openable)=>({field:leaf.field,node:leaf.target?.node,technical:leaf.target?.role==='LOCAL_KEY',open,openable,
    inputs:[...leaf.dependsOn || [],...Object.hasOwn(leaf,'constructor')?leaf.constructor.inputs.map(i=>i.fieldName):[]]});
  function linkChoices(groups,nodes,leaves) {
    const included=new Map(leaves.map(leaf=>[leaf.field,leaf])), byId=new Map(nodes.map(node=>[node.id,node]));
    const keys=groups.filter(g=>g.action!=='EXCLUDE').map(g=>g.key);
    // Without a key in any group ouf itself tells the rows apart. Some groups with and some without is not a plan.
    if (!keys.length || keys.some(key=>(key.length===0)!==(keys[0].length===0) || key.some(field=>!included.has(field)))) return [];
    const technical=field=>!!included.get(field)?.technical;
    const local=!leaves.some(leaf=>leaf.open && leaf.node==='record');
    const fields=id=>leaves.filter(leaf=>leaf.node===id).map(leaf=>leaf.field);
    const paths=[...new Set(leaves.map(leaf=>leaf.node))].filter(id=>byId.has(id)).map(id=>{
      const required=new Set(), relations=[];
      for (let node=byId.get(id);node;node=byId.get(node.parent)) {
        for (const field of fields(node.id)) required.add(field);
        for (const step of node.path) {
          relations.push(step.propertyIri);
          for (const field of step.key || []) required.add(field);
          // A link to another row of the file tells the key of that row.
          for (const field of groups.find(g=>g.id===step.recordGroup)?.key || []) required.add(field);
        }
      }
      // A set also visits what is added while it is read.
      for (const field of required) for (const input of included.get(field)?.inputs || []) required.add(input);
      return {fields:fields(id),required,relations};
    });
    const isOpen=field=>!!included.get(field)?.open;
    return paths.filter(path=>path.fields.some(isOpen)).map(path=>({fields:path.fields,local,
      // A relation is opened once for all its uses.
      missing:[...new Set(paths.filter(other=>other.relations.some(iri=>path.relations.includes(iri)))
        .flatMap(other=>[...other.required]))].filter(field=>!isOpen(field))}))
      .filter(choice=>!choice.missing.some(technical));
  }
  // The sentence changes with every choice. The approval sends the columns it has shown, and the owner compares them.
  // The same calculation tells each column why it stays out, and the approval which ones do.
  function outsideNotice(parent) {
    const notice=element('p','',parent);
    notice.className='warnings csv-outside';
    notice.hidden=true;
    return notice;
  }
  function showOutside(notice,reason) {
    notice.hidden=!reason;
    if (notice.textContent!==(reason || '')) notice.textContent=reason || '';
  }
  function linksView(card,article,leaves,nodes,tell) {
    if (!card.linksChoice) return;
    const {plan,source}=card.rowModel, {header}=source.projection;
    const section=element('section','',article);
    element('h3','Che cosa vedrà chi legge',section);
    const text=element('p','',section);
    text.id='csv-links';
    text.setAttribute('aria-live','polite');
    function show() {
      const current=leaves(), choices=article.matchesAccess() ? card.linksChoice : linkChoices(plan.groups,nodes,current);
      const inOrder=fields=>header.filter(field=>fields.includes(field));
      const visible=current.filter(leaf=>leaf.open);
      const own=visible.filter(leaf=>leaf.node==='record').map(leaf=>leaf.field);
      const linked=visible.filter(leaf=>nodes.some(node=>node.id===leaf.node)).map(leaf=>leaf.field);
      const ready=choices.filter(choice=>!choice.local && !choice.missing.length).flatMap(choice=>choice.fields);
      const together=inOrder([...own,...ready]), sentences=[];
      const left=new Map(), editable=canApprove({card});
      const out=(fields,why,help,alone=why)=>{
        for (const field of fields) left.set(field,'Resta fuori'+alone+'.'+(editable?' '+help:''));
        return inOrder(fields).join(', ')+(fields.length===1?' resta fuori':' restano fuori')+why+'.';
      };
      const remedy=(missing,local)=>{
        const fixed=inOrder(missing).filter(field=>current.find(leaf=>leaf.field===field)?.openable===false);
        if (fixed.length) return fixed.join(', ')+(fixed.length===1?' non si può':' non si possono')+
          ' rendere pubblic'+(fixed.length===1?'a':'he')+' in questa scheda: se questa colonna deve essere visibile, chiedi modifiche all’agente.';
        return 'Per mostrarla rendi '+[missing.length && (missing.length===1?'pubblica anche ':'pubbliche anche ')+inOrder(missing).join(', '),
          local && 'pubblica almeno una colonna che descrive la riga'].filter(Boolean).join(' e ')+'.';
      };
      if (together.length) sentences.push('Chi legge vedrà'+(together.length>1?' insieme':'')+': '+together.join(', ')+'.');
      else if (!visible.length) sentences.push('Nessuna colonna è pubblica.');
      else if (!choices.some(choice=>choice.local)) sentences.push('Nessuna colonna che descrive la riga è pubblica.');
      for (const {fields,missing,local} of choices) {
        const reasons=[missing.length && inOrder(missing).join(', ')+(missing.length===1?' è riservata':' sono riservate'),
          local && 'nessuna colonna che descrive la riga è pubblica'].filter(Boolean);
        if (reasons.length) sentences.push(out(fields.filter(field=>linked.includes(field)),' finché '+reasons.join(' e '),remedy(missing,local)));
      }
      const never=linked.filter(field=>!choices.some(choice=>choice.fields.includes(field)));
      if (never.length) sentences.push(out(never,': non si '+(never.length===1?'può':'possono')+' collegare alla riga',
        'Se questa colonna deve essere visibile, chiedi modifiche all’agente.',': non si può collegare alla riga'));
      const value=sentences.join(' ');
      if (text.textContent!==value) text.textContent=value;
      article.outside=inOrder([...left.keys()]);
      tell(left);
      if ([...cards.values()].some(item=>item.article===article)) describeApproval(selected());
      article.shownLinks=header.flatMap((field,i)=>ready.includes(field)?[i]:[]);
    }
    show();
    return show;
  }

  let noticeSequence=0;
  function reviewCard(card, article, flags) {
    const snap = card.reviewSnapshot, file = snap.file, warnings = [];
    const editable = canApprove({card});
    if (card.csvPractice) return csvReview(card,article,flag);
    if (card.rowModel) {
      element('h3','1. Che cosa rappresenta la riga?',article);
      element('p',card.rowModel.plan.grain,article);
      element('h3','2. Quali campi vengono acquisiti?',article);
      for (const leaf of card.rowModel.plan.leaves)
        element('p',[leaf.field,leaf.action,leaf.target?.propertyIri,leaf.reason,leaf.dataAccessLabel,leaf.accessReason].filter(Boolean).join(' · '),article);
      element('h3','3. Quali verifiche e impegni confermi?',article);
      element('pre',JSON.stringify(card.rowModel,null,2),article);
    }
    const label = iri => termFor(card,iri)?.labelIt || iri;
    function flag(section, target, parent) {
      if (!editable) return;
      const name = sectionNames[section] + ' ' + targetName(card,section,target);
      const box = document.createElement('input'); box.type = 'checkbox';
      const alternative=card.meaningReview && section==='FIELD';
      const prompt=alternative?'Nessuna di queste. La colonna contiene…':'Da modificare';
      const choice = element('label','',parent); choice.append(box); element('span',prompt,choice);
      box.setAttribute('aria-label',prompt+' · ' + name);
      const comment = element('textarea','',parent); comment.maxLength = 500; comment.rows = 2;
      comment.placeholder = 'Commento facoltativo (500 caratteri)';
      comment.setAttribute('aria-label','Commento per ' + name);
      let share;
      if (card.csvPractice) {
        const label=element('label','',parent);
        share=document.createElement('input');
        share.type='checkbox';
        share.checked=false;
        share.setAttribute('aria-label','Invia la nota all’agente · '+name);
        label.append(share);
        element('span','Invia la nota all’agente',label);
      }
      const notice=element('small',share
        ? 'La nota resta in ouf se non scegli di inviarla. Non inviare nomi di persone o valori del file.'
        : 'La nota resta in ouf. Il chatbot riceve solo la richiesta di modifica.',parent);
      notice.id='chat-notice-'+(++noticeSequence);
      comment.setAttribute('aria-describedby',notice.id);
      comment.hidden = true;
      if (card.meaningReview) {
        box.id='flag-'+flags.length;
        comment.id='comment-'+flags.length;
        if (alternative) comment.placeholder='Descrivi il significato senza riportare dati del file.';
      }
      box.onchange = () => { comment.hidden = !box.checked; if (share && !box.checked) share.checked=false; controls(); };
      flags.push({section,target,box,comment,share});
    }
    const heading = editable && card.termVerification === 'COMPLETE' ? 'Stai approvando l’attivazione della fonte' : 'Richiesta di attivazione della fonte';
    element('h2', heading + ' «' + snap.sourceName + '» (' + card.source_id + ') del proprietario ' + snap.owner,article);
    const facts = element('dl','',article);
    const fact = (name,value) => { element('dt',name,facts); return element('dd',value,facts); };
    if (snap.api) {
      for (const row of snap.api) {
        const dd = fact(row.label, row.value);
        element('p',row.explanation,dd);
      }
    } else {
      fact('File',file.name || 'Nome originale non disponibile · ' + file.assetId);
      fact('Dimensione',file.size + ' byte'); fact('Profilo del file',(file.rows ?? unavailable) + ' righe · ' + file.columns + ' colonne · ' + file.format);
      if (file.unitDescription) fact('Unità di estrazione',file.unitDescription);
    }
    for (const target of card.configuration.semanticMapping.targetClasses) {
      const dd = fact('Classe di destinazione',termLabel(card,target.classIri) + ' · ');
      sourceLink(dd,target.classIri,target.classIri);
      if (target.category) fact('Categoria',target.category.conceptIri + ' · vocabolario ' + target.category.schemeIri);
    }
    fact('Versione dell’onboarding',card.version);
    fact('Scadenza della richiesta',new Date(card.expires_at).toLocaleString('it-IT',{timeZoneName:'short'}));
    if (card.previousReview) {
      const previous = card.previousReview, diff = element('section','',article); diff.className = 'warnings';
      element('h3','Differenze rispetto alla versione ' + previous.version,diff);
      const describe = (section,target,value) => value == null ? 'assente' : section === 'FIELD' ? fieldDescription(value) :
        section === 'COMPOSITION' ? expressionText(value,snap.DATATYPE || {}) + ' · ' + value.dataAccessLabel :
        section === 'DATATYPE' ? definitionText(value,snap.DATATYPE || {}) : section === 'IDENTITY' ? identityText(target,value,label) : section === 'SEMANTIC' ? JSON.stringify(value) : String(value);
      const changes = previous.changes.map(change => change.section === 'SEMANTIC'
        ? {...change,before:pinnedReference(change.before),after:pinnedReference(change.after)} : change)
        .filter(change => change.section !== 'SEMANTIC' || JSON.stringify(change.before) !== JSON.stringify(change.after));
      for (const change of changes) {
        const {section,target,before,after} = change;
        element('p',sectionNames[section] + ' ' + (limitNames[target] || target) + ' · ' + describe(section,target,before) + ' → ' + describe(section,target,after),diff);
      }
      if (changes.length) detail('Valori precedenti e proposti per ogni differenza',changes,diff);
      if (!changes.length) element('p','Nessuna differenza nelle voci esaminate.',diff);
      for (const note of previous.feedback) {
        const changed = changes.some(change => change.section === note.section && change.target === note.target);
        element('p','Riscontro precedente · ' + sectionNames[note.section] + ' ' + (limitNames[note.target] || note.target) + ' · ' +
          (note.comment || 'segnalato senza commento') + (changed ? ' (voce modificata)' : ' (voce invariata)'),diff);
      }
    }
    const sourceLabel = snap.api ? 'della collezione' : 'del file';
    element('h3','Campi ' + sourceLabel,article);
    const wrap = element('div','',article); wrap.className = 'field-scroll'; wrap.tabIndex = 0;
    wrap.setAttribute('role','region'); wrap.setAttribute('aria-label','Campi ' + sourceLabel + ', tabella scorrevole');
    const table = element('table','',wrap); element('caption','Decisione di acquisizione per ogni colonna ' + sourceLabel,table);
    const head = element('tr','',element('thead','',table));
    for (const text of ['Colonna ' + sourceLabel,'Decisione','Proprietà semantica','Tipo di dato','Accesso','Ruolo',...(editable?['Riscontro']:[])]) element('th',text,head).scope = 'col';
    const rows = element('tbody','',table);
    for (const name of snap.columnOrder) {
      const row = snap.FIELD[name], tr = element('tr','',rows);
      if (!row.included) tr.className = 'excluded';
      element('th',name,tr).scope = 'row';
      element('td',row.included ? (row.provenance ? 'Provenienza editoriale' : 'Inclusa') : 'Esclusa · non verrà acquisita',tr);
      const property = element('td',row.property ? termLabel(card,row.property) + ' · ' : '—',tr);
      if (row.property) sourceLink(property,row.property,row.property);
      if (row.reconciliation) detail('Regole di riconciliazione della proprietà',row.reconciliation,property);
      if (row.authorityOrder?.length) element('p','Ordine delle autorità · ' + row.authorityOrder.join(', '),property);
      element('td',readerText(row.transform,row.transformParams,row.valueMap),tr);
      columnAudience(element('td',row.access ? row.access + ' · ' + accessNames[row.access] : 'Non indicato',tr));
      element('td',[row.provenance && provenanceDescription(row.provenance),row.sourceKey && 'chiave della fonte',row.signal && 'segnale d’identità'].filter(Boolean).join(' · ') || '—',tr);
      if (editable) flag('FIELD',name,element('td','',tr));
      if (!row.access) warnings.push(name + ' · classificazione di accesso non disponibile nello snapshot.');
      if (['PERSONAL','SENSITIVE','RESTRICTED'].includes(row.access)) warnings.push(name + ' · ' + accessNames[row.access] + (row.included ? ' · inclusa' : ' · esclusa'));
      if (row.included && row.transform === 'IDENTITY' && ['DECIMAL','LONG'].includes(row.profileType)) warnings.push(name + ' · il profilo rileva un numero che verrà acquisito come testo.');
    }
    for (const [section,title] of [['IDENTITY','Identità degli oggetti'],['SEMANTIC','Riferimenti semantici'],['LIMITS','Limiti dell’acquisizione']]) {
      element('h3',title,article);
      if (section === 'SEMANTIC' && snap.bindings?.length) {
        detail('Versioni e insiemi di pubblicazione vincolati alla configurazione',snap.bindings.map(pinnedReference),article);
      }
      if (section === 'LIMITS' && Object.keys(snap.LIMITS_BASIS || {}).length) {
        element('p','Se il file supera uno dei limiti, l’acquisizione si ferma prima di consegnare qualsiasi riga. Una revisione con un file nuovo oltre questi limiti richiede nuovi limiti.',article);
      }
      const list = element('ul','',article); list.className = 'review-items';
      for (const [target,value] of Object.entries(snap[section])) {
        const item = element('li','',list);
        if (section === 'IDENTITY') element('span',identityText(target,value,label),item);
        if (section === 'LIMITS') {
          const basis = snap.LIMITS_BASIS?.[target];
          if (basis) showLimit(target,basis,item,warnings);
          else element('span',limitNames[target] + ' · ' + (value ?? unavailable),item);
        }
        if (section === 'SEMANTIC') {
          semanticReference(card,target,item,warnings);
        }
        flag(section,target,item);
      }
    }
    showWarnings(warnings,article);
    element('h3','Cosa comporta l’approvazione',article);
    element('p','Approvi questa configurazione. Con il successivo comando «Verifica e attiva», superate le verifiche, la fonte diventa attiva. Ingestion acquisisce il file e UDP materializza gli oggetti con le sole proprietà incluse e le regole d’identità mostrate. Le colonne escluse non vengono acquisite. Puoi rivedere la configurazione o disattivare la fonte per fermare le acquisizioni future.',article);
  }
  const selected = () => [...cards.values()].filter(item => !semantic || item.checkbox?.checked);
  const expired = card => Date.parse(card.expires_at) <= Date.now();
  const canApprove = item => !item.stale && (semantic ? item.card.status === 'OPEN' && !expired(item.card) : !item.editing && item.card.status === 'CREATED' && item.card.onboardingState === 'IN_REVIEW' && !expired(item.card));
  const missingFileSnapshot = card => !card.reviewSnapshot && (card.configuration?.extractionProfile?.selection?.assetId || card.configuration?.semanticMapping?.sourceType?.typeCode === 'FILE');
  const envelopeBlock = card => card.progress?.publicationEnvelopeBlock;
  const approvalBlocked = card => semantic ? card.artifact_type === 'VALUE_MAP' && !hasValueMapReview(card)
    : !!card.capacity || !!envelopeBlock(card) || missingFileSnapshot(card) || card.termVerification !== 'COMPLETE';
  const canComplete = item => !item.stale && (semantic ? item.card.status === 'APPROVED' && item.card.lifecycleStatus !== 'ACTIVE' && !!item.card.approvalDecisionId : !item.card.csvPractice && !item.needsRefresh && !item.card.sourceApiConversation && !item.card.progress?.provenancePublicationBlocked && !envelopeBlock(item.card) && item.card.status === 'CONFIRMED' && item.card.onboardingState === 'APPROVED' && !item.card.progress?.activationProgress?.budgetExhausted && item.card.progress?.activationProgress?.counterLineageVerified !== false && !['BLOCKED','EXHAUSTED'].includes(item.card.progress?.activationProgress?.readiness_phase) && !(Date.parse(item.card.progress?.activationProgress?.readiness_lease_until) > Date.now()) && !(Date.parse(item.card.progress?.activationProgress?.readiness_next_at) > Date.now()));
  const canBudget = item => !item.card.csvPractice && !semantic && !item.needsRefresh && item.card.onboardingState === 'APPROVED' && item.card.status === 'CONFIRMED' && item.card.progress?.activationProgress?.humanBudgetGrantAvailable === true && (item.reason?.value.trim().length || 0) >= 10;
  const canResume = item => !item.card.csvPractice && !semantic && !item.needsRefresh && item.card.progress?.activationProgress?.humanRecheckAllowed === true;
  const staleReview = 'Questa scheda è superata. Torna alla chat per aprire la revisione aggiornata.';
  const closedReasons = {REPLACED:'Questa scheda è stata sostituita da una revisione più recente',STALE:'Questa scheda non è più valida'};
  const closedReview = ({closed}) => closed?.reason==='CURRENT' ? alreadyCurrent : closedReasons[closed?.reason]
    ? closedReasons[closed.reason]+moment(closed.at)+'. Torna alla chat per aprire la revisione aggiornata.' : staleReview;
  const linksChanged = 'È cambiato ciò che chi legge vedrà insieme. Ho riletto la scheda e le tue scelte sono conservate. Controlla la frase e approva di nuovo.';
  const tooLarge = 'Il caricamento è troppo grande e non è stato approvato. In cima alla scheda trovi i numeri e che cosa puoi fare.';
  const expiredReview = 'La scheda è scaduta. Torna alla chat per ricevere una nuova scheda.';
  const staleError = error => ['THS_REVIEW_STALE_CARD','ONB_REVIEW_STALE_CARD','ONB_REVIEW_STALE_VERSION','ROW_STALE_VERSION'].includes(error.code);
  function termVerificationWaiting(card) {
    const reasons = Object.values(card.termVerificationIssues || {});
    return reasons.length
      ? reasons.every(reason => ['REGISTRY_UNAVAILABLE','INCOMPLETE_RESPONSE'].includes(reason))
      : card.termVerification === 'UNAVAILABLE';
  }
  function showTermIssues(card,article,review=card) {
    const reasons = {
      INVALID_BINDINGS:'riferimento non valido nella proposta',
      MISSING_BINDING:'nessuna revisione indicata nella proposta',
      AMBIGUOUS_BINDING:'più revisioni indicate per lo stesso termine',
      REGISTRY_UNAVAILABLE:'verifica nel registro al momento non disponibile',
      INCOMPLETE_RESPONSE:'risposta del registro incompleta o incoerente',
      NOT_PUBLISHED:'revisione non pubblicata o non più attiva',
      REVISION_MISMATCH:'revisione associata a un termine diverso',
      VERSION_MISMATCH:'versione diversa da quella indicata nella proposta',
      TYPE_MISMATCH:'tipo di termine diverso da quello richiesto',
      ITALIAN_LABEL_MISSING:'etichetta italiana assente'
    };
    const section = element('section','',article);
    section.className = 'warnings';
    element('h3','Conferma sospesa · termini da verificare',section);
    const issues = Object.entries(card.termVerificationIssues || {});
    if (issues.length) {
      const list = element('ul','',section);
      for (const [iri, reason] of issues) {
        const message=reasons[reason] || 'verifica incompleta';
        if (!review.csvPractice) element('li',iri+' · '+message,list);
        else {
          const fields=review.rowModel.plan.leaves.filter(l=>l.target?.propertyIri===iri).map(l=>l.field);
          const title=fields.join(', ') || termFor(review,iri)?.labelIt || 'Termine della proposta';
          const li=element('li',title+' · '+message,list);
          termIdentifier(review,iri,li);
        }
      }
    }
    if (termVerificationWaiting(card))
      element('p',card.termVerification === 'UNAVAILABLE'
        ? 'Registro semantico non disponibile. La verifica riprenderà da sola.'
        : 'Verifica dei termini incompleta. La verifica riprenderà da sola.',section);
    else
      element('p','Torna alla chat. L’agente può correggere i riferimenti e preparare una scheda da esaminare.',section);
  }
  function blockedPublication(card) {
    const {bytes, limitBytes} = envelopeBlock(card);
    const guidance = document.createElement('section'); guidance.className = 'warnings';
    const format = new Intl.NumberFormat('it-IT');
    element('h3', 'Pubblicazione troppo grande', guidance);
    element('p', `La pubblicazione occupa fino a ${format.format(bytes)} byte. I servizi che acquisiscono i dati e aggiornano gli oggetti possono leggere fino a ${format.format(limitBytes)} byte. Questa revisione non può essere attivata.`, guidance);
    element('p', canApprove({card})
      ? 'Scegli “Rifiuta” per chiudere questa proposta. Torna nella chat e chiedi all’agente di preparare una revisione più piccola.'
      : 'Torna nella chat e chiedi all’agente di ritirare questa proposta e preparare una revisione più piccola. Potrai esaminare la nuova revisione prima di attivarla.', guidance);
    return guidance;
  }
  function blockedReadiness(card, progress) {
    const guidance = document.createElement('section'); guidance.className = 'warnings';
    const code = progress.readiness_last_code;
    const http = /^ONB_READINESS_DEPENDENCY_([0-9]{3})$/.exec(code)?.[1];
    let failure = 'L’ultima verifica per l’attivazione si è bloccata.';
    if (http) failure = card.progress.ingestionCompatibilityObserved === false
      ? `La verifica di compatibilità con Ingestion ha ricevuto un rifiuto (HTTP ${http}).`
      : `Una dipendenza ha rifiutato la verifica di compatibilità con Ingestion o il controllo di identità con UDP (HTTP ${http}).`;
    if (code === 'ONB_READINESS_COMPATIBILITY_UNPROVEN') failure = 'La verifica di compatibilità con Ingestion non ha dato una conferma valida.';
    if (['ONB_READINESS_IDENTITY_UNPROVEN', 'ONB_UDP_IDENTITY_PREFLIGHT_REQUIRED', 'ONB_UDP_IDENTITY_EVIDENCE_UNPROVEN'].includes(code))
      failure = 'Il controllo di identità con UDP non ha dato una conferma valida.';
    element('h3', 'Verifica di attivazione bloccata', guidance);
    element('p', failure, guidance);
    if (progress.humanRecheckAllowed === true) {
      const remaining = progress.maximumAttempts - progress.sessionAttempts;
      const deadline = new Date(progress.budgetExpiresAt).toLocaleString('it-IT', {timeZoneName:'short'});
      element('p', `“Riprendi” registra la richiesta di un nuovo controllo completo. Il budget attuale conserva ${remaining} ${remaining === 1 ? 'tentativo' : 'tentativi'} fino al ${deadline}.`, guidance);
      element('p', 'Dopo la ripresa scegli “Verifica e attiva”. OUF verifica la compatibilità con Ingestion e l’identità con UDP. Se tutti i controlli passano, la configurazione viene attivata e può partire l’acquisizione.', guidance);
    } else {
      element('p', progress.humanBudgetGrantAvailable === true
        ? 'Il ricontrollo richiede un nuovo budget. In alternativa, torna nella chat e chiedi all’agente di preparare una nuova versione della fonte.'
        : 'Il ricontrollo di questa versione non è disponibile. Torna nella chat e chiedi all’agente di preparare una nuova versione della fonte.', guidance);
    }
    return guidance;
  }
  const batchDecisions = {APPROVED:'Approva', CHANGES_REQUESTED:'Chiedi modifiche', REJECTED:'Rifiuta'};
  const batchOutcomes = {APPROVED:'Approvato', CHANGES_REQUESTED:'Modifiche richieste', REJECTED:'Rifiutato'};
  const comparisonFields = {semantic_id:'Identificativo', label_json:'Etichette', description_json:'Descrizioni', definition_json:'Definizione'};

  function sameContent(left, right) {
    if (left === right) return true;
    if (!left || !right || typeof left !== 'object' || typeof right !== 'object' || Array.isArray(left) !== Array.isArray(right)) return false;
    return Object.keys(left).length === Object.keys(right).length &&
      Object.keys(left).every(key => Object.hasOwn(right, key) && sameContent(left[key], right[key]));
  }
  function batchTerm(parent, item, card) {
    element('strong', item.label_json?.it || item.local_name, parent);
    element('p', item.semantic_id, parent);
    if (item.replacesActiveRevision) {
      const revision = item.replacesActiveRevision;
      element('p', `Sostituisce la revisione attiva ${revision.revisionNo} (${revision.semanticVersion}).`, parent);
    }
    if (item.supersedes) {
      const {position, comment, previous} = item.supersedes;
      element('h3', 'Modifiche alla precedente riga ' + position, parent);
      element('p', 'Commento precedente · ' + comment, parent);
      const changed = Object.entries(comparisonFields).filter(([key]) => !sameContent(previous[key], item[key]));
      if (!changed.length) element('p', 'I contenuti confrontati coincidono.', parent);
      for (const [key, label] of changed) detail(label + ' · prima e dopo', {prima:previous[key] ?? null, dopo:item[key] ?? null}, parent);
    }
    const content = element('details', '', parent);
    element('summary', 'Contenuto da approvare', content);
    semanticSummary({...item, status:card.status, expires_at:card.expires_at}, content, false);
    detail('Contenuto completo della voce', item, content);
  }
  function batchDecisionForm(row, item, review) {
    const decision = element('select', '', element('td', '', row));
    decision.setAttribute('aria-label', 'Decisione per la riga ' + item.position);
    const empty = element('option', 'Scegli un esito', decision);
    empty.value = ''; empty.disabled = true; empty.selected = true;
    for (const [value, label] of Object.entries(batchDecisions)) element('option', label, decision).value = value;
    const comment = element('textarea', '', element('td', '', row));
    comment.setAttribute('aria-label', 'Commento per la riga ' + item.position);
    comment.rows = 2;
    review.fields.push(decision, comment);
    decision.onchange = comment.oninput = () => { if (!busy) review.updateBatch(); };
    return {row, item, decision, comment, hint:element('small', '', comment.parentNode)};
  }
  function batchTable(review, editable) {
    const {card, article} = review;
    const scroll = element('div', '', article);
    scroll.className = 'field-scroll batch-scroll'; scroll.tabIndex = 0;
    scroll.setAttribute('role', 'region'); scroll.setAttribute('aria-label', 'Termini del lotto');
    const table = element('table', '', scroll);
    element('caption', `${card.itemCount} termini nella revisione`, table);
    const header = element('tr', '', element('thead', '', table));
    for (const name of ['Posizione','Termine','Tipo','Origine','Intento della ricerca','Versione','Avvisi','Dipendenze','Decisione','Commento'])
      element('th', name, header).scope = 'col';
    const body = element('tbody', '', table), rows = [];
    for (const item of card.items) {
      const row = element('tr', '', body);
      element('th', item.position, row).scope = 'row';
      batchTerm(element('td', '', row), item, card);
      element('td', item.artifact_type, row);
      const source = item.adoptionProvenance;
      const origin = element('td', source ? 'Adozione da discovery' : 'Proposta nativa', row);
      if (source) {
        element('small', 'Provider · ' + source.providerId, origin);
        element('small', 'URI canonico · ' + source.canonicalUri, origin);
        element('small', 'Editore · ' + source.publisher, origin);
      }
      element('td', item.discoveryIntent, row);
      element('td', item.semantic_version, row);
      const warnings = element('td', '', row);
      for (const warning of [...duplicateWarnings(item), ...(item.validationFindings || []), ...(item.datatypeReview?.avvisi || [])])
        element('p', warning.message || warning.code || (typeof warning === 'string' ? warning : JSON.stringify(warning)), warnings);
      for (const dep of item.externalDependencies || [])
        element('p', `Dipendenza esterna non pubblicata · ${dep.semanticId} (${dep.state})`, warnings).className = 'warnings';
      const dependencies = element('td', '', row);
      for (const position of item.dependsOnPositions || [])
        element('p', 'Dipende dalla riga ' + position, dependencies).className = 'warnings';
      if (editable) rows.push(batchDecisionForm(row, item, review));
      else {
        const outcome = element('td', batchOutcomes[item.decision] || item.decision, row);
        if (card.status === 'DECIDED') {
          element('p', 'Ricevuta della decisione', outcome);
          element('small', 'Revisione · ' + item.revision_id, outcome);
          element('small', 'Stato · ' + item.lifecycleStatus, outcome);
          if (item.publicationSetId) element('small', 'Insieme di pubblicazione · ' + item.publicationSetId, outcome);
        }
        element('td', item.comment, row);
      }
    }
    return rows;
  }
  function batchResult(counts) {
    return `Decisioni registrate: ${counts.published} termini pubblicati, ${counts.changesRequested} con modifiche richieste, ${counts.rejected} rifiutati. Torna alla chat e scrivi «fatto»: l’agente legge l’esito e prosegue.`;
  }
  function renderBatch(review) {
    const {card, article} = review;
    if (!Array.isArray(card.items) || !card.items.length || card.items.length !== card.itemCount)
      throw new Error('La scheda del lotto è incompleta.');
    const editable = card.status === 'OPEN' && !expired(card);
    element('h2', 'Revisione del lotto semantico', article);
    review.fields = [];
    const rows = batchTable(review, editable);
    if (!editable) {
      if (card.status === 'DECIDED') {
        const count = decision => card.items.filter(item => item.decision === decision).length;
        element('p', batchResult({published:count('APPROVED'), changesRequested:count('CHANGES_REQUESTED'), rejected:count('REJECTED')}), article);
      } else if (card.status === 'EXPIRED' || expired(card))
        element('p', "La revisione è scaduta senza decisione. Torna nella chat: l'agente può chiederne una nuova.", article);
      return;
    }
    element('h3', 'Cosa comporta l’approvazione', article);
    element('p', 'I termini approvati diventano attivi e utilizzabili per la mappatura della fonte. Per quelli con modifiche richieste l’agente riceve il commento e prepara una nuova proposta, che tornerà in una nuova revisione. I termini rifiutati non vengono pubblicati.', article);
    element('p', 'Puoi scrivere fino a 500 caratteri per riga. Se chiedi modifiche, indica cosa cambiare con almeno 10 caratteri non spaziali.', article);
    const summary = element('p', '', article), limit = element('p', '', article);
    const confirm = element('button', 'Conferma le decisioni', article);
    confirm.type = 'button';
    review.updateBatch = () => {
      const choices = new Map(rows.map(({item, decision}) => [item.position, decision.value]));
      const counts = {APPROVED:0, CHANGES_REQUESTED:0, REJECTED:0};
      let valid = true, commentBytes = 0;
      const items = rows.map(({item, row, decision, comment, hint}) => {
        decision.disabled = comment.disabled = busy || !!review.needsRefresh;
        const choice = decision.value, note = comment.value;
        const blocked = (item.dependsOnPositions || []).filter(position => choices.get(position) !== 'APPROVED');
        decision.options[1].disabled = blocked.length > 0;
        comment.required = choice === 'CHANGES_REQUESTED';
        let problem = '';
        if (choice === 'APPROVED' && blocked.length) problem = 'Per approvare occorre approvare anche le righe ' + blocked.join(', ') + '.';
        else if ([...note].length > 500 || /\p{Cc}/u.test(note)) problem = 'Usa al massimo 500 caratteri, senza caratteri di controllo.';
        else if (comment.required && [...note.replace(/\s/gu, '')].length < 10) problem = 'Spiega le modifiche con almeno 10 caratteri non spaziali.';
        hint.textContent = problem;
        row.classList.toggle('batch-incomplete', !choice || !!problem);
        if (!choice || problem) valid = false;
        if (choice) counts[choice]++;
        commentBytes += new Blob([note]).size;
        const result = {position:item.position, revisionId:item.revision_id, decision:choice};
        if (note) result.comment = note;
        return result;
      });
      const request = {expectedContentHash:card.target_content_hash, items};
      const tooLarge = commentBytes > 32 * 1024 || new Blob([JSON.stringify(request)]).size > 60 * 1024;
      limit.textContent = tooLarge ? 'Riduci i commenti. Il totale consentito è 32 KiB e la decisione completa deve rientrare in 60 KiB.' : '';
      summary.textContent = `Approvi e pubblichi ${counts.APPROVED} termini in un solo insieme di pubblicazione. Chiedi modifiche per ${counts.CHANGES_REQUESTED}. Rifiuti ${counts.REJECTED}.`;
      ThsSession.limit(confirm,busy || review.needsRefresh || expired(card) || !valid || tooLarge);
      const missing=rows.find(r=>!r.decision.value || r.hint.textContent);
      const target=missing ? missing.decision.value && missing.comment.required ? missing.comment : missing.decision :
        tooLarge ? rows.find(r=>r.comment.value)?.comment : confirm;
      if (!busy && !expired(card)) {
        if (review.needsRefresh) ThsSession.turn?.('unknown');
        else ThsSession.turn?.('terms',ThsSession.limited(confirm) ?
          (missing?.hint.textContent || limit.textContent || 'Scegli per ogni termine.')+' Poi premi «Conferma le decisioni».' :
          'Premi «Conferma le decisioni».',target);
      }
      return ThsSession.limited(confirm) ? null : request;
    };
    confirm.onclick = () => {
      const request = review.updateBatch();
      if (request) submitBatch(review, request);
    };
    review.updateBatch();
  }
  async function submitBatch(review, request) {
    const id = review.card.challenge_id;
    busy = true; review.needsRefresh = true; controls();
    try {
      const response = await ThsSession.fetch(`api/${encodeURIComponent(id)}/decision`, {method:'POST', credentials:'same-origin',
        headers:{'Content-Type':'application/json', [review.csrfHeader]:review.csrfToken}, body:JSON.stringify(request)});
      if (!response.ok) throw await ownerError(response);
      const receipt = await response.json();
      const message = batchResult(receipt.counts);
      try { await load(id); status(message); }
      catch (error) { status(message + ' Aggiorna lo stato per leggere le ricevute. ' + error.message, true); }
    } catch (error) {
      try { await load(id); status(error.message + ' Scheda riletta.', true); }
      catch (readError) { status(error.message + ' ' + readError.message + ' Aggiorna lo stato prima di riprovare.', true); }
    } finally { busy = false; controls(); ThsSession.idle?.(); }
  }
  async function ownerError(response, message = 'Operazione non completata') {
    const failure = await response.json().catch(() => null);
    const code = failure?.code || failure?.detail;
    const reason = typeof code === 'string' && /^[A-Z][A-Z0-9_]{1,159}$/.test(code) ? ' · ' + code : '';
    const error = new Error(`${message} (HTTP ${response.status}${reason}).`);
    error.httpStatus=response.status;
    error.code = code;
    if (code === 'ONB_FILE_EXPIRED' && typeof failure.detail === 'string') error.message = failure.detail;
    if (code === 'THS_REVIEW_TERMS_UNVERIFIED') error.termVerification = failure;
    error.replacementChallengeId = failure?.replacementChallengeId;
    error.closed = failure?.closed;
    error.linksChanged = failure?.linksChanged===true;
    error.verifying = failure?.state==='VERIFYING';
    error.csrfHeader=failure?.csrfHeader;
    error.csrfToken=failure?.csrfToken;
    error.stopped = stoppedMeaning(failure);
    return error;
  }
  const zeroMessage='Nessuna colonna aperta alle persone autorizzate. Dalla chat non vedrai né i dati né il conteggio delle righe. Dopo l’approvazione non potrai più rendere pubbliche le colonne da questa scheda.';
  function noPublicColumns({card}) {
    return card.csvPractice && card.onboardingState==='IN_REVIEW' && card.rowModel &&
      !card.rowModel.plan.leaves.some(leaf=>leaf.action!=='EXCLUDE' && leaf.target?.role!=='LOCAL_KEY' && leaf.dataAccessLabel==='OPEN');
  }

  function approvalReason(items,flagged) {
    if (busy) return 'Attendi la fine dell’operazione in corso.';
    if (!items.length) return 'Seleziona una proposta da approvare.';
    if (flagged) return 'Hai segnalato modifiche. Chiedi modifiche all’agente oppure togli le segnalazioni.';
    for (const item of items) {
      const {card,article}=item, view=article?.meanings;
      /* discovery */ if (view?.discovery?.locked()) return 'Sto aggiornando la proposta. Puoi continuare a preparare le scelte.';
      if (item.stale) return 'La scheda è superata.';
      if (['CREATED','OPEN','EXPIRED'].includes(card.status) && expired(card)) return 'La richiesta è scaduta.';
      if (item.stopped) return 'Controllo sospeso. Lo stato è da verificare.';
      if (item.editing && item.job?.failures) return 'Controllo in attesa. Riprenderò automaticamente.';
      const review=view?.rows.find(r=>r.review);
      if (review) return {text:'«'+review.field+'» · '+review.review,ordinal:review.column.ordinal,build:()=>view.build(review)};
      if (view && pendingRows(rowBook(card)) && !item.editing) return 'Applica le scelte sulle righe prima di approvare.';
      if (item.editing && view?.ready() && !item.job?.rows) return 'Sto preparando il riepilogo finale.';
      if (view && !view.recordProblem) {
        const conflict=view.rows.find(r=>r.problem || r.notice);
        if (conflict) return {text:(conflict.problem?.startsWith('Le colonne ')?'':'Colonna '+(conflict.column.ordinal+1)+'. ')+(conflict.problem || conflict.notice),
          ordinal:conflict.column.ordinal,build:()=>view.build(conflict)};
        const key=view.rows.find(r=>r.column.use==='KEY' && r.column.options.length===1 && !decided(r.choice));
        if (key) return {text:'Conferma la colonna chiave «'+meaningText(key.column.title)+'» anche se ha una sola proposta.',key:true,ordinal:key.column.ordinal,build:()=>view.build(key)};
      }
      if (item.editing) return 'Le tue scelte sono in corso di verifica.';
      if (!canApprove(item)) return 'La proposta non è più in attesa di approvazione.';
      if (view?.recordProblem) {
        const first=view.rows.find(r=>r.column.options.some(o=>o.describesRecord)) || view.rows[0];
        return {text:view.recordProblem,ordinal:first.column.ordinal,build:()=>view.build(first)};
      }
      if (view && !view.ready()) {
        const missing=view.rows.filter(r=>!decided(r.choice)), first=missing[0];
        if (!first) return 'Controlla le colonne della proposta.';
        const numbers=missing.slice(0,6).map(r=>r.column.ordinal+1).join(', ');
        return {text:missing.length>6?'Completa le '+missing.length+' colonne segnate, iniziando dalla '+(first.column.ordinal+1)+'.':
          'Completa '+(missing.length===1?'la colonna ':'le colonne ')+numbers+'.',
          ordinal:first.column.ordinal,build:()=>view.build(first)};
      }
      if (view && !view.drawn) return 'Sto mostrando le ultime colonne.';
      if (item.waitTerms) return 'Verifico i significati nel registro.';
      if (view?.confirmChoices && view.ready()) return 'Controlla le colonne e premi «Conferma le scelte».';
      if (item.termsNeedRefresh) return 'I significati sono cambiati. Leggi i motivi nella scheda.';
      if (item.replacement?.checked===false) return 'Conferma nella scheda che sostituisci l’elenco con uno completamente diverso.';
      if (approvalBlocked(card)) {
        if (semantic || missingFileSnapshot(card)) return 'Mancano i dettagli della proposta. Aggiorna lo stato.';
        if (card.capacity) return tooLarge;
        if (envelopeBlock(card)) return 'La pubblicazione è bloccata. Controlla l’avviso nella scheda.';
        return 'La verifica dei significati non è completa. Controlla lo stato nella scheda.';
      }
      if (article?.matchesAccess?.()===false) {
        const book=rowBooks.get(card.onboarding_version_id || card.challenge_id);
        if (book && pendingRows(book)) return 'Applica le scelte sulle righe prima di approvare.';
        return 'Le scelte non sono ancora verificate. Controlla gli avvisi nella scheda.';
      }
    }
    return '';
  }

  function describeApproval(items) {
    const outside=items.filter(item=>canApprove({...item,editing:false})).flatMap(item=>item.article?.outside || []);
    const rows=items.flatMap(item=>item.article?.meanings?.rows || []);
    const name=({column})=>meaningText(column.title)?'«'+column.title+'»':String(column.ordinal+1);
    const closed=rows.filter(r=>(r.column.wasPublic ?? r.column.published?.open) && r.choice && !r.choice.open).map(name);
    const reopen=rows.filter(r=>r.choice?.open && r.requiresReopening).map(name);
    const message=$('approve').disabled ? '' : [outside.length ? 'Se approvi così, chi legge non vedrà '+outside.join(', ')+
      (outside.length===1?', anche se l’hai resa pubblica. Il motivo è scritto accanto alla colonna.':
        ', anche se le hai rese pubbliche. Il motivo è scritto accanto a ciascuna colonna.') : '',
    closed.length ? (closed.length===1?'La colonna '+closed[0]+' oggi è pubblica e diventerà riservata.':
      'Le colonne '+closed.join(', ')+' oggi sono pubbliche e diventeranno riservate.')+
      ' Se non lo vuoi, ricontrolla le scelte prima di approvare.' : '',
    reopen.length ? (reopen.length===1?'La colonna '+reopen[0]+' resterà riservata. Per renderla pubblica, riapri la proprietà dalla pubblicazione.':
      'Le colonne '+reopen.join(', ')+' resteranno riservate. Per renderle pubbliche, riapri le proprietà dalla pubblicazione.') : ''].filter(Boolean).join(' ');
    $('outside').className=message ? 'warnings' : '';
    $('outside').hidden=!message;
    if (($('outside').textContent || '')!==message) $('outside').textContent=message;
    const summary=$('publicationSummary'), card=items[0]?.card;
    summary.hidden=!card?.csvPractice || $('approve').disabled;
    if (!summary.hidden) {
      const included=rows.length ? rows.filter(r=>r.choice.action!=='EXCLUDE').map(r=>[r.field,r.choice.open && !r.requiresReopening]) :
        card.rowModel.plan.leaves.filter(l=>l.action==='INCLUDE').map(l=>[l.field,l.dataAccessLabel==='OPEN']);
      const names=open=>included.filter(([field,readable])=>(readable && !outside.includes(field))===open)
        .map(([field])=>'«'+field+'»').join(', ') || 'nessuna';
      summary.textContent='Leggibili con i permessi · '+names(true)+'. Riservate · '+names(false)+'. Con l’approvazione avvii subito la pubblicazione.';
    }
    const described=['zeroPublic','outside','approvalReason'].filter(id=>$(id).className).concat(summary.hidden?[]:['publicationSummary']).join(' ');
    if (described) $('approve').setAttribute('aria-describedby',described);
    else $('approve').removeAttribute?.('aria-describedby');
  }
  let readFailure='unknown';
  function controls() {
    if (readFailure==='done') {
      $('actions').hidden=$('refresh').hidden=$('intro').hidden=true;
      ThsSession.limit($('approve'),true);
      $('title').textContent=alreadyCurrent;
      for (const item of cards.values()) item.article.hidden=true;
      ThsSession.turn?.('done',alreadyCurrent);
      return;
    }
    if (semantic) {
      const reviews = [...cards.values()];
      const batchView = reviews.length > 0 && reviews.every(item => !item.checkbox);
      $('actions').hidden = batchView;
      $('refresh').hidden = batchView && reviews.every(item => item.card.reviewBatchId && item.card.kind !== 'REVIEW_BATCH');
      for (const item of reviews) item.updateBatch?.();
    }
    const items = selected(); $('actions').disabled = busy || items.length === 0;
    $('refresh').disabled=false;
    for (const item of items) if (item.card.personalWarnings || item.card.meaningReview) {
      item.article.inert=busy || !!item.pendingDecision || !!item.closing;
      const view=item.article.meanings;
      if (view?.confirmChoices) ThsSession.limit(view.confirmChoices,item.article.inert || !canApprove(item) ||
        !view.ready() || pendingRows(rowBook(item.card)));
      rowBooks.get(item.card.onboarding_version_id || item.card.challenge_id)?.view?.sync?.();
      if (item.stale || item.card.status==='CREATED' && expired(item.card))
        for (const field of item.article.querySelectorAll?.('input, button, textarea') || []) field.disabled = true;
    }
    const flagged = items.some(item => item.flags.some(flag => flag.box.checked));
    const reason=approvalReason(items,flagged);
    ThsSession.limit($('approve'),!!reason);
    if (reason) approvalKey=null;
    $('approvalReason').textContent=reason.text || reason;
    if (reason.build) {
      const link=element('a',reason.key?' Vai alla colonna chiave':' Vai alla colonna '+(reason.ordinal+1),$('approvalReason'));
      link.href=reason.key?'#meaning-'+reason.ordinal+'-0':'#column-'+reason.ordinal;
      link.onclick=event=>{
        reason.build();
        const field=$(reason.key?'meaning-'+reason.ordinal+'-0':'column-'+reason.ordinal);
        if (field) {
          event?.preventDefault();
          field.focus({preventScroll:true});
          field.scrollIntoView({block:'center'});
        }
      };
    }
    if (!reason.build && !busy && reason && items.length && canApprove(items[0])) {
      const first=items[0], row=reason==='Applica le scelte sulle righe prima di approvare.';
      const id=row?'row-apply':first.replacement?.checked===false?'confirm-replacement':flagged?'changes':null;
      if (id) element('a',' Vai al punto da completare',$('approvalReason')).href='#'+id;
    }
    $('approvalReason').hidden=!reason;
    $('approvalReason').className=reason?'warnings':'';
    ThsSession.limit($('changes'),!flagged || !items.every(canApprove));
    ThsSession.limit($('reject'),flagged || !items.length || !items.every(canApprove));
    const csv=items.some(item=>item.card.csvPractice);
    $('complete').hidden=csv;
    $('resume').hidden=$('budget').hidden=semantic || csv;
    const csvCard=csv && items.length===1 && items[0].card;
    const decidedCsv=csvCard && csvCard.onboardingState!=='IN_REVIEW';
    if(csv && !csvCard?.meaningReview) $('title').textContent=(decidedCsv ? 'Caricamento della tabella' : 'Esamina la proposta di caricamento') +
      (csvCard?.reviewSnapshot?.file?.fileName ? ' · '+csvCard.reviewSnapshot.file.fileName : '');
    if (csvCard?.meaningReview) {
      $('title').textContent=decidedCsv ? 'Caricamento della tabella' : 'Esamina il caricamento della tabella';
      $('intro').textContent=decidedCsv ? 'Qui trovi lo stato della pratica e le scelte registrate nella scheda.' : 'Scegli che cosa rappresenta ogni colonna. Resta riservata finché non scegli «Apri alle persone autorizzate». Puoi cambiare le scelte fino all’approvazione.';
    }
    if (csvCard) $('approve').textContent='Approva e pubblica';
    const zero=items.some(item=>(!item.card.meaningReview || item.article.matchesAccess()) && noPublicColumns(item));
    $('zeroPublic').className=zero ? 'warnings' : ''; $('zeroPublic').hidden=!zero;
    $('zeroPublic').textContent=zero ? zeroMessage : '';
    describeApproval(items);
    $('reject').classList.toggle('danger',csv);
    const personal=$('personalReject');
    personal.hidden=!((csvCard?.columnAccess || csvCard?.meaningReview) && csvCard.personalWarnings && canApprove({card:csvCard}));
    ThsSession.limit(personal,busy || personal.hidden || items[0].stale || !!items[0].pendingDecision || !!(csvCard.meaningReview && items[0].editing));
    /* discovery */ if (items.some(i=>i.article?.meanings?.discovery?.locked())) {
      /* discovery */ for (const id of ['changes','reject','personalReject']) ThsSession.limit($(id),true);
      /* discovery */ $('refresh').disabled=true;
    /* discovery */ }
    personal.onclick=()=>{
      if (busy || personal.disabled) return;
      clearTimeout(accessTimer);
      items[0].editing=false;
      decide('reject',true);
    };
    ThsSession.limit($('complete'),!items.length || !items.every(canComplete));
    ThsSession.limit($('resume'),!items.length || !items.every(canResume));
    ThsSession.limit($('budget'),!items.length || !items.every(canBudget));
    guide(items,reason);
  }
  function guide(items,reason) {
    const turn=ThsSession.turn;
    if (!turn) return;
    if (busy) return turn(items.some(item=>item.editing)?'checking':cards.size?'saving':'reading');
    const item=items[0] || cards.values().next().value;
    if (!item) return turn(restoringMeanings?'checking':readFailure);
    const {card,article}=item, state=card.onboardingState;
    if ([...cards.values()].some(entry=>entry.unverified)) return turn(readFailure);
    if (card.status==='INVALIDATED' || state==='SUPERSEDED') return turn('stale');
    if (item.stale || state==='STALE' || card.status==='STALE') return turn('stale');
    if (card.status==='EXPIRED' || ['OPEN','CREATED'].includes(card.status) && expired(card)) return turn('expired');
    if (item.stopped || item.paused) return turn('unknown');
    if (item.waitTerms) return turn('checking','Verifico i significati nel registro.');
    if (!card.csvPractice && activationPending(card))
      return turn('checking','Verifico l’attivazione della fonte.');
    if (card.csvPractice && card.status==='CONFIRMED' && card.progress?.next?.action==='POLL')
      return turn('loading','Pubblicazione in corso'+(card.decision?.actor?' · Avviata da '+card.decision.actor+moment(card.decision.at):'')+'.');
    if (state==='VISIBLE') return turn('published',null,article.publishedLink?.hidden ? null : article.publishedLink);
    if (csvStopped(state)) return turn('blocked',csvMessage(card.progress?.next?.userMessage));
    if (['CANCELLED','CANCELED','REVOKED'].includes(state)) return turn('cancelled');
    if ([state,card.status].includes('REJECTED')) return turn('rejected');
    if ([state,card.status].includes('CHANGES_REQUESTED')) return turn('changes');
    if (['CANCELLED','CANCELED','REVOKED'].includes(card.status)) return turn('cancelled');
    if (card.status==='DECIDED') return turn('approved');
    if (card.lifecycleStatus==='ACTIVE' || state==='ACTIVE') return turn('done');
    if (card.reviewBatchId && card.kind!=='REVIEW_BATCH' && uuid.test(card.reviewBatchId))
      return turn('terms','Premi «Apri la revisione del lotto».',()=>article.querySelector('a[href^="?challenge="]'));
    if (card.progress?.activationProgress?.humanBudgetGrantAvailable && item.reason && ThsSession.limited($('budget')))
      return turn('recovery','Scrivi il motivo, poi premi «'+$('budget').textContent+'».',item.reason);
    /* discovery */ if (article.meanings?.discovery?.locked() && !item.editing) return turn('choices','Puoi preparare le altre scelte mentre aggiorno la proposta.');
    if (item.editing || item.pendingDecision || restoringMeanings)
      return turn('checking',reason.build ? 'Verifico le scelte. '+reason.text : null);
    if (article.meanings?.rows.some(r=>r.review) && reason.build)
      return turn('choices',reason.text,()=>{ reason.build(); return $('column-'+reason.ordinal); });
    if (article.meanings?.confirmChoices && !ThsSession.limited(article.meanings.confirmChoices))
      return turn('choices',reason,article.meanings.confirmChoices);
    if (semantic && !item.checkbox) {
      if (!item.updateBatch) turn('unknown');
      return;
    }
    if (semantic && !items.length) return turn('review','Seleziona la proposta, poi premi «'+$('approve').textContent+'».',item.checkbox);
    for (const id of ['complete','resume','budget','changes','approve']) {
      const field=$(id);
      if (id==='approve' && card.csvPractice && !ThsSession.limited(field))
        return turn('review','Con «Approva e pubblica» avvii subito la pubblicazione.',$('publicationSummary'));
      if (!field.hidden && !ThsSession.limited(field)) return turn('review','Premi «'+field.textContent+'».',field);
    }
    if (!$('reject').hidden && !ThsSession.limited($('reject')) && approvalBlocked(card))
      return turn('review','Controlla il motivo del blocco. Puoi rifiutare la proposta.',$('reject'));
    if (card.csvPractice && card.progress?.next?.action==='BLOCKED') return turn('blocked');
    if (card.csvPractice && !Object.hasOwn(csvStates,state)) return turn('unknown');
    if (card.status==='CONFIRMED' || state==='APPROVED') return turn('approved');
    if (!canApprove(item)) return turn('unknown');
    if (approvalBlocked(card) && !article.meanings?.recordProblem && !reason.build)
      return turn('blocked');
    const target=()=>{
      if (reason.build) { reason.build(); return $('column-'+reason.ordinal); }
      if (reason==='Applica le scelte sulle righe prima di approvare.') return $('row-apply');
      if (item.replacement?.checked===false) return item.replacement;
      return article.querySelector('input:enabled,select:enabled,button:enabled') || article;
    };
    const step=reason.text || reason;
    turn('choices',article.meanings?.recordProblem ? step : step+' Poi premi «'+$('approve').textContent+'».',target);
  }
  function schemaComparison(comparison, article) {
    element('h3', 'Confronto dello schema della collezione', article);
    const table = element('table', '', article);
    table.className = 'schema-comparison';
    const head = element('tr', '', table);
    for (const label of ['Elemento', 'Pubblicazione attiva', 'Schema osservato']) element('th', label, head);
    const aspects = {schemaVersion:'Versione', fieldsSha256:'Impronta dei campi', key:'Chiave', geometry:'Geometria',
      bootstrap:'Primo caricamento', deletions:'Cancellazioni', recoveryWindow:'Finestra di recupero'};
    const value = item => item && typeof item === 'object' ? JSON.stringify(item) : item;
    for (const [key,label] of Object.entries(aspects)) {
      const row = element('tr', '', table);
      const changed = key === 'key' && comparison.keyChanged || key === 'geometry' && comparison.geometryChanged;
      element('th', changed ? label + ' modificata' : label, row);
      element('td', value(comparison.active[key]), row);
      element('td', value(comparison.observed[key]), row);
    }
    for (const field of comparison.differences) {
      const row = element('tr', '', table);
      const changes = {ADDED:'aggiunto',REMOVED:'rimosso',TYPE_CHANGED:'tipo modificato',
        NULLABILITY_CHANGED:'nullabilità modificata',GEOMETRY_CHANGED:'ruolo geometrico modificato'};
      element('th', field.field + ' · ' + field.changes.map(change => changes[change] || change).join(', '), row);
      detail('Campo e mapping attivi', {schema:field.before, mapping:field.previousMapping}, element('td', '', row));
      detail('Variazione, mapping proposto e provenienza',
        {variazioni:field.changes, schema:field.after, mapping:field.proposedMapping, provenienza:field.provenance},
        element('td', '', row));
    }
    element('p', 'Posizione congelata · ' + comparison.frozenCheckpointRef, article);
    if (comparison.positionExpiresAt) element('p', 'Scadenza della posizione · ' + comparison.positionExpiresAt, article);
    if (comparison.retiredProperties.length) detail('Proprietà da ritirare', comparison.retiredProperties, article);
    if (comparison.provenanceMappings.mappings) detail('Colonne di provenienza', comparison.provenanceMappings.mappings, article);
  }
  /** What a new file changes in the published list. Returns the box to tick when nothing of the old list is in it. */
  function listVersion(card,article) {
    const {mode,counts,uncertain,confirmReplacement}=card.listVersion;
    if (mode!=='REPLACE') return null;
    const section=element('section','',article), title=element('h3','Che cosa cambia nell’elenco pubblicato?',section);
    title.id='list-version-title';
    section.setAttribute('aria-labelledby',title.id);
    const list=element('ul','',section), row=(count,one,many)=>{ if (count) element('li',count===1?'1 '+one:count+' '+many,list); };
    row(counts.new,'oggetto nuovo','oggetti nuovi');
    row(counts.recognized,'oggetto già presente, che resta con i dati di questo file','oggetti già presenti, che restano con i dati di questo file');
    row(counts.returned,'di questi era cessato e torna attivo','di questi erano cessati e tornano attivi');
    row(counts.ceased,'oggetto non c’è più in questo file e risulterà cessato. La sua storia resta','oggetti non ci sono più in questo file e risulteranno cessati. La loro storia resta');
    row(counts.kept,'oggetto resta com’è, perché la sua riga è ferma o non si può escludere che ci sia','oggetti restano come sono, perché la loro riga è ferma o non si può escludere che ci siano');
    row(counts.heldRows,'riga ferma, che non entra','righe ferme, che non entrano');
    if (uncertain) element('p',uncertain===1
      ? 'Per 1 oggetto una riga ferma potrebbe riguardarlo. Non viene cessato.'
      : 'Per '+uncertain+' oggetti una riga ferma potrebbe riguardarli. Non vengono cessati.',section);
    element('p','L’elenco di oggi resta consultabile finché quello nuovo non è pronto.',section);
    if (!confirmReplacement) return null;
    element('p','Nessun oggetto dell’elenco pubblicato è in questo file. Se è un altro elenco, non approvare e crealo come elenco distinto.',section).className='warnings';
    if (!canApprove({card})) return null;
    const label=element('label','',section), box=document.createElement('input');
    box.type='checkbox';
    box.id='confirm-replacement';
    label.append(box);
    element('span','Sì, sto sostituendo l’elenco con uno completamente diverso.',label);
    return box;
  }
  function render(id, response) {
    const card = response.card;
    let reason;
    const flags = [];
    if (card.challenge_id !== id) throw new Error('La risposta non appartiene alla revisione richiesta.');
    const article = document.createElement('article'); article.className = 'card';
    if (semantic && (card.kind === 'REVIEW_BATCH' || card.reviewBatchId)) {
      const review = {...response, article};
      if (card.kind === 'REVIEW_BATCH') renderBatch(review);
      else {
        semanticSummary(card, article, false);
        element('p', 'Questa proposta si decide nella revisione del lotto', article);
        if (uuid.test(card.reviewBatchId)) element('a', 'Apri la revisione del lotto', article).href = '?challenge=' + card.reviewBatchId;
      }
      mountReview(id, review);
      if (review.fields?.length) {
        ThsSession.bind(JSON.stringify([id, card.target_content_hash, card.status, card.items.map(row => [row.position,row.revision_id])]), review.fields);
      }
      return;
    }
    if (card.fileExpiry) element('p',card.fileExpiry.note,article).className = card.fileExpiry.phase === 'NOTICE' ? 'warnings' : '';
    /* references */ if (!semantic && card.csvPractice && card.status==='CREATED' && globalThis.ReferenceReview) void ReferenceReview.mount(article,response);
    /* references */ if (!semantic && card.csvPractice && card.status==='CONFIRMED' && globalThis.ReferenceReview) element('a','Controlla i collegamenti fra elenchi',article).href='/trusted-human/onboarding/references/?practice='+encodeURIComponent(card.onboarding_version_id);
    if (card.csvPractice) csvOutcome(card,article,response);
    const replacement=card.csvPractice && card.listVersion ? listVersion(card,article) : null;
  // BEGIN CSV VERSION
    if(card.csvPractice && card.listVersion?.mode==='REPLACE' && card.status==='CREATED') {
      const id=card.onboarding_version_id, revision=card.rowModel?.revision;
      if(uuid.test(id) && Number.isInteger(revision)) {
        csvPages(article,response,id,revision);
        const link=element('a','Conferma colonne rinominate',article);
        link.href='?view=rename&practice='+id+'&revision='+revision;
      }
    }
  // END CSV VERSION
    if (semantic) semanticSummary(card, article);
    else if (card.reviewSnapshot) reviewCard(card,article,flags);
    else {
      element('h2', card.source_name || card.source_id, article);
      element('p', `Fonte dati · ${card.source_id}`, article);
      if (missingFileSnapshot(card)) element('p','La tabella completa del proprietario non è disponibile. Aggiorna la scheda prima di approvare.',article).className = 'warnings';
    }
    if (card.schemaComparison) schemaComparison(card.schemaComparison, article);
    const states = {IN_REVIEW:'in revisione', APPROVED:'approvata', ACTIVE:'attiva', REJECTED:'rifiutata', CHANGES_REQUESTED:'modifiche richieste', SUPERSEDED:'sostituita', REVOKED:'revocata'};
    const state = semantic ? card.lifecycleStatus || card.status : card.reviewSnapshot || envelopeBlock(card) ? states[card.onboardingState] || card.onboardingState : card.onboardingState;
    if (!card.csvPractice) element('p','Stato: ' + state,article).className = 'state';
    if (card.progress?.reviewFeedback?.length) {
      element('h3','Modifiche richieste all’agente',article);
      for (const note of card.progress.reviewFeedback) element('p',sectionNames[note.section] + ' ' + targetName(card,note.section,note.target) + ' · ' + (note.comment || 'segnalato senza commento'),article);
    }
    if (!card.meaningReview && (card.status === 'EXPIRED' || expired(card) && ["CREATED", "OPEN"].includes(card.status))) element('p',expiredReview,article);
    if (!semantic && !card.meaningReview && card.status === 'INVALIDATED') element('p',staleReview,article).className = 'warnings';
    if (semantic) {
      if (canComplete({card})) element('p','Per pubblicare, seleziona la proposta approvata e premi «Pubblica le proposte approvate».',article);
      const definition = card.definition_json || {};
      detail('Definizione, ambito e vincoli', definition, article);
      if (card.interchangeSnapshot) detail('Contenuto semantico esatto', card.interchangeSnapshot, article);
    } else if (card.csvPractice) {
      if (!card.meaningReview && (canApprove({card}) || card.status === 'INVALIDATED') && card.termVerification !== 'COMPLETE') showTermIssues(card,article);
    } else if (envelopeBlock(card)) {
      article.querySelector('h2').after(blockedPublication(card));
    } else {
      const config = card.configuration || {}, mapping = config.semanticMapping || {};
      if (card.termVerification !== 'COMPLETE') {
        showTermIssues(card,article);
      }
      if (!card.reviewSnapshot) {
      element('h3', 'Classi di destinazione', article);
      for (const target of mapping.targetClasses || []) {
        element('h3', termLabel(card,target.classIri) + ' · ' + target.classIri, article);
        if (target.category) {
          element('p', `Vocabolario: ${target.category.schemeIri}`, article);
          element('p', `Categoria: ${target.category.conceptIri}`, article);
        } else element('p', 'Categoria assente', article);
      }
      const rows = mapping.propertyMappings || [];
      const labels = new Map((config.dataAccessPolicies || []).filter(p => p.scope === 'PROPERTY').map(p => [p.target, p.label]));
      element('h3', 'Campi inclusi e corrispondenze', article);
      const table = document.createElement('table'), head = document.createElement('tr');
      for (const name of ['Campo della fonte', 'Proprietà', 'Trasformazione', 'Etichetta di accesso']) element('th', name, head);
      table.append(head);
      const appendField = (field, property, transform) => {
        const tr = document.createElement('tr');
        for (const value of [field, property && termLabel(card,property) + ' · ' + property, transform, labels.get(property) || labels.get(field)]) element('td', value, tr);
        if (mapping.sourceType?.typeCode!=='COLLECTION') columnAudience(tr.lastElementChild);
        table.append(tr);
      };
      for (const row of rows) appendField(row.sourceField, row.targetPropertyIri, readerText(row.transform,row.transformParams,row.valueMap));
      const mapped = new Set(rows.map(row => row.sourceField));
      const projection = config.extractionProfile?.projection?.[mapping.sourceType?.typeCode || 'FILE'] || [];
      for (const field of projection) if (!mapped.has(field)) appendField(field, null, null);
      article.append(table);
      const iris = new Set([...(mapping.targetClasses || []).map(row => row.classIri), ...rows.map(row => row.targetPropertyIri)]);
      if (iris.size) {
        element('h3','Riferimenti semantici',article);
        const list = element('ul','',article), warnings = [];
        list.className = 'review-items';
        for (const iri of iris) semanticReference(card,iri,element('li','',list),warnings);
        showWarnings(warnings,article);
      }
      element('h3', 'Campi esclusi', article);
      const excluded = (card.newColumns || []).filter(item => item.decision === 'EXCLUDE');
      if (!excluded.length) element('p', 'La scheda della fonte non elenca campi esclusi.', article);
      for (const item of excluded) element('p', `${item.column} · Nessuna proprietà pubblicata · Accesso: ${item.accessLabel || 'non indicato'}`, article);
      }
      if (mapping.compositions?.length || mapping.propertyMappings?.some(p => p.transform && p.transform !== 'IDENTITY'))
        element('p','Con i lettori diversi da IDENTITY, una cella vuota o di soli spazi dà un valore assente. Un componente obbligatorio deve avere un valore.',article);
      compositionsView(mapping,config.semanticReferenceBindings,article);
      if (card.newColumns?.length) {
        element('h3', 'Decisioni sulle colonne nuove', article);
        const decisions = document.createElement('table'), header = document.createElement('tr');
        for (const label of ['Colonna nuova', 'Decisione', 'Effetto sulla proiezione']) element('th', label, header);
        decisions.append(header);
        for (const item of card.newColumns) {
          const row = document.createElement('tr');
          element('td', item.column, row);
          element('td', item.decision, row);
          const effect = element('td', item.decision === 'EXCLUDE' ? 'Conservata solo nel file' :
            termLabel(card,item.mapping.propertyIri) + ' · ' + item.mapping.propertyIri, row);
          if (item.decision === 'MAP') detail('Trasformazione e regole', item.mapping, effect);
          decisions.append(row);
        }
        article.append(decisions);
      }
      detail('Identità delle righe e classificazione di accesso', { sourceObjectIdentityPolicy: config.sourceObjectIdentityPolicy, dataAccessPolicies: config.dataAccessPolicies }, article);
      detail('Confronto con gli oggetti esistenti e materializzazione', config.extractionProfile?.runtime?.udp, article);
      if (card.publicationEffects) {
        element('h3', 'Effetto della nuova pubblicazione', article);
        element('p', card.publicationEffects.description, article);
        detail('Versione di partenza della revisione', card.revisionBase, article);
        if (card.assetRef) detail('Nuovo file e profilo da approvare', card.assetRef, article);
      }
      const {semanticReviewTerms, ...configuration} = config;
      if (Array.isArray(configuration.semanticReferenceBindings))
        configuration.semanticReferenceBindings = configuration.semanticReferenceBindings.map(pinnedReference);
      detail('Configurazione da approvare', configuration, article);
      const activation = card.progress?.activationProgress;
      if (card.progress?.installMessage) element('p', card.progress.installMessage, article);
      if (activation?.readiness_phase === 'BLOCKED' && card.onboardingState === 'APPROVED')
        article.querySelector('h2').after(blockedReadiness(card, activation));
      if (activation) detail('Avanzamento delle verifiche e tentativi disponibili', activation, article);
      if(activation?.budgetExhausted && card.onboardingState === 'APPROVED') {
        element('p', 'Il tempo o i tentativi disponibili per le verifiche sono terminati. La configurazione resta approvata.', article);
        if(card.progress.activationProgress.humanBudgetGrantAvailable === true) {
          element('p', `Puoi concedere fino a 3 nuovi tentativi entro 15 minuti. I ${card.progress.activationProgress.cumulativeAttempts} tentativi già registrati e lo storico restano conservati. Poi potrai scegliere separatamente “Verifica e attiva”, che può pubblicare la configurazione e avviare un’acquisizione.`, article);
          const label = document.createElement('label'); element('span', 'Motivo della nuova concessione (10–500 caratteri, senza credenziali)', label);
          reason = document.createElement('textarea'); reason.maxLength = 500; reason.rows = 3;
          if (card.progress.activationProgress.reconciledBudgetReason)
            reason.value = 'Ripetere le verifiche della dipendenza entro i limiti indicati.';
          if (card.progress.activationProgress.reconciledBudgetReason === 'ONB_READINESS_INTERRUPTED')
            reason.value = 'Ripetere le verifiche dopo il tentativo interrotto senza pubblicazione.';
          if (card.progress.activationProgress.reconciledBudgetReason === 'ONB_UDP_IDENTITY_PREFLIGHT_REQUIRED')
            reason.value = 'Richiedere una nuova prova UDP per la configurazione approvata.';
          if (card.progress.activationProgress.reconciledBudgetReason === 'ONB_READINESS_DEPENDENCY_403')
            reason.value = 'Verificare di nuovo le autorizzazioni correnti della dipendenza.';
          reason.oninput = controls; label.append(reason); article.append(label);
        } else if (activation.readiness_phase !== 'BLOCKED') element('p', 'Occorre riconciliare lo stato prima di concedere altri tentativi.', article);
      }
      if (card.progress?.provenancePublicationBlocked) element('p', 'La pubblicazione con provenienza di riga richiede l’abilitazione in Ingestion e UDP.', article);
      if (canComplete({card}) && !card.progress?.ingestionCompatibilityObserved) element('p', 'Approvazione registrata. “Verifica e attiva” controlla la configurazione con Ingestion e confronta l’identità con gli oggetti esistenti prima di attivare.', article);
    }
    if (!card.meaningReview) detail('Riferimenti della revisione', { challenge: id, version: card.onboarding_version_id || card.revision_id, hash: card.configuration_hash || card.target_content_hash, expiresAt: card.expires_at }, article);
    const label = document.createElement('label'), checkbox = document.createElement('input'); checkbox.type = 'checkbox';
    if (semantic) {
      label.append(checkbox); element('span', 'Ho esaminato questa proposta e la seleziono per la decisione.', label); article.append(label);
    }
    const intent = document.createElement('output'); intent.hidden = true; article.append(intent);
    intent.oninput = () => { intent.hidden = !intent.value; };
    let consent;
    if (!semantic && card.csvPractice && card.status === 'CREATED') {
      const limit = element('label', 'Scadenza del consenso (ora locale, lascia vuoto per nessuna scadenza)', article);
      consent = document.createElement('input');
      consent.type = 'datetime-local';
      if (card.meaningReview) consent.id='meaning-consent';
      limit.append(consent);
    }
    mountReview(id, { card, consent, replacement, csrfHeader: response.csrfHeader, csrfToken: response.csrfToken, checkbox, article, reason, intent, flags });
    checkbox.onchange = controls;
    const fields = [intent, ...flags.flatMap(flag => [flag.box,flag.comment,flag.share].filter(Boolean))];
    if (consent) fields.push(consent);
    if (replacement) {
      replacement.onchange = controls;
      fields.push(replacement);
    }
    if (semantic) fields.push(checkbox);
    if (reason) fields.push(reason);
    ThsSession.bind(JSON.stringify([id, card.target_content_hash || card.configuration_hash, card.status, card.lifecycleStatus,
      card.lockVersion, card.progress?.activationProgress?.readiness_generation, card.termReviewFingerprint]), fields);
  }
  const activationFollow=ThsSession.observe?.(ids[0]);
  function activationPending(card) {
    if (semantic || card.csvPractice || card.status!=='CONFIRMED' || card.onboardingState!=='APPROVED') return false;
    const progress=card.progress?.activationProgress;
    return card.progress?.next?.action==='POLL' || Date.parse(progress?.readiness_lease_until)>Date.now() ||
      Date.parse(progress?.readiness_next_at)>Date.now();
  }
  function mountReview(id, review) {
    const previous = cards.get(id);
    /* discovery */ previous?.article?.meanings?.discovery?.stop();
    if (previous) previous.article.replaceWith(review.article);
    else $('cards').append(review.article);
    cards.set(id, review);
    watchExpiry();
    if (!semantic && !review.card.csvPractice && activationFollow)
      review.paused=activationFollow(activationPending(review.card),'Verifico l’attivazione della fonte.')===false;
    if (!semantic && !review.card.meaningReview && canApprove(review) && termVerificationWaiting(review.card))
      waitForTerms(review);
    else termAttempts=0;
    if (review.card.csvPractice) followLoading(review);
  }

  let termAttempts=0, termTimer;
  function waitForTerms(item) {
    clearTimeout(termTimer);
    item.waitTerms=true;
    termTimer=setTimeout(()=>checkTerms(item),ThsSession.backoff?.(termAttempts++) || 5000);
  }
  async function checkTerms(item) {
    if (!item.waitTerms || busy || cards.get(item.card.challenge_id)!==item || !canApprove(item)) return;
    clearTimeout(termTimer);
    item.waitTerms=false;
    await refresh();
  }
  let loadingTimer;
  function followLoading(item) {
    clearTimeout(loadingTimer);
    const next=item.card.progress?.next;
    const scope='csv:'+item.card.challenge_id;
    if (item.card.status!=='CONFIRMED' || next?.action!=='POLL') {
      ThsSession.pollDelay?.(scope,null);
      return;
    }
    const delay=item.failures ? Math.max(item.retryAfter-Date.now(),ThsSession.backoff?.(item.failures-1) || 5000)
      : Math.max(5,Number(next.pollAfterSeconds) || 15)*1000;
    item.reads=(item.reads || 0)+1;
    const wait=ThsSession.pollDelay?.(scope,delay,Math.max(0,(item.retryAfter || 0)-Date.now()))
      ?? Math.max(delay,item.reads>=128?900000:0);
    loadingTimer=setTimeout(()=>readLoading(item),wait);
  }
  async function readLoading(item) {
    const id=item.card.challenge_id, current=()=>cards.get(id)===item && !busy;
    if (!current() || item.reading || item.stopped || item.retryAfter>Date.now()) return;
    clearTimeout(loadingTimer);
    item.reading=true;
    let response, card;
    try {
      response=await ThsSession.fetch(`api/${encodeURIComponent(id)}`,{signal:AbortSignal.timeout(30000),credentials:'same-origin',cache:'no-store',headers:{Accept:'application/json'}});
      if (response.ok) ({card}=await response.json());
    } catch { /* A lost reply is only a delay. */ }
    item.reading=false;
    if (!current()) return;
    if (response && !response.ok && !ThsSession.temporary(response.status) || response?.ok &&
        (card?.challenge_id!==id || card.configuration_hash!==item.card.configuration_hash)) {
      item.stopped=true;
      ThsSession.pollDelay?.('csv:'+id,null);
      return ThsSession.turn?.('unknown');
    }
    if (!card) {
      const after=response?.headers?.get('Retry-After');
      item.retryAfter=/^\d+$/.test(after)?Date.now()+Number(after)*1000:Date.parse(after)||0;
      item.failures=(item.failures || 0)+1;
      ThsSession.turn?.('retry');
    } else {
      item.failures=0;
    }
    if (card?.challenge_id===id && card.configuration_hash===item.card.configuration_hash) {
      item.card=card;
      item.article.showOutcome(card);
      controls();
    }
    followLoading(item);
  }
  if (!ThsSession.monitor) ThsSession.foreground?.(()=>{
    const item=cards.get(ids[0]);
    if (item?.waitTerms) return checkTerms(item);
    const job=item?.job;
    if (!item?.stopped && item?.editing && job?.read && !job.body && job.due>Date.now() && !(job.notBefore>Date.now())) {
      clearTimeout(meaningTimer);
      job.due=0;
      runMeaning(item,job);
    }
    if (item?.card.csvPractice && !item.stopped && item.card.status==='CONFIRMED' && item.card.progress?.next?.action==='POLL') {
      // A person returning to the tab resumes observation, never the decision.
      readLoading(item);
    }
  });
  let expiryTimer;
  function watchExpiry() {
    if (semantic) return;
    clearTimeout(expiryTimer);
    const item = cards.values().next().value;
    if (!item || item.card.status !== 'CREATED' || item.stale) return;
    const delay = Date.parse(item.card.expires_at) - Date.now();
    if (delay > 0) expiryTimer = setTimeout(() => {
      if (item.stale) return;
      if (!expired(item.card)) return watchExpiry();
      if (item.card.meaningReview) {
        if (!item.editing && !busy) readMeaning(item);
        return;
      }
      controls();
      status(expiredReview,true);
    }, Math.min(delay,2147483647));
  }
  // A published group can invalidate the old CSV card before the browser sees its reply.
  // Read only its private journal. Never create an intent or send another decision from here.
  async function resumeTermRefresh(id,error) {
    if (!error.csrfHeader || !error.csrfToken) return false;
    const url='api/'+id+'/term-plan';
    const get=async()=>{
      const reply=await (ThsSession.read || ThsSession.fetch)(url,{owner:'terms:'+id,cache:'no-store',credentials:'same-origin',redirect:'error'});
      return reply.ok ? reply.json() : null;
    };
    let p;
    try { p=await get(); } catch { return false; }
    if (p?.originalChallenge!==id || !['PUBLISHING','REFRESHING','DONE'].includes(p.state) && !p.targetStop) return false;
    async function resume(plan) {
      if (!plan || plan.originalChallenge!==id) return status('Riapri la pratica per ricontrollare le scelte.',true);
      if (plan.targetStop && uuid.test(plan.replacementChallengeId)) return location.replace('?challenge='+plan.replacementChallengeId);
      if (['CANCELLED','READY','PREPARING'].includes(plan.state)) return location.reload();
      if (plan.state==='DONE' && uuid.test(plan.replacementChallengeId)) {
        location.replace('?challenge='+plan.replacementChallengeId);
        return;
      }
      if (plan.reason && !['WAITING','LOGIN_REQUIRED'].includes(plan.reason)) return status(termProblem(plan.reason),true);
      if (plan.reason==='LOGIN_REQUIRED' && error.retriedLogin) return status(termProblem(plan.reason),true);
      if (plan.reason==='LOGIN_REQUIRED') error.retriedLogin=true;
      status(plan.awaitingCsv?csvWait:
        'Riprendo la verifica della decisione salvata. Puoi chiudere questa pagina.');
      const due=Date.parse(plan.busyUntil || plan.retryAt) || 0;
      const pending=ThsSession.pollDelay?.('terms:'+id,plan.awaitingCsv?5000:null);
      const delay=plan.awaitingCsv?(pending ?? 5000):Math.min(2147483647,Math.max(500,due-Date.now()));
      setTimeout(async()=>{
        if (cards.has(id)) return;
        try {
          if (plan.awaitingCsv || due>Date.now()) return resume(await get());
          const reply=await ThsSession.fetch(url+'/advance',{owner:'terms:'+id,method:'POST',credentials:'same-origin',redirect:'error',
            headers:{'Content-Type':'application/json',[error.csrfHeader]:error.csrfToken},
            body:JSON.stringify({contract:plan.contract,expectedVersion:plan.version,requestId:crypto.randomUUID()})});
          if ([401,403,404].includes(reply.status)) return status(termProblem(reply.status===401?'LOGIN_REQUIRED':'REVOKED'),true);
          return resume(reply.ok?await reply.json():await get());
        } catch { setTimeout(()=>resumeTermRefresh(id,error),5000); }
      },delay);
    }
    await resume(p);
    return true;
  }

  async function load(id) {
    const response = await (ThsSession.read || ThsSession.fetch)(`api/${encodeURIComponent(id)}`, { credentials: 'same-origin', cache: 'no-store', headers: { Accept: 'application/json' } });
    if (!response.ok) {
      const error = await ownerError(response, 'Revisione non disponibile');
      if (!semantic && response.status===412 && !cards.has(id) && staleError(error) &&
          await resumeTermRefresh(id,error)) return false;
      if (!semantic && response.status===412 && staleError(error) &&
          (error.verifying || error.stopped || uuid.test(error.replacementChallengeId))) {
        const job={id,actor:actorOf(response),attempts:1,due:0,edits:{},read:error.replacementChallengeId || id};
        busy=false;
        restoringMeanings=true;
        if (error.verifying || error.stopped) waitMeaning(null,job,response,error.stopped,error.verifying);
        else await runMeaning(null,job);
        return false;
      }
      const item = cards.get(id);
      if (item && staleError(error)) item.stale = true;
      throw error;
    }
    render(id, await response.json());
    cards.get(id).actor=actorOf(response);
    return true;
  }
  async function refresh() {
    if (restoringMeanings) return;
    const current=cards.get(ids[0]);
    /* discovery */ if (current?.article.meanings?.discovery?.locked()) return;
    if (current?.editing && !current.stopped) return;
    if (!busy && current?.card.meaningReview) {
      if (!current.editing) return readMeaning(current);
      return;
    }
    if (busy) return; busy = true; controls(); ThsSession.turn?.('reading');
    if (!semantic) {
      let journal;
      try { journal=sessionStorage.getItem(meaningSlot(ids[0])); } catch { /* Use the server draft. */ }
      if (journal) {
        try {
          const job=JSON.parse(journal);
          if (job.id!==ids[0] || !job.edits || !/^[a-f0-9]{64}$/.test(job.actor)) throw new Error();
          if (job.body) JSON.parse(job.body);
          busy=false;
          restoringMeanings=true;
          ThsSession.turn?.('checking');
          meaningStatus(null,job.polls && !job.failures?'Sto controllando le tue scelte':'Riprendo il controllo delle tue scelte.');
          return runMeaning(null,job);
        } catch { forgetMeaning(ids[0]); }
      }
      let saved;
      try { saved=sessionStorage.getItem(accessSlot(ids[0])); } catch { /* Read-only review remains available. */ }
      if (saved) {
        try { return await reconcileAccess(ids[0],JSON.parse(saved)); }
        catch { status('Verifica sospesa. Richiedi assistenza.',true); return; }
      }
    }
    try {
      for (const id of ids) if (!await load(id)) return;
      const item=cards.get(ids[0]);
      if (item?.card.meaningReview) {
        const {card}=item;
        const closed=meaningClosed(card);
        if (closed) return meaningStatus(item,closed);
        if (!canApprove(item) || termVerificationWaiting(card)) return readMeaning(item);
        if (!card.meaningReview.sameFile && canApprove(item) && !card.meaningReview.settled && item.article.meanings.ready()) return queueMeanings(item);
      }
      reviewStatus();
    }
    catch (error) {
      for (const item of cards.values()) item.unverified=true;
      if (staleError(error) && error.closed?.reason==='CURRENT') {
        readFailure='done';
        status(alreadyCurrent);
      } else {
        readFailure=staleError(error)?'stale':'unknown';
        status(staleError(error) ? closedReview(error) : error.message, true);
      }
    }
    finally { busy = false; controls(); ThsSession.idle?.(); }
  }
  function reviewStatus() {
    const hasBatch = semantic && [...cards.values()].some(item => !item.checkbox);
    status(selected().some(item=>item.card.csvPractice) ? 'Scheda della tabella aggiornata.' : hasBatch ? 'Scheda di revisione aggiornata.' : 'Esamina le proposte. Approvazione e pubblicazione o attivazione sono decisioni distinte.');
  }
  async function decide(action,personal=false) {
    const items = selected(); if (busy || !items.length) return;
    /* discovery */ if (items.some(i=>i.article?.meanings?.discovery?.locked())) return;
    if (action === 'resume' ? !items.every(canResume) : action === 'budget' ? !items.every(canBudget) : action === 'complete' ? !items.every(canComplete) : !items.every(canApprove)) return;
    const feedback = items.flatMap(item => item.flags.filter(flag => flag.box.checked)
      .map(flag => {
        const text=flag.comment.value.trim();
        return {section:flag.section,target:flag.target,...(flag.share?.checked && text ? {agentNote:text} : {comment:text})};
      }));
    if (['approve','reject'].includes(action) && feedback.length && !personal) return;
    if (action === 'approve' && items.some(item => item.termsNeedRefresh || item.replacement?.checked===false || approvalBlocked(item.card) || item.article?.matchesAccess?.()===false)) return;
    if (action === 'changes' && (!feedback.length || feedback.length > 128 || new Blob([JSON.stringify(feedback)]).size > 48*1024)) {
      status('Seleziona da 1 a 128 voci e mantieni il riscontro entro 48 KiB.',true); return;
    }
    busy = true; controls(); let completed = 0;
    if (personal) for (const item of items) {
      item.editing = true;
      item.pendingDecision = true;
      item.article.inert = true;
    }
    for (const item of items) item.intent.value = `Scelta da verificare dopo il nuovo accesso: «${$(action).textContent}».`;
    try {
      for (const item of items) {
        const card = item.card, id = card.challenge_id;
        const operation = semantic ? (action === 'complete' ? 'publish' : 'decision') : (action === 'resume' ? 'resume' : action === 'budget' ? 'budget' : action === 'complete' ? 'activate' : action === 'changes' ? 'changes' : action === 'approve' ? 'confirm' : 'reject');
        let body = semantic ? (operation === 'publish' ? { approvalDecisionId: card.approvalDecisionId, contentHash: card.target_content_hash } : { decision: action === 'approve' ? 'APPROVED' : 'REJECTED', expectedContentHash: card.target_content_hash }) : { configurationHash: card.configuration_hash, expectedVersion: card.lockVersion };
        if (!semantic && operation === 'confirm' && card.termReviewFingerprint)
          body.termReviewFingerprint = card.termReviewFingerprint;
        if (operation === 'confirm' && card.csvPractice) {
          if (!item.consent || !item.consent.validity.valid) throw new Error('CONSENT_INVALID');
          if (item.article?.shownLinks) body.shownLinkOrdinals=item.article.shownLinks;
          if (item.replacement) body.confirmReplacement=item.replacement.checked;
          body.consentExpiresAt = item.consent.value ? new Date(item.consent.value).toISOString() : null;
        }
        if (action === 'changes') body.reviewFeedback = feedback;
        if (operation === 'confirm' && card.comparisonFingerprint) body.comparisonFingerprint = card.comparisonFingerprint;
        if (action === 'budget') {
          const progress = card.progress.activationProgress;
          const slot = `ouf-readiness-budget:${id}:${card.configuration_hash}:${progress.readiness_generation}`;
          let key = sessionStorage.getItem(slot);
          if (!key) { key = crypto.randomUUID(); sessionStorage.setItem(slot, key); }
          body = { configurationHash: card.configuration_hash, expectedVersion: card.lockVersion,
            expectedGeneration: progress.readiness_generation, commandKey: key, reason: item.reason.value.trim(),
            maximumAttempts: 3, maximumElapsedSeconds: 900 };
        }
        if (operation === 'resume') Object.assign(body, { expectedGeneration: card.progress.activationProgress.readiness_generation, blockedCode: card.progress.activationProgress.readiness_last_code });
        const readinessAction = !semantic && ['activate','resume','budget'].includes(operation);
        if (readinessAction) item.needsRefresh = true;
        const response = await ThsSession.fetch(`api/${encodeURIComponent(id)}/${operation}`, { method: 'POST', credentials: 'same-origin', headers: { 'Content-Type': 'application/json', [item.csrfHeader]: item.csrfToken }, body: JSON.stringify(body) });
        if (!response.ok) {
          const conflict=card.csvPractice && response.status===409?await ownerError(response):null;
          if (conflict?.code==='CSV_FILE_CHANGED') {
            item.stale=true;
            return status('Il file è cambiato. Questa revisione richiede il file originale.',true);
          }
          if (card.meaningReview) {
            if (response.status===403) return stopMeaning(item,meaningJob(item));
            if (meaningInvalid(response)) {
              item.pendingDecision=false;
              item.editing=false;
              return meaningStatus(item,'Controlla e correggi le scelte prima di riprovare.',true);
            }
            if (meaningTemporary(response)) return reconcileMeaningDecision(item,response);
            const failure=conflict || await ownerError(response);
            if (failure.linksChanged) {
              meaningJob(item).linksChanged=true;
              return readMeaning(item);
            }
            if (failure.code === 'CSV_LOT_CAPACITY') {
              meaningJob(item).tooLarge=true;
              return readMeaning(item);
            }
            return reconcileMeaningDecision(item,response,failure.replacementChallengeId);
          }
          const error = conflict || await ownerError(response);
          if (staleError(error)) item.stale = true;
          if (error.linksChanged) {
            // An approval has no open choice left: only the limit of the consent is not in the card.
            if (await load(id)) {
              const current = cards.get(id);
              if (current.consent) current.consent.value = item.consent.value;
              status(linksChanged,true);
            }
            return;
          }
          if (error.code === 'CSV_LOT_CAPACITY') {
            if (await load(id)) status(tooLarge,true);
            return;
          }
          if (error.code === 'THS_REVIEW_TERMS_UNVERIFIED') {
            item.termsNeedRefresh = true;
            if (termVerificationWaiting(error.termVerification)) waitForTerms(item);
            showTermIssues(error.termVerification,item.article,item.card);
          }
          if (error.code === 'ONB_API_SCHEMA_COMPARISON_STALE' && uuid.test(error.replacementChallengeId || '')) {
            const url = new URL(location.href);
            url.searchParams.delete('challenges');
            url.searchParams.set('challenge', error.replacementChallengeId);
            location.assign(url);
            return;
          }
          if (readinessAction || error.code === 'ONB_PUBLICATION_ENVELOPE_TOO_LARGE') {
            if (await load(id).catch(() => false)) return status(error.message,true);
          }
          throw error;
        }
        if (card.meaningReview) forgetMeaning(id);
        const csvReply = card.csvPractice && ['confirm','changes'].includes(operation) ? await response.json().catch(() => null) : null;
        const csvConfirmation = operation === 'confirm' ? csvReply : null;
        // Nothing was decided: the same content has been published in the meantime.
        if (csvReply?.state === 'HELD') {
          if (card.meaningReview) return readMeaning(item);
          await load(id).catch(() => { item.stale = true; });
          status(csvReply.message || 'La pratica è ferma.', true);
          return;
        }
        if (card.meaningReview) {
          if (operation==='confirm' && csvConfirmation?.state!=='APPROVED') return reconcileMeaningDecision(item,response);
          return readMeaning(item);
        }
        if (csvConfirmation?.state === 'STALE') {
          item.stale = true;
          status((csvConfirmation.message || 'La configurazione richiede modifiche.') +
            ' Torna alla chat per rettificare la proposta e preparare una nuova scheda.', true);
          await load(id).catch(() => {});
          return;
        }
        await load(id);
        if (semantic && action === 'approve') {
          const updated = cards.get(id);
          if (canComplete(updated) && updated.card.target_content_hash === card.target_content_hash
              && updated.actor === item.actor && updated.checkbox)
            updated.checkbox.checked = true;
        }
        if (card.csvPractice && operation === 'confirm' && csvConfirmation?.state !== 'APPROVED') {
          throw new Error('Esito della conferma non verificato');
        }
        completed++;
      }
      status(items.every(item=>item.card.csvPractice) ? ({
        approve:'Configurazione approvata.',
        changes:'Richiesta di modifica registrata. Torna alla chat per ricevere la nuova proposta.',
        reject:personal?'Pratica rifiutata. Usa un file senza dati personali o segui il percorso dedicato.':
          'Proposta rifiutata. Questa revisione non verrà utilizzata.'
      })[action] : action === 'resume' ? 'Ripresa registrata. Per proseguire scegli “Verifica e attiva”.' :
        semantic && action === 'approve' && selected().length && selected().every(canComplete)
          ? `${completed} decisioni registrate. Ora puoi premere «Pubblica le proposte approvate».`
          : `${completed} decisioni registrate. Puoi tornare alla chat per proseguire.`);
    } catch (error) {
      if (items[0].card.meaningReview) return reconcileMeaningDecision(items[0]);
      if ([401,403,404,410].includes(error.httpStatus)) {
        for (const item of items) item.unverified=true;
        readFailure=error.httpStatus===410?'expired':'unknown';
      }
      if (ThsSession.refresh && (['TypeError','TimeoutError','SyntaxError'].includes(error.name) || ([409,412].includes(error.httpStatus) || ThsSession.temporary(error.httpStatus)) && !staleError(error) && error.code!=='THS_REVIEW_TERMS_UNVERIFIED')) {
        for (const item of items) item.unverified=true;
        readFailure='unknown';
        ThsSession.turn('unknown');
        busy=false;
        await ThsSession.refresh();
        if (ThsSession.state==='person') status('Stato riletto dopo la risposta incerta. Controlla la scheda, nessun invio viene ripetuto automaticamente.');
        return;
      }
      if (staleError(error)) status(closedReview(error),true);
      else if (error.code==='THS_REVIEW_TERMS_UNVERIFIED')
        status(termVerificationWaiting(error.termVerification)
          ? 'La verifica dei termini riprenderà da sola.'
          : 'La verifica dei termini è cambiata. Leggi i motivi nella scheda e torna alla chat per proseguire.',true);
      else if (items.some(item=>item.card.csvPractice)) status("Non è stato possibile verificare l’esito. Aggiorna lo stato prima di ripetere la decisione.",true);
      else status(`${error.message} Decisioni già confermate in questa operazione: ${completed}. Aggiorna lo stato; nessun invio viene ripetuto automaticamente.`, true);
    } finally { busy = false; controls(); ThsSession.idle?.(); }
  }
  $('title').textContent = semantic ? 'Rivedi e pubblica la semantica' : 'Rivedi e attiva la fonte';
  $('approve').textContent = semantic ? 'Approva le proposte selezionate' : 'Approva la configurazione';
  $('complete').textContent = semantic ? 'Pubblica le proposte approvate' : 'Verifica e attiva la fonte approvata';
  $('resume').hidden = semantic; $('resume').onclick = () => decide('resume');
  $('changes').hidden = semantic; $('changes').onclick = () => decide('changes');
  $('budget').hidden = semantic;
  $('budget').onclick = () => decide('budget');
  // A press must start and finish on the same enabled card. Leave pointer and assistive clicks native.
  let approvalKey=null;
  const approve=$('approve');
  const cancelPress=()=>{ approvalKey=null; };
  approve.onblur=cancelPress;
  document.addEventListener?.('visibilitychange',cancelPress);
  window.addEventListener?.('blur',cancelPress);
  approve.onkeydown=event=>{
    if (!['Enter',' '].includes(event.key)) return;
    event.preventDefault();
    if (!event.repeat && !busy && !approve.disabled && !document.hidden && document.activeElement===approve)
      approvalKey={key:event.key,card:selected()[0]?.card};
  };
  approve.onkeyup=event=>{
    if (!['Enter',' '].includes(event.key)) return;
    event.preventDefault();
    const press=approvalKey;
    cancelPress();
    if (press?.key===event.key && press.card===selected()[0]?.card && !busy && !approve.disabled &&
        !document.hidden && document.activeElement===approve) approve.click();
  };
  $('approve').onclick = () => {
    if ($('approve').disabled) return;
    if (selected().some(noPublicColumns) &&
        !confirm(zeroMessage+' Vuoi approvare comunque?')) return;
    return decide('approve');
  };
  $('complete').onclick = () => decide('complete'); $('reject').onclick = () => decide('reject'); $('refresh').onclick = ThsSession.refresh || refresh;
  if (flow==='onboarding' && params.size===1 && uuid.test(params.get('practice'))) refusedRows(params.get('practice').toLowerCase());
  else if (!semantic && !params.has('challenge') && !params.has('challenges')) {
    ThsSession.turn?.('done','Accesso effettuato. Apri il collegamento alla richiesta.');
    $('title').textContent = 'Accesso effettuato';
    status('Accesso effettuato: apri il link della richiesta da approvare');
    for (const id of ['intro','refresh','actions']) $(id).hidden = true;
    document.querySelector('.note').hidden = true;
  } else if (!['onboarding', 'semantic'].includes(flow) || ids.length > (semantic ? 21 : 1) || new Set(ids).size !== ids.length || !ids.every(id => uuid.test(id))) { ThsSession.turn?.('unknown'); status('Apri il collegamento di revisione fornito dalla chat.', true); }
  else {
    ThsSession.monitor?.(async()=>{
      // A polling result alone cannot authorize previously cached values or rows.
      if (pendingAccess && !pendingAccess.pending.stopped) {
        const {id,pending,item}=pendingAccess;
        await ThsSession.waitUntil(pending.due);
        return reconcileAccess(id,pending,item);
      }
      const item=cards.get(ids[0]);
      /* discovery */ if (item?.article?.meanings?.discovery?.locked() && !item.editing) return readMeaning(item);
      if (item?.editing && item.job && !item.stopped) {
        const job=item.job;
        await ThsSession.waitUntil(job.due);
        job.read ??= job.id;
        job.recheck=true;
        return runMeaning(item,job);
      }
      for (const id of ids) if (!await load(id)) return;
      controls();
      if (!cards.get(ids[0])?.card.meaningReview) reviewStatus();
    },{busy:()=>busy && !pendingAccess,suspend(status){
      if (status) pendingSearch=null;
      clearTimeout(accessTimer);
      clearTimeout(meaningTimer);
      clearTimeout(termTimer);
      clearTimeout(loadingTimer);
      for (const book of valueBooks.values()) clearTimeout(book.timer);
      for (const book of rowBooks.values()) { clearTimeout(book.timer); book.view=null; }
      valueBooks.clear();
      rowBooks.clear();
    }});
    refresh();
  }
})();

