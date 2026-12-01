import { useState } from 'react';
import { Link,useNavigate,useParams } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import type { InputTransport } from './input-transport';
import type { RunConfig,RunTransport,Tri } from './run-transport';
import styles from './cases.module.css';import skin from './run.module.css';

const names:{key:keyof RunConfig['flowDeclarations'];label:string;help:string}[]=[
  {key:'oneTime',label:'One-time payment',help:'Not a recurring or subscription payment.'},{key:'fullOriginal',label:'Full original amount',help:'The order expects the full original amount.'},{key:'automaticCapture',label:'Automatic capture',help:'The supported automatic-capture flow applies.'},{key:'noAdjustments',label:'No adjustments',help:'No authorized amount adjustments are expected.'},{key:'noSubscription',label:'No subscription',help:'Subscription semantics do not apply.'},{key:'noConnect',label:'No Connect',help:'Stripe Connect semantics do not apply.'},{key:'noSplit',label:'No split payment',help:'A single payment satisfies this order.'}
];
const empty=():RunConfig=>({flowDeclarations:{oneTime:null,fullOriginal:null,automaticCapture:null,noAdjustments:null,noSubscription:null,noConnect:null,noSplit:null}});

export function RunReviewPage({inputs,runs}:{inputs:InputTransport;runs:RunTransport}){
  const{caseId='',inputId=''}=useParams();const navigate=useNavigate();const input=useQuery({queryKey:['input',caseId,inputId],queryFn:()=>inputs.detail(caseId,inputId)});const[config,setConfig]=useState<RunConfig>(empty);const[busy,setBusy]=useState(false);const[error,setError]=useState<string>();
  const set=(key:keyof RunConfig['flowDeclarations'],value:Tri)=>setConfig(v=>({...v,flowDeclarations:{...v.flowDeclarations,[key]:value}}));
  const start=async()=>{if(!input.data)return;setBusy(true);setError(undefined);try{const run=await runs.start(caseId,input.data,config);navigate(`/cases/${caseId}/runs/${run.id}`);}catch{setError('The run was not accepted. Recheck the frozen review or try again when capacity is available.');}finally{setBusy(false);}};
  if(input.isPending)return <main className={styles.page}><p>Opening frozen review…</p></main>;if(input.isError)return <main className={styles.page}><div role="alert" className={styles.stateBox}><h1>Review unavailable.</h1></div></main>;
  return <main className={styles.page}><nav className={styles.breadcrumb} aria-label="Breadcrumb"><Link to={`/cases/${caseId}/inputs/${inputId}`}>Accepted input</Link><span>/</span><span>Review run</span></nav><header className={skin.hero}><p className={styles.eyebrow}>Frozen analysis request</p><h1 tabIndex={-1}>Declare the flow.<br/><em>Then start one bounded run.</em></h1><p>No answer is assumed. “Unknown” remains explicit and may limit which comparisons are eligible.</p></header><div className={skin.grid}><section className={styles.paper}><h2>Frozen evidence</h2><dl className={skin.frozen}><div><dt>Input</dt><dd><code>{input.data.id}</code></dd></div><div><dt>Provider digest</dt><dd><code>{input.data.digests.provider}</code></dd></div><div><dt>Application digest</dt><dd><code>{input.data.digests.application}</code></dd></div><div><dt>Rules</dt><dd>stripe-card-order-v1</dd></div><div><dt>Currency table</dt><dd>rr-currency-v1</dd></div></dl></section><section className={styles.paper}><h2>Supported-flow declarations</h2><div className={skin.declarations}>{names.map(item=><fieldset key={item.key}><legend>{item.label}</legend><p>{item.help}</p><div>{([['Yes',true],['No',false],['Unknown',null]] as [string,Tri][]).map(([label,value])=><label key={label}><input type="radio" name={item.key} checked={config.flowDeclarations[item.key]===value} onChange={()=>set(item.key,value)}/>{label}</label>)}</div></fieldset>)}</div>{error&&<p role="alert" className={skin.error}>{error}</p>}<button className={styles.primary} disabled={busy} onClick={start}>{busy?'Accepting bounded run…':'Start analysis run'}</button><p className={skin.note}>A successful run publishes only a complete sealed summary; failed or stale attempts expose no partial result.</p></section></div></main>;
}

export function RunStatusPage({runs}:{runs:RunTransport}){
  const{caseId='',runId=''}=useParams();const query=useQuery({queryKey:['run',caseId,runId],queryFn:({signal})=>runs.detail(caseId,runId,signal),refetchInterval:q=>q.state.data&&['QUEUED','RUNNING','RETRY_WAIT'].includes(q.state.data.state)?1000:false});
  if(query.isPending)return <main className={styles.page}><p>Opening run status…</p></main>;if(query.isError)return <main className={styles.page}><div role="alert" className={styles.stateBox}><h1>Run unavailable.</h1></div></main>;const run=query.data;
  return <main className={styles.page}>
    <nav className={styles.breadcrumb} aria-label="Breadcrumb">
      <Link to={`/cases/${caseId}`}>Case</Link><span>/</span>
      <Link to={`/cases/${caseId}/history`}>History</Link><span>/</span><span>Run status</span>
    </nav>
    <header className={skin.status}>
      <div><p className={styles.eyebrow}>Authoritative run status</p>
        <h1 tabIndex={-1}>{run.state.replace('_',' ')}</h1>
        <p>{['QUEUED','RUNNING','RETRY_WAIT'].includes(run.state)
          ? 'This page refreshes as the run progresses.'
          : run.state==='PUBLISHED' ? 'A complete, sealed result is available.' : 'No result was published from this run.'}</p>
        {run.state==='PUBLISHED' && <Link className={styles.primary} to={`/cases/${caseId}/runs/${runId}/findings`}>Open published findings</Link>}
      </div>
      <span aria-hidden="true">{run.state==='PUBLISHED'?'✓':run.state==='RUNNING'?'↻':'◎'}</span>
    </header>
    {run.summary && <section className={styles.paper} aria-labelledby="result-summary">
      <h2 id="result-summary">Comparison summary</h2>
      <dl className={skin.frozen}>
        <div><dt>Payment intents</dt><dd>{run.summary.inputCounts.paymentIntents}</dd></div>
        <div><dt>Charges</dt><dd>{run.summary.inputCounts.charges}</dd></div>
        <div><dt>Orders</dt><dd>{run.summary.inputCounts.orders}</dd></div>
        <div><dt>Findings</dt><dd>{run.summary.findingCount}</dd></div>
        {Object.entries(run.summary.checks).map(([name,count])=><div key={name}><dt>{name}</dt>
          <dd>{count.consistent} consistent · {count.discrepancy} discrepant · {count.moreEvidenceNeeded} need evidence · {count.unsupported} unsupported · {count.ambiguous} ambiguous</dd>
        </div>)}
      </dl>
      <h3>Qualification boundary</h3>
      <ul>{run.summary.qualifiers.map(value=><li key={value}><code>{value}</code></li>)}</ul>
    </section>}
    <section className={styles.paper}>
      <dl className={skin.frozen}>
        <div><dt>Run</dt><dd><code>{run.id}</code></dd></div>
        <div><dt>Input</dt><dd><code>{run.inputVersionId}</code></dd></div>
        <div><dt>Attempts</dt><dd>{run.attemptCount} of 2 maximum</dd></div>
        <div><dt>Requested</dt><dd>{run.requestedAt}</dd></div>
        <div><dt>Original deadline</dt><dd>{run.deadlineAt}</dd></div>
        <div><dt>Configuration digest</dt><dd><code>{run.configDigest}</code></dd></div>
      </dl>
      <Link className={styles.secondary} to={`/cases/${caseId}/inputs/${run.inputVersionId}`}>Return to frozen input</Link>
    </section>
  </main>;
}
