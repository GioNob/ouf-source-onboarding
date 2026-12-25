'use strict';
(() => {
  const byId = id => document.getElementById(id);
  const practice = new URLSearchParams(location.search).get('practice');
  const more = byId('more'), rows = byId('rows'), head = byId('head');
  const messages = {
    400: 'La richiesta non è valida. Riapri il collegamento della pratica.',
    401: 'Sessione scaduta. Accedi di nuovo.',
    403: 'Non hai il permesso di leggere questi dati.',
    404: 'Nessun dato leggibile per questa pratica.',
    409: 'I dati sono stati sostituiti nel frattempo. Riapri la pratica per vedere quelli aggiornati.',
    422: 'Questa riga è troppo grande per la pagina. Riprovare non serve. I dati restano pubblicati.',
    503: 'Il servizio non è disponibile. Riprova più tardi.'
  };
  let cursor, identity, verified, loading=false, linkedPage=false;
  function child(parent, tag, text) {
    const node=document.createElement(tag);
    if (text!==undefined) node.textContent=text;
    parent.append(node);
    return node;
  }
  // A cell carries names only for the values recognised in an official vocabulary.
  function showValue(node, cell) {
    if (!cell?.names) {
      node.textContent = Array.isArray(cell) ? cell.join('\n') : cell ?? '';
      return;
    }
    const names = new Map(cell.names.map(name => [name[0], name]));
    for (const value of [].concat(cell.value)) {
      const name = names.get(value);
      if (!name) {
        child(node, 'div', value);
        continue;
      }
      const line = child(node, 'div');
      const label = child(line, 'span', name[1]);
      if (name[2]) label.lang = name[2];
      child(line, 'small', 'Riferimento: ' + value);
    }
  }
  function showObjects(list,objects,headings) {
    let first;
    for (const properties of objects) {
      const item=child(list,'li');
      first??=item;
      const fields=child(item,'dl');
      for (const [label,value] of properties) {
        child(fields,'dt',headings?headings[label]:label);
        showValue(child(fields,'dd'),value);
      }
    }
    return first;
  }
  function waitUntil(response) {
    const after=response.headers?.get('Retry-After');
    if (!after) return 0;
    return /^\d+$/.test(after)?Date.now()+1000*Number(after):Date.parse(after)||0;
  }
  let resumeAt=0;
  function waiting() {
    if (Date.now()>=resumeAt) return false;
    const seconds=Math.ceil((resumeAt-Date.now())/1000);
    byId('status').textContent='Caricamento in pausa. Riprova tra '+seconds+' secondi.';
    return true;
  }
  function showGroup(cell,group,row,headings) {
    const title=child(cell,'h3',group.title);
    const list=child(cell,'ol');
    showObjects(list,group.objects,headings);
    if (!group.nextCursor) return;
    const button=child(cell,'button','Mostra altri');
    button.type='button';
    button.setAttribute('aria-label','Mostra altri elementi di '+group.title+' per la riga '+row);
    let next=group.nextCursor;
    button.onclick=async()=>{
      if (loading || !next || waiting()) return;
      loading=button.disabled=true;
      const status=byId('status');
      let failed=false;
      status.textContent='Caricamento degli elementi collegati…';
      try {
        const query=new URLSearchParams({practice,groupCursor:next});
        const response=await ThsSession.fetch('api/rows?'+query,{cache:'no-store',redirect:'error'});
        if (response.status===422) {
          status.textContent='Un elemento è troppo grande per la pagina. I dati restano pubblicati.';
          next=null;
          button.hidden=true;
          title.tabIndex=-1;
          title.focus();
          return;
        }
        if (!response.ok) {
          if (response.status>=500) {
            resumeAt=waitUntil(response);
            throw new Error();
          }
          return stop(response.status);
        }
        const data=await response.json();
        if (data.identity!==identity || data.group?.path!==group.path || !data.group.objects.length)
          return stop(409);
        const first=showObjects(list,data.group.objects,data.headings);
        next=data.group.nextCursor;
        button.hidden=!next;
        first.tabIndex=-1;
        first.focus();
        status.textContent='Altri elementi caricati per la riga '+row+'.';
      } catch {
        failed=true;
        status.textContent='Caricamento in pausa. Riprova tra poco con «Mostra altri».';
      } finally {
        loading=button.disabled=false;
        if (failed) button.focus();
      }
    };
  }
  // Public columns that are not here, with the reason known since the approval. A missing permission is another matter.
  function linksText(outside) {
    if (!outside) return 'Per vedere alcuni collegamenti con le righe serve un permesso specifico.';
    const names=(list,more)=>more ? list.join(', ')+(more>1 ? ' e altre '+more : ' e un’altra') :
      list.length>1 ? list.slice(0,-1).join(', ')+' e '+list.at(-1) : list.join('');
    const sentences=outside.causes.map(cause=>{
      const one=cause.columns.length===1 && !cause.columnsMore, single=cause.missing.length===1 && !cause.missingMore;
      const why=[cause.missing.length && names(cause.missing,cause.missingMore)+(single?' è riservata':' sono riservate'),
        cause.local && 'nessuna colonna che descrive la riga è pubblica'].filter(Boolean).join(' e ');
      return names(cause.columns,cause.columnsMore)+(one?' è pubblica':' sono pubbliche')+', ma qui non si '+(one?'vede: ':'vedono: ')+
        ({UNLINKED:'non si '+(one?'può':'possono')+' collegare alla riga.',
          APPROVED:'con la tua approvazione il collegamento con la riga è rimasto riservato.'}[cause.reason] ||
          'il collegamento con la riga resta riservato perché '+why+'.');
    });
    if (outside.more) sentences.push('Lo stesso vale per altre colonne pubbliche.');
    if (outside.permission) sentences.push('Per vedere altri collegamenti con le righe può servire un permesso specifico.');
    return sentences.join(' ');
  }
  let keys;
  function heading(th, data, i) {
    th.textContent = data.columns[i];
    const description = data.descriptions?.[i];
    if (description) {
      th.title = description;
      th.setAttribute('aria-description', description);
    }
  }
  function retry() {
    byId('status').textContent = 'Non è stato possibile caricare la pagina completa. Riprova tra poco.';
    more.textContent = 'Riprova';
    more.hidden = false;
  }
  function stop(status) {
    byId('linked').textContent = '';
    rows.replaceChildren();
    head.replaceChildren();
    byId('grid').hidden = more.hidden = true;
    document.title = byId('title').textContent = 'I tuoi dati pubblicati';
    byId('status').textContent = messages[status] || messages[503];
  }
  async function load() {
    if (more.disabled || loading || waiting()) return;
    loading=more.disabled=true;
    byId('status').textContent = 'Caricamento in corso…';
    try {
      const query = new URLSearchParams({practice});
      if (cursor) query.set('cursor', cursor);
      if (cursor && linkedPage) query.set('version','2');
      const response = await ThsSession.fetch('api/rows?' + query, {cache:'no-store', redirect:'error'});
      if (response.status === 422) {
        more.hidden = true;
        cursor = undefined;
        byId('status').textContent = messages[422];
        return;
      }
      if (!response.ok) {
        if (linkedPage && response.status>=500) resumeAt=waitUntil(response);
        return response.status >= 500 ? retry() : stop(response.status);
      }
      const data = await response.json();
      if ((!data.groups && !data.columns.length) || !data.count) return stop(404);
      if (cursor && linkedPage!==!!data.groups) return stop(409);
      if (!data.identity || data.verified.length !== data.columns.length) return retry();
      if (cursor && identity !== data.identity) return stop(409);
      if (!cursor) {
        identity = data.identity;
        linkedPage=!!data.groups;
        keys=data.keys?.slice();
        verified = [...data.verified];
        document.title = byId('title').textContent = 'I tuoi dati pubblicati · ' + data.name;
        byId('linked').textContent = linkedPage ? (data.linksRestricted ?
          linksText(data.outside) : '') :
          (data.linkedColumns || []).map(field =>
          field + ' è pubblica, ma appartiene a un elemento collegato alla riga. Qui non è ancora mostrata.'
        ).join(' ');
        for (const i of data.columns.keys()) {
          const th = document.createElement('th');
          th.scope = 'col';
          heading(th, data, i);
          head.append(th);
        }
        if (linkedPage) child(head,'th','Elementi collegati').scope='col';
      } else {
        // Only columns actually returned by UDP have a heading. Align sparse pages by key.
        data.columns.forEach((label, i) => {
          if (keys && !keys.includes(data.keys[i])) {
            keys.push(data.keys[i]);
            verified.push(false);
            const th=document.createElement('th');
            th.scope='col';
            heading(th,data,i);
            head.insertBefore(th,head.lastElementChild);
            for (const tr of rows.children) tr.insertBefore(document.createElement('td'),tr.lastElementChild);
          }
          const column=keys?keys.indexOf(data.keys[i]):i;
          if (!verified[column] && data.verified[i]) {
            heading(head.children[column], data, i);
            verified[column] = true;
          }
        });
      }
      if (linkedPage && (rows.children.length+data.rows.length>data.count ||
          data.groups.length!==data.rows.length)) return stop(409);
      const order=keys?.map(key=>data.keys.indexOf(key));
      for (const [index,row] of data.rows.entries()) {
        const tr = document.createElement('tr');
        for (const value of order?order.map(i=>row[i]):row) {
          const td = document.createElement('td');
          showValue(td, value);
          tr.append(td);
        }
        if (linkedPage) {
          const cell=child(tr,'td');
          const groups=data.groups[index];
          if (!groups.length) cell.textContent='—';
          for (const group of groups) showGroup(cell,group,rows.children.length+1,data.headings);
        }
        rows.append(tr);
      }
      cursor = data.nextCursor;
      byId('grid').hidden = false;
      more.textContent = 'Mostra altre righe';
      more.hidden = !cursor;
      byId('status').textContent = 'Righe mostrate ' + rows.children.length + ' di ' + data.count;
    } catch { retry(); }
    finally { loading=false; more.disabled = more.hidden; }
  }
  more.onclick = load;
  load();
})();
