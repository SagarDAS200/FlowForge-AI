'use strict';
const $=id=>document.getElementById(id);
const state={key:'',demo:false,publicOnly:false,jobs:[],view:'overview',selected:null,run:null,refreshing:false};
const statuses=['pending','queued','running','retrying','completed','failed','cancelled','dead_lettered'];
const example={name:'Text processing pipeline',steps:[
  {key:'normalize',type:'data-transform',payload:{text:'  flowforge  ',operation:'trim'},dependsOn:[]},
  {key:'uppercase',type:'data-transform',payload:{text:'flowforge',operation:'uppercase'},dependsOn:['normalize']},
  {key:'verify',type:'echo',payload:{verified:true},dependsOn:['normalize']},
  {key:'finish',type:'echo',payload:{done:true},dependsOn:['uppercase','verify']}
]};
function node(tag,txt,cls){const n=document.createElement(tag);if(txt!==undefined)n.textContent=String(txt);if(cls)n.className=cls;return n;}
function append(parent,...children){parent.append(...children);return parent;}
function announce(message,error=false){$('notice').textContent=message;$('notice').className=error?'error':'';}
async function api(path,options={}){
 const headers={'X-API-Key':state.key,...options.headers};
 if(options.body)headers['Content-Type']='application/json';
 const r=await fetch('/api'+path,{...options,headers});
 if(!r.ok){let msg='Request failed ('+r.status+')';try{msg=(await r.json()).error||msg;}catch{}throw new Error(msg);}
 return r.status===204||r.headers.get('content-length')==='0'?null:r.text().then(s=>s?JSON.parse(s):null);
}
function badge(status){return node('span',status,'status '+status);}
function date(v){return v?new Date(v).toLocaleString():'—';}
function action(label,fn,cls='link'){const b=node('button',label,cls);b.type='button';b.onclick=async()=>{b.disabled=true;try{await fn();}catch(e){announce(e.message,true);}finally{b.disabled=false;}};return b;}
function table(target,headers,rows){
 target.replaceChildren();if(!rows.length){target.append(node('div','No records yet.','empty'));return;}
 const t=node('table');const head=node('thead');append(head,append(node('tr'),...headers.map(h=>node('th',h))));const body=node('tbody');
 rows.forEach(row=>{const tr=node('tr');row.forEach(v=>{const td=node('td');td.append(v instanceof Node?v:node('span',v??'—'));tr.append(td);});body.append(tr);});
 append(t,head,body);target.append(append(node('div',undefined,'scroll'),t));
}
function jobRows(items){return items.map(j=>[action(j.id.slice(0,8),()=>showJob(j.id)),j.type,badge(j.status),j.attempt_count+'/'+j.max_attempts,date(j.created_at)]);}
function renderJobs(){const filter=$('search').value.toLowerCase();table($('job-list'),['Job ID','Type','Status','Attempts','Created'],jobRows(state.jobs.filter(j=>[j.id,j.status,j.type].some(v=>v.toLowerCase().includes(filter)))));table($('recent'),['Job ID','Type','Status','Attempts','Created'],jobRows(state.jobs.slice(0,6)));}
function renderStats(counts){$('stats').replaceChildren();const active=['pending','queued','running','retrying'].reduce((n,s)=>n+(counts[s]||0),0);
 [['Total jobs',statuses.reduce((n,s)=>n+(counts[s]||0),0)],['In progress',active],['Completed',counts.completed||0],['Failed / dead letter',(counts.failed||0)+(counts.dead_lettered||0)]].forEach(([label,n])=>append($('stats'),append(node('div',undefined,'stat'),node('span',label),node('strong',n))));}
async function refresh(){
 if(!state.key||state.refreshing)return;state.refreshing=true;
 try{
  const [jobs,counts]=await Promise.all([api('/jobs'),api('/stats')]);state.jobs=jobs;renderJobs();renderStats(counts);
  if(state.view==='workflows'){
   const [wf,runs]=await Promise.all([api('/workflows'),api('/runs')]);
   table($('workflow-list'),['Name','Status','Created','Action'],wf.map(w=>[w.name,badge(w.status),date(w.created_at),state.demo?'Use demo preset':action('Start run',async()=>{const r=await api('/workflows/'+w.id+'/runs',{method:'POST'});announce('Run started: '+r.id);await refresh();})]));
   table($('run-list'),['Run ID','Status','Progress','Started'],runs.map(r=>[action(r.id.slice(0,8),()=>showRun(r.id)),badge(r.status),r.current_step_count+'/'+r.total_steps,date(r.started_at)]));
   if(state.run)await showRun(state.run);
  }
  if(state.view==='outbox'){const events=await api('/outbox');table($('event-list'),['Event','Job ID','Status','Failures','Available'],events.map(e=>[e.event_type,e.aggregate_id.slice(0,8),badge(e.status),e.attempt_count+'/'+e.max_attempts,date(e.available_at)]));}
  if(state.view==='jobs'&&state.selected)await showJob(state.selected,false);
 }catch(e){announce(e.message,true);}finally{state.refreshing=false;}
}
async function showJob(id,navigate=true){
 state.selected=id;if(navigate)setView('jobs',false);
 const [j,attempts]=await Promise.all([api('/jobs/'+id),api('/jobs/'+id+'/attempts')]);
 const panel=$('detail');const previousAnalysis=(!navigate&&panel.dataset.job===id)?$('analysis-result'):null;panel.dataset.job=id;panel.hidden=false;panel.replaceChildren();
 append(panel,node('h2','Job '+id.slice(0,8)),badge(j.status),node('p',j.type+' · '+j.attempt_count+' / '+j.max_attempts+' attempts'));
 const buttons=node('div',undefined,'detail-actions');
 if(!state.demo&&['pending','queued','running','retrying'].includes(j.status))buttons.append(action('Cancel',async()=>{await api('/jobs/'+id+'/cancel',{method:'POST'});await refresh();},'secondary'));
 if(!state.demo&&j.status==='dead_lettered'&&j.failure_kind==='outbox')buttons.append(action('Recover dispatch',async()=>{await api('/jobs/'+id+'/recover',{method:'POST',body:JSON.stringify({requestId:crypto.randomUUID()})});await refresh();},'secondary'));
 buttons.append(action('Analyze failure',async()=>{const a=await api('/jobs/'+id+'/analysis');const old=$('analysis-result');if(old)old.remove();const pre=node('pre',JSON.stringify(a,null,2));pre.id='analysis-result';panel.append(pre);},'secondary'));
 panel.append(buttons,node('h3','Execution result'),node('pre',JSON.stringify(j.result??{error:j.error_message??'Awaiting execution'},null,2)),node('h3','Attempt history'));
 const history=node('div');panel.append(history);table(history,['Attempt','Status','Started','Error'],attempts.map(a=>[a.attempt_number,badge(a.status),date(a.started_at),a.error_message||'—']));if(previousAnalysis)panel.append(previousAnalysis);
}
async function showRun(id){state.run=id;const steps=await api('/runs/'+id+'/steps');$('run-detail').hidden=false;$('run-detail').replaceChildren(node('h2','Run '+id.slice(0,8)));const target=node('div');$('run-detail').append(target);table(target,['Step','Status','Job'],steps.map(s=>[s.name,badge(s.status),s.job_id?action(s.job_id.slice(0,8),()=>showJob(s.job_id)):'—']));}
function setView(view,load=true){state.view=view;document.querySelectorAll('.view').forEach(s=>s.hidden=s.id!==view);document.querySelectorAll('.nav').forEach(n=>{const active=n.dataset.view===view;n.classList.toggle('active',active);if(active)n.setAttribute('aria-current','page');else n.removeAttribute('aria-current');});$('heading').textContent=view[0].toUpperCase()+view.slice(1);if(load)refresh();}
document.querySelectorAll('[data-view]').forEach(b=>b.onclick=()=>setView(b.dataset.view));
function setAccessMode(demo){
 state.demo=demo;state.selected=null;state.run=null;state.jobs=[];
 $('detail').hidden=true;$('detail').replaceChildren();
 $('run-detail').hidden=true;$('run-detail').replaceChildren();
 $('workflow-list').replaceChildren();$('run-list').replaceChildren();$('event-list').replaceChildren();
 $('open-job').hidden=demo||state.publicOnly;$('create-workflow-panel').hidden=demo||state.publicOnly;
 $('connect-demo').hidden=demo;$('demo-controls').hidden=!demo;
 $('workspace-mode').textContent=demo?'Shared demo':'Local development';
 setView('overview',false);renderStats({});renderJobs();
}
$('auth-form').onsubmit=async e=>{
 e.preventDefault();if(state.publicOnly)return;
 if(state.refreshing){announce('Wait for the current refresh to finish.');return;}
 const priorKey=state.key;state.key=$('api-key').value;$('api-key').value='';
 try{await api('/stats');setAccessMode(false);$('auth').hidden=true;announce('Workspace connected');await refresh();}
 catch(err){state.key=priorKey;announce(err.message,true);}
};
$('connect-demo').onclick=async()=>{
 if(state.refreshing)return;
 const oldKey=state.key;state.key='public-demo';
 try{await api('/stats');setAccessMode(true);$('auth').hidden=state.publicOnly;announce('Connected to shared synthetic demo');await refresh();}
 catch(err){state.key=oldKey;announce(err.message,true);}
};
document.querySelectorAll('[data-demo-action]').forEach(b=>b.onclick=async()=>{
 if(!state.demo)return;
 b.disabled=true;
 try{
  const r=await api('/demo/actions/'+b.dataset.demoAction,{method:'POST'});
  announce((r.reused?'Showing recent demo run: ':'Started demo: ')+r.id);
  if(r.kind==='workflow_run'){setView('workflows',false);await showRun(r.id);}
  else await showJob(r.id);
  await refresh();
 }catch(err){announce(err.message,true);}finally{b.disabled=false;}
});
async function discoverDemo(){
 try{
  const config=await api('/demo/status');if(!config?.enabled)return;
  state.publicOnly=config.publicOnly===true;
  $('demo-panel').hidden=false;
  if(state.publicOnly){$('auth').hidden=true;$('open-job').hidden=true;$('create-workflow-panel').hidden=true;$('workspace-mode').textContent='Public demo';}
 }catch{/* Existing private workspace remains usable on older/local servers. */}
}
$('refresh').onclick=refresh;$('search').oninput=renderJobs;
$('open-job').onclick=()=>{$('job-error').textContent='';$('job-dialog').showModal();};$('close-job').onclick=()=>$('job-dialog').close();
$('job-type').onchange=()=>{$('payload').value=JSON.stringify($('job-type').value==='demo-failure'?{failUntilAttempt:2}:$('job-type').value==='echo'?{hello:'FlowForge'}:{text:'hello FlowForge',operation:'uppercase'},null,2);};
$('job-form').onsubmit=async e=>{e.preventDefault();$('job-error').textContent='';try{const key=$('idem').value;const body={type:$('job-type').value,payload:JSON.parse($('payload').value),maxAttempts:Number($('max-attempts').value),timeoutSeconds:Number($('timeout').value)};const r=await api('/jobs',{method:'POST',headers:key?{'Idempotency-Key':key}:{},body:JSON.stringify(body)});$('job-dialog').close();$('idem').value='';announce('Job submitted: '+r.id);await refresh();}catch(err){$('job-error').textContent=err.message;announce(err.message,true);}};
$('load-example').onclick=()=>{$('definition').value=JSON.stringify({...example,name:example.name+' '+new Date().toISOString().slice(11,19)},null,2);};
$('workflow-form').onsubmit=async e=>{e.preventDefault();try{const r=await api('/workflows',{method:'POST',body:JSON.stringify(JSON.parse($('definition').value))});announce('Workflow created: '+r.id);await refresh();}catch(err){announce(err.message,true);}};
$('definition').value=JSON.stringify(example,null,2);renderStats({});renderJobs();discoverDemo();setInterval(refresh,5000);
