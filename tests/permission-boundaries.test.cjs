const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs'),vm=require('node:vm');

for(const file of ['contracts/ouf-role-catalogue-v1.json','openapi/authorization-admin-v1.yaml','openapi/permission-proposals-v1.yaml']){
 test(file+' compares the exclusive deadline as a UTC instant',()=>{
  let count=0;
  function visit(node){
   if(!node||typeof node!=='object')return;
   if(node.validUntil?.oneOf){
    count++;
    const dated=node.validUntil.oneOf.find(v=>v.format==='date-time');
    assert.equal(dated.formatExclusiveMaximum,'2099-01-01T00:00:00Z');
    assert.equal(node.validFrom.formatExclusiveMaximum,dated.formatExclusiveMaximum);
    assert.equal(node.validFrom.pattern,undefined);
    for(const stamp of ['2099-01-01T00:30:00+01:00','2098-12-31T23:30:00-01:00','2099-01-01T00:00:00Z',
      '2098-12-31T23:59:59.999999999Z','2099-01-01T05:30:00+05:30','2099-01-01T05:29:59+05:30']){
     const accepted=(!dated.pattern||new RegExp(dated.pattern).test(stamp))&&
       (!dated.formatExclusiveMaximum||Date.parse(stamp)<Date.parse(dated.formatExclusiveMaximum));
     assert.equal(accepted,Date.parse(stamp)<Date.UTC(2099,0,1),stamp);
    }
   }
   Object.values(node).forEach(visit);
  }
  visit(JSON.parse(fs.readFileSync(file,'utf8')));
  assert.equal(count,file.includes('proposals')?4:1);
 });
}

class Element {
 children=[];
 textContent='';
 append(el){this.children.push(el);}
 replaceChildren(){this.children=[];}
 addEventListener(){}
 content(){return [this.textContent,...this.children.map(c=>c.content())].join(' ');}
}
async function render(proposal){
 const id='00000000-0000-0000-0000-000000000001';
 const elements={},document={getElementById:key=>elements[key]??=new Element(),createElement:()=>new Element()};
 const rows=['Nord','Sud'].map((organizationId,i)=>({grant:{grantId:'g'+i,organizationId,subjectId:'Anna',
  capabilityId:'read',validFrom:'2026-01-01',validUntil:'UNTIL_REVOKED',constraints:i?{effect:'DENY'}:null}}));
 const data={csrfHeader:'header',csrfToken:'test',page:{policyRef:'p',rows},
  card:{proposalId:id,state:'PENDING',before:rows[0].grant,after:rows[1].grant}};
 const fetch=async()=>({ok:true,headers:{get(){}},json:async()=>data});
 vm.runInNewContext(fs.readFileSync('src/main/resources/ths/permissions.js','utf8'),{
  URLSearchParams,document,location:{search:proposal?'?proposal='+id:''},ThsSession:{fetch,read:fetch,turn(){},bind(){},limit(){}}
 });
 await new Promise(resolve=>setImmediate(resolve));
 return elements;
}
for(const proposal of [false,true])test('organization distinguishes both effects on '+(proposal?'confirmation':'list'),async()=>{
 const dom=await render(proposal);
 const items=proposal?[dom.before,dom.after]:dom['permission-rows'].children;
 for(const [index,name] of ['Nord','Sud'].entries()){
  const content=items[index]?.content()||dom.status?.content()||'';
  assert.match(content,new RegExp('Organizzazione.*'+name));
  assert.doesNotMatch(content,/Nessun limite|tutte le risorse/);
 }
});
