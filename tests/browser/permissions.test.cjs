const {test}=require('node:test'),assert=require('node:assert/strict'),http=require('node:http'),fs=require('node:fs'),{chromium}=require('playwright');
test('permission review binds explicit human confirmation to hash, revision and CSRF',async()=>{
 const server=http.createServer((req,res)=>{const name={'/trusted-human/authorization/session.js':'session.js','/trusted-human/authorization/':'permissions.html','/trusted-human/authorization/permissions.js':'permissions.js','/trusted-human/authorization/permissions.css':'permissions.css'}[req.url.split('?')[0]];if(!name){res.writeHead(404).end();return;}res.setHeader('Content-Type',name.endsWith('.js')?'text/javascript':name.endsWith('.css')?'text/css':'text/html');res.end(require('./ths-asset.cjs')(name));});
 await new Promise(r=>server.listen(0,'127.0.0.1',r));const browser=await chromium.launch();try{
 const page=await browser.newPage(),id='00000000-0000-0000-0000-000000000001',url=`http://127.0.0.1:${server.address().port}/trusted-human/authorization/?proposal=${id}`;
 const card={proposalId:id,revision:0,state:'PENDING',tenant:'ente',proposedBy:'giovanni',reason:'<img src=x onerror=alert(1)>',expiresAt:'2026-09-20T12:00:00Z',proposedHash:'exact-hash',before:null,after:{capabilityId:'ouf.system.status',subjectId:'giovanni',validFrom:'2026-09-20',validUntil:'2026-09-21'}};
 let sent,code=200,release,posts=0,delay=true,broken=false;
 await page.route('**/api/proposals/**',async route=>{if(route.request().method()==='POST'){posts++;if(broken){await route.abort();return;}if(delay)await new Promise(r=>{release=r;});sent={body:route.request().postDataJSON(),headers:route.request().headers(),url:route.request().url()};await route.fulfill({status:code,json:{state:sent.url.endsWith('/reject')?'REJECTED':'PUBLISHED',finalPolicyRef:'policy:2'}});}else await route.fulfill({json:{card,csrfHeader:'X-CSRF-TOKEN',csrfToken:'session-csrf'}});});
 await page.goto(url);await page.locator('#review:not([hidden])').waitFor();assert.equal(await page.locator('#reason img').count(),0);assert.equal(await page.locator('#confirm').isDisabled(),true);
 assert.match(await page.locator('#after').textContent(),/Nessun limite/);
 assert.equal(await page.locator('#catalogue-additions').isHidden(),true);
 assert.equal(await page.getByRole('region',{name:'Vincoli che non si applicheranno',includeHidden:true}).isHidden(),true);
 await page.clock.install();await page.locator('#checked').check();await page.locator('#confirm').click();
 await page.locator('#decision-status').filter({hasText:'Pubblicazione in corso'}).waitFor();
 assert.equal(await page.locator('#decision').getAttribute('aria-busy'),'true');
 await page.locator('#decision').dispatchEvent('submit');await page.locator('#reject').dispatchEvent('click');
 await page.clock.fastForward(9000);await page.locator('#decision-status').filter({hasText:'più tempo'}).waitFor();
 assert.equal(posts,1);delay=false;release();
 await page.locator('#decision-status').filter({hasText:'Modifica pubblicata'}).waitFor();
 assert.match(await page.locator('#context').textContent(),/PUBLISHED/);assert.match(await page.locator('#context').textContent(),/policy:2/);
 assert.equal(await page.locator('#decision').getAttribute('aria-busy'),'false');
 assert.equal(await page.evaluate(()=>document.activeElement.id),'decision-status');
 await page.clock.fastForward(10000);assert.match(await page.locator('#decision-status').textContent(),/Modifica pubblicata/);
 await page.locator('#status').filter({hasText:'Modifica pubblicata'}).waitFor();assert.deepEqual(sent.body,{expectedHash:'exact-hash'});assert.equal(sent.headers['if-match'],'"0"');assert.equal(sent.headers['x-csrf-token'],'session-csrf');assert.equal(sent.headers.authorization,undefined);assert.equal(await page.locator('#confirm').isDisabled(),true);
 code=409;await page.goto(url);await page.locator('#review:not([hidden])').waitFor();await page.locator('#checked').check();await page.locator('#confirm').click();await page.locator('#status').filter({hasText:'Prepara una nuova proposta'}).waitFor();assert.equal(await page.locator('#confirm').isDisabled(),true);
 code=200;await page.goto(url);await page.locator('#reject:not([disabled])').waitFor();await page.locator('#reject').click();await page.locator('#status').filter({hasText:'Proposta rifiutata'}).waitFor();assert.equal(sent.url.endsWith('/reject'),true);
 assert.deepEqual(await page.evaluate(()=>[localStorage.length,sessionStorage.length]),[0,0]);fs.mkdirSync('target/browser-evidence',{recursive:true});await page.screenshot({path:'target/browser-evidence/permission-review.png',fullPage:true});
 card.afterRoles={issuer:'https://iam.example',roles:[{roleId:'operator',displayName:'<img src=x onerror=alert(1)>',permissions:[{capabilityId:'ouf.system.status',constraints:{allowedDetailLevels:['PUBLIC_OPERATIONAL']}}]}],assignments:[{roleId:'operator',subjectId:'nominal-person',validFrom:'2026-09-20',validUntil:'2027-09-20'},{roleId:'operator',externalRoleRef:'ente:it',validFrom:'2026-09-20',validUntil:'2027-09-20'}]};
 card.addedCapabilities=[{capabilityId:'ouf.semantic.discovery.status',operation:'READ',requiredScope:'ouf.semantic.discovery',allowedActors:['HUMAN','SERVICE'],revision:2}];
 card.afterRoles.roles[0].permissions.push({capabilityId:'ouf.semantic.discovery.status',constraints:null});
 card.constraintWarnings=[
  {role:'operator',grantId:null,capabilityId:'ouf.semantic.search',field:'allowedDataLabels',missingResourceAttribute:'dataAccessLabel',kind:'INERT_UNCHANGED'},
  {role:null,grantId:'direct',capabilityId:'ouf.system.status',field:'allowedDetailLevels',missingResourceAttribute:'detailLevel',kind:'UNVERIFIABLE'}
 ];
 card.beforeRoles={issuer:'https://iam.example',roles:[],assignments:[]};await page.goto(url);await page.locator('#review:not([hidden])').waitFor();assert.equal(await page.locator('#after img').count(),0);assert.match(await page.locator('#after').textContent(),/nominal-person/);assert.match(await page.locator('#after').textContent(),/ente:it/);assert.match(await page.locator('#after').textContent(),/PUBLIC_OPERATIONAL/);assert.equal(await page.locator('#confirm').isDisabled(),true);
 const warnings=page.getByRole('region',{name:'Vincoli che non si applicheranno'});
 assert.equal(await warnings.isVisible(),true);
 const rows=warnings.locator('tbody tr');
 assert.deepEqual(await rows.first().locator('td').allTextContents(),['operator','—','ouf.semantic.search','allowedDataLabels','dataAccessLabel','L’owner non fornisce questo attributo: il permesso con questo vincolo non concederà mai accesso.']);
 assert.match(await rows.nth(1).textContent(),/direct.*detailLevel.*Non verificabile/);
 const additions=page.getByRole('region',{name:'Descrittori aggiunti o aggiornati nel catalogo attivo'});
 assert.equal(await additions.isVisible(),true);
 assert.deepEqual(await additions.locator('h3').allTextContents(),['ouf.semantic.discovery.status']);
 assert.deepEqual(await additions.locator('dd').allTextContents(),['2','READ','ouf.semantic.discovery','HUMAN, SERVICE']);
 await page.locator('#checked').check();await page.locator('#confirm').click();await page.locator('#status').filter({hasText:'Modifica pubblicata'}).waitFor();assert.deepEqual(sent.body,{expectedHash:'exact-hash'});await page.screenshot({path:'target/browser-evidence/role-review.png',fullPage:true});
 broken=true;await page.goto(url);await page.locator('#review:not([hidden])').waitFor();await page.locator('#checked').check();const beforePosts=posts;await page.locator('#confirm').click();await page.locator('#decision-status').filter({hasText:'Proposta ancora in attesa'}).waitFor();assert.equal(posts,beforePosts+1);assert.equal(await page.locator('#checked').isChecked(),true);assert.doesNotMatch(await page.locator('#decision-status').textContent(),/non registrata/);
 broken=false;card.state='PUBLISHED';card.finalPolicyRef='policy:2';await page.goto(url);await page.locator('#decision-status').filter({hasText:'Modifica pubblicata'}).waitFor();assert.equal(await page.locator('#confirm').isDisabled(),true);
 card.state='PENDING';delete card.finalPolicyRef;
 const read=(name,slot='')=>({grantId:'csv-execution-v2:tenant:udp:ouf.onboarding.configuration.read'+slot,
  servicePrincipalId:name,capabilityId:'ouf.onboarding.configuration.read',validFrom:'2026-09-20',validUntil:'2026-09-21'});
 const first=read('first'),second=read('second',':2');
 card.csvExecution={before:[first],after:[first,second]};
 await page.goto(url);await page.locator('#review:not([hidden])').waitFor();
 assert.match(await page.locator('#after').textContent(),/UDP.*entra second.*resta first/);
 assert.equal(await page.locator('#confirm').isDisabled(),true);
 card.csvExecution={before:[first,second],after:[second]};
 await page.goto(url);await page.locator('#review:not([hidden])').waitFor();
 assert.match(await page.locator('#after').textContent(),/UDP.*esce first.*resta second/);
 delete card.csvExecution;
 card.constraintViolations=[{role:null,grantId:'direct',capabilityId:'ouf.semantic.search',field:'allowedDataLabels',missingResourceAttribute:'dataAccessLabel'}];
 await page.goto(url);await page.locator('#correction').waitFor();await page.locator('#checked').check();
 assert.equal(await page.locator('#confirm').isDisabled(),true);
 await page.locator('#reject').click();await page.locator('#status').filter({hasText:'Proposta rifiutata'}).waitFor();
 assert.equal(await page.locator('#correction').isHidden(),true);
 await page.unroute('**/api/proposals/**');await page.route('**/api/proposals/**',route=>route.fulfill({status:403,json:{}}));await page.goto(url);await page.locator('#status').filter({hasText:'Proposta non accessibile'}).waitFor();assert.equal(await page.locator('#review').isHidden(),true);
 }finally{await browser.close();await new Promise(r=>server.close(r));}
});

