const $=id=>document.getElementById(id);
let batch=null,firstTrade=null,busy=false,view=null;
const fmt=(asset,n)=>asset==="USD"?new Intl.NumberFormat('en-US',{style:'currency',currency:'USD'}).format(n/100):String(n);
const e=(tag,value)=>{const element=document.createElement(tag);element.textContent=value;return element};
function row(values){const tr=e('tr','');tr.append(...values.map(v=>e('td',v)));return tr}
function text(msg,error=false){$('message').className=error?'error':'success';$('message').textContent=msg}
async function api(path,body){const config=body===undefined?{}:{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)};const response=await fetch('/api'+path,config);const result=await response.json();if(!response.ok)throw new Error(result.code+' · '+result.message);return result}
function controls(){for(const id of ['new','duplicate','fault','settle'])$(id).disabled=busy||id!=='new'&&!batch||id==='fault'&&view?.status==='SETTLED'}
async function refresh(){const balances=await api('/balances');$('balances').replaceChildren(...balances.map(x=>row([x.account,x.asset,fmt(x.asset,x.units)])));if(!batch)return;view=await api('/batches/'+batch);const reconcile=await api('/batches/'+batch+'/reconciliation');$('batch').className='status';$('batch').textContent=view.status+' · '+batch+' · '+view.trades.length+' captured events';
 const actual=new Map(view.ledger.map(x=>[x.account+'|'+x.asset,x.units]));$('ledger').replaceChildren(...view.netObligations.map(x=>row([x.account,x.asset,fmt(x.asset,x.units),fmt(x.asset,actual.get(x.account+'|'+x.asset)||0)])));
 $('reconciliation').className=reconcile.consistent?'reconciled':'bad';$('reconciliation').textContent='Reconciliation: '+(reconcile.consistent?'consistent':'mismatch')+' · ledger matches expected: '+reconcile.ledgerMatchesNetObligations+' · cash conserved: '+reconcile.cashConserved+' · securities conserved: '+reconcile.securitiesConserved;
 $('audit').replaceChildren(...view.audit.map(x=>{const li=e('li','');li.append(e('strong',x.type),e('div',x.detail));return li}));}
async function run(fn){if(busy)return;busy=true;controls();try{await fn()}catch(err){text(err.message,true)}finally{try{await refresh()}catch(err){text(err.message,true)}busy=false;controls()}}
$('new').onclick=()=>run(async()=>{batch='batch-'+crypto.randomUUID().slice(0,12);firstTrade={eventId:batch+'-a',buyer:'ALPHA',seller:'BETA',instrument:'ACME',quantity:8,priceCents:8000};await api('/batches',{batchId:batch});await api('/batches/'+batch+'/trades',firstTrade);await api('/batches/'+batch+'/trades',{...firstTrade,eventId:batch+'-b',buyer:'BETA',seller:'ALPHA',quantity:6});text('Two trades captured. Net obligations are ready.')});
$('duplicate').onclick=()=>run(async()=>{const result=await api('/batches/'+batch+'/trades',firstTrade);text('Replay: '+result.replay+'; no duplicate event.')});
$('fault').onclick=()=>run(async()=>{await api('/batches/'+batch+'/settle',{simulateFailureAfterCash:true})});
$('settle').onclick=()=>run(async()=>{const result=await api('/batches/'+batch+'/settle',{simulateFailureAfterCash:false});text(result.status+' · replay: '+result.replay)});
run(async()=>{});
