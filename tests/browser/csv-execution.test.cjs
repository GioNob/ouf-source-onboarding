const test=require('node:test'), assert=require('node:assert/strict'), fs=require('node:fs');
const view=name=>fs.readFileSync('src/main/resources/ths/'+name+'.js','utf8');
test('CSV approval has no manual activation and explains what follows',()=>{
  const script=view('workflow-review');
  assert.match(script,/canComplete.*!item.card.csvPractice/);
  for(const word of ['vocabolario non ancora verificato','Se approvi','Prima','Adesso','Torna alla chat','fileName'])assert.ok(script.includes(word),word);
});
test('draft permission and picker explain their scope',()=>{
  assert.match(view('permissions'),/D-147/);
  assert.match(view('managed-file-picker'),/File caricato. Torna alla chat/);
});

test('approved card uses verified terms and offers no unsupported operations',()=>{
  const script=view('workflow-review');
  const vm=require('node:vm'), seen=[];
  const context={semantic:false,element:(tag,t)=>seen.push(t),detail:()=>{}};
  const source=script.slice(script.indexOf('const unverified'),script.indexOf('function identityText'))+
    script.slice(script.indexOf('function csvReview'),script.indexOf('function reviewCard'))+
    script.slice(script.indexOf('const canComplete'),script.indexOf('const canResume'))+
    script.match(/const canResume = .*;/)[0];
  const v=require('../../contracts/row-qualification/csv-practice.json');
  context.card={csvPractice:true,rowModel:v.rounds[1].callback.model,previousPlan:v.rounds[0].callback.model.plan,
    reviewSnapshot:{file:{fileName:'Prova.csv'},owner:'Persona'},verifiedTerms:{},vocabularyUnverified:true,
    status:'CONFIRMED',onboardingState:'APPROVED',progress:{activationProgress:{humanRecheckAllowed:true,humanBudgetGrantAvailable:true}}};
  context.card.verifiedTerms[context.card.rowModel.plan.roots.record]={labelIt:'Classe verificata'};
  const result=vm.runInNewContext(source+';csvReview(card,{},()=>{}); [canComplete,canResume,canBudget].some(f=>f({card}))',context);
  assert.equal(result,false);
  for(const word of ['Prova.csv','Classe verificata','vocabolario non ancora verificato','Adesso']) assert.ok(seen.join(' ').includes(word),word);
});
